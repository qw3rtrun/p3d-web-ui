package org.qw3rtrun.p3d;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A print this host is streaming holds the machine - issue #227, through the endpoints a browser
 * calls. {@code JobFeeder} tells the aggregate a feed began ({@code HostFeed.Begin}) and ended, and
 * while it is live {@code PrinterState} refuses what would move the head or take the wire from under
 * the print - {@code G29}, {@code M303}, {@code G28}, a jog, a card write - with 409
 * {@code WRONG_STATE} and a reason naming the job and its file, while heat (and every read) is let
 * through. Before #227 the firmware's rarely-sent {@code busy:} was the only thing that could
 * refuse, so all of these were accepted mid-print. {@code PrinterStateHostFeedTest} in
 * {@code :backend:core} is the full contract; what only exists here is the assembly: the feeder,
 * the queue and the aggregate's thread agreeing, the refusal reaching HTTP, and the file on the wire
 * untouched by any of it.
 *
 * <p>The print is held mid-file with {@link MockPrinter#holdRepliesFrom(String)} rather than made
 * long with dwells - the same tool as {@code PrintJobIntegrationTest}'s preemption test - so the job
 * is demonstrably {@code RUNNING} for as long as the test needs and no clock is involved. The
 * silence watchdog (#228, 3 s in this context) stays disarmed throughout: it arms on a real
 * auto-report and this mock pushes none.
 *
 * <p>Jobs are queued pinned to their machine and assigned by hand, for the reason
 * {@code PrintJobIntegrationTest} gives: {@code FarmScheduler} would otherwise race the test for them.
 */
class HostPrintHoldsTheMachineIntegrationTest extends FarmIntegrationTest {

    private static final String PID_RUN = "{\"heater\":0,\"target\":200,\"cycles\":3}";

    /** What only the aggregate's {@code busyWith()} says - not {@code SdUploader.heldBy}'s "holds it as". */
    private static final String HOST_PRINT = "is printing on it from this host";

    /** What {@code /set-temp} with {@code temp: 215} puts on the wire - the file has an {@code M104 S0} of its own. */
    private static final String TUNED = "M104 S215.00 T0";

    private final List<UUID> queued = new ArrayList<>();

    @AfterEach
    void cancelWhatWasQueued() {
        for (var id : queued) {
            try {
                farm.delete().uri("/api-jobs/{id}", id).exchange();
            } catch (RuntimeException e) {
                // A job that already ended answers 409; a failed cleanup must not mask the failure that matters.
            }
        }
        queued.clear();
    }

    /**
     * The whole claim in one journey, because each half is the other's control: the same requests
     * on the same machine are refused while the feed is live and accepted once it has ended - so the
     * refusal is the feed's, not the capability's (the profile has a probe) and not the
     * connection's. The final file assertion is what proves the gate never touched the print itself:
     * with the one {@code M104} taken out, the wire is the file exactly and the job's own count agrees.
     */
    @Test
    void aHostPrintRefusesWhatWouldMoveTheHeadLetsHeatThroughAndReleasesTheMachineWhenItEnds() {
        var printer = machine(MockPrinter.withAutoBedLeveling());
        var id = register("held by a print", printer);
        var file = GcodeFixture.unsliced("held").named("held.gcode").withBodyLines(12);
        var blocks = file.blocks();
        var card = idOf(upload(GcodeFixture.unsliced("held-card").named("held-card.gcode").withBodyLines(2)));
        printer.holdRepliesFrom(blocks.get(5));

        var job = startOn(id, printer, file);
        stalled(printer, blocks.get(5));
        assertEquals("RUNNING", stateOf(job), "the premise is a print in progress");

        refusedForThePrint(command(id, "/bed-leveling", "{}"), job, "G29");
        refusedForThePrint(command(id, "/pid/autotune", PID_RUN), job, "M303");
        refusedForThePrint(command(id, "/home", "{}"), job, "G28");
        refusedForThePrint(command(id, "/move", "{\"x\":5,\"relative\":true}"), job, "a jog");
        refusedForThePrint(command(id, "/sd/upload", "{\"fileId\":\"" + card + "\"}"), job, "a card write");

        command(id, "/set-temp", "{\"temp\":215}").expectStatus().isOk();

        printer.answerFreely();
        await(() -> "job " + job + " to finish. It is " + stateOf(job)
                        + " and the machine received " + printer.commands(),
                () -> "COMPLETED".equals(stateOf(job)));

        var received = withoutSdStatusPoll(printer);
        assertEquals(1, received.stream().filter(TUNED::equals).count(),
                "heat is tuned mid-print, so the M104 had to reach the wire, once: " + received);
        assertEquals(blocks, received.stream().filter(c -> !c.equals(TUNED)).toList(),
                "with the M104 taken out the wire must be the file exactly - a G29, M303, G28, G91,"
                        + " G1 or M28 here is a refusal that let its command through anyway, and a gap"
                        + " is the gate stopping the print it protects");
        assertEquals((long) blocks.size(), number(progressOf(fetch(job)).get("blocksSent")),
                "the job's own count of its blocks");

        // The End was queued on the machine's thread before the job's COMPLETED was published, so
        // these are ordered behind it and must not be refused.
        printer.forget();
        command(id, "/bed-leveling", "{}").expectStatus().isOk();
        await(() -> "G29 to reach the machine once the print is over. It received " + printer.commands(),
                () -> printer.sent("G29"));
        command(id, "/home", "{}").expectStatus().isOk();
        await(() -> "G28 to reach the machine once the print is over. It received " + printer.commands(),
                () -> printer.sent("G28"));
    }

    private static void refusedForThePrint(WebTestClient.ResponseSpec response,
                                           UUID job, String what) {
        var body = json(response.expectStatus().isEqualTo(409));
        assertEquals("WRONG_STATE", body.get("refusal"), what + " was refused the wrong way: " + body);
        var reason = (String) body.get("reason");
        assertTrue(reason != null && reason.contains(job.toString()) && reason.contains("held.gcode")
                        && reason.contains(HOST_PRINT),
                what + " has to be refused for the print, naming the job and its file: " + body);
    }

    // ---------------------------------------------------------------- driving one job

    private UUID startOn(UUID machineId, MockPrinter printer, GcodeFixture file) {
        var stored = idOf(upload(file));
        var job = idOf(json(farm.post().uri("/api-jobs")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fileId\":\"" + stored + "\",\"requires\":{\"machineId\":\"" + machineId + "\"}}")
                .exchange()
                .expectStatus().isOk()));
        queued.add(job);
        farm.post().uri("/api-jobs/{id}/assign", job)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"machineId\":\"" + machineId + "\"}")
                .exchange()
                .expectStatus().isOk();

        connectAndSettle(machineId, printer);

        var running = json(farm.post().uri("/api-jobs/{id}/start", job).exchange().expectStatus().isOk());
        assertEquals("RUNNING", running.get("state"), "the job did not start: " + running);
        return job;
    }

    private Map<String, Object> fetch(UUID job) {
        return json(farm.get().uri("/api-jobs/{id}", job).exchange().expectStatus().isOk());
    }

    private String stateOf(UUID job) {
        return (String) fetch(job).get("state");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> progressOf(Map<String, Object> job) {
        return (Map<String, Object>) job.get("progress");
    }
}
