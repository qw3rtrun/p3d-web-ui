package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #230: the reads, the streams and {@code /connect} answer for a machine rather than 500 - and
 * asking about one builds nothing.
 *
 * <p>Before #230 these five went through {@code PrinterControlService.reactor(id)}, so an id the
 * farm does not hold was {@code openReactor}'s {@code IllegalArgumentException} - measured on master
 * 301d6543, every one of them answered {@code 500 application/json} with
 * {@code "message":"no machine known with id …"}. Now {@code /connect} answers like every other
 * command (404 with the {@code ABSENT} refusal, #226), the two JSON reads 404 with an empty body as
 * a lookup does ({@code Outcomes.found}), and the two SSE streams 404 <em>before</em> the stream
 * opens - a status a browser's {@code EventSource} treats as final, where a 200 stream that ends at
 * once is one it reconnects to forever.
 *
 * <p><strong>The runtime observable is the log, and that is a finding about the HTTP surface</strong>
 * (see {@link FarmIntegrationTest}'s rule on {@code @Autowired}): nothing over HTTP says whether a
 * machine has a {@code PrinterReactor}, because none of the reads differ - a fresh aggregate and no
 * aggregate both answer {@code OFFLINE}. {@code PrinterReactorManager.release} logs
 * {@code releasing the runtime of <id>} when a delete finds one and is silent when it finds none, so
 * a delete is the question asked. Measured against master: {@code GET /api-printer/{id}} then
 * {@code GET …/connection} on a registered, never-dialled machine, then {@code DELETE}, logged that
 * line - two page reads had built a reactor and its two schedulers. The control test below opens the
 * stream, which must build one, so the absence of the line in the first test means something.
 */
@ExtendWith(OutputCaptureExtension.class)
class UnknownPrinterIntegrationTest extends FarmIntegrationTest {

    @Test
    void connectingAMachineTheFarmDoesNotHoldIsNotFound() {
        var body = json(farm.post().uri("/api-printer/{id}/connect", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"connect\":true}")
                .exchange()
                .expectStatus().isNotFound());

        assertEquals("ABSENT", body.get("refusal"), "the wrong kind of refusal: " + body);
        assertTrue(((String) body.get("reason")).contains("no machine"), "reason: " + body);
    }

    @Test
    void readingAMachineTheFarmDoesNotHoldIsNotFound() {
        var id = UUID.randomUUID();

        farm.get().uri("/api-printer/{id}", id).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isNotFound();
        farm.get().uri("/api-printer/{id}/connection", id).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isNotFound();
    }

    // A 404 here is the whole point: an EventSource fails for good on a non-200 status, and
    // reconnects every few seconds for ever to a 200 that closes.
    @Test
    void watchingAMachineTheFarmDoesNotHoldIsNotFoundBeforeAnyStreamOpens() {
        var id = UUID.randomUUID();

        farm.get().uri("/api-printer/{id}/stream", id).accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isNotFound();
        farm.get().uri("/api-printer/{id}/terminal/stream", id).accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isNotFound();
    }

    @Test
    void lookingAtAMachineNobodyConnectedBuildsNoRuntime(CapturedOutput output) {
        var printer = machine(MockPrinter.marlin());
        var id = register("looked at, never dialled", printer);

        farm.get().uri("/api-printer/{id}", id).accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isOk();
        var status = json(farm.get().uri("/api-printer/{id}/connection", id)
                .accept(MediaType.APPLICATION_JSON)
                .exchange().expectStatus().isOk());
        assertEquals("OFFLINE", status.get("state"), "status: " + status);
        assertEquals(0L, number(status.get("attempt")), "status: " + status);

        deregister(id);
        quiet();

        assertFalse(output.getAll().contains("releasing the runtime of " + id),
                "two reads built a PrinterReactor for a machine nobody connected");
        assertEquals(0, printer.sessions(), "a read must never dial a machine");
    }

    // The control for the test above: the same delete does log the line once something built one.
    @Test
    void watchingAMachineDoesBuildItsRuntime(CapturedOutput output) {
        var printer = machine(MockPrinter.marlin());
        var id = register("watched, never dialled", printer);
        var events = watch(id);
        await("the stream's opening snapshot (saw " + events.types() + ")",
                () -> !events.all().isEmpty());

        deregister(id);

        await("the runtime opened by the stream to be released",
                () -> output.getAll().contains("releasing the runtime of " + id));
        assertEquals(0, printer.sessions(), "opening a stream must never dial a machine");
    }
}
