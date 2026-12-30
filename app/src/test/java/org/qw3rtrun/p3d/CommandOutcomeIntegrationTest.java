package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #226: a command the aggregate refused answers with the refusal, not 200.
 *
 * <p>Before #226 every {@code PrinterControl.send} endpoint was {@code Mono<Void>}, so a G29 on a
 * machine with no probe, a target for a hotend the machine lacks, or any command to a machine with
 * no link answered 200 while {@code PrinterState} logged a WARN and sent nothing - and an unknown
 * machine id was a 500 out of {@code openReactor}'s {@code IllegalArgumentException}. Now the
 * aggregate's decision is a {@code ControlOutcome} that travels back to the request, mapped by
 * {@code Outcomes}: {@code ABSENT} 404, {@code WRONG_STATE} 409, {@code MALFORMED} 400, accepted 200
 * with an empty body as before.
 *
 * <p>Each refusal is asserted twice over: the status and body the browser reads (the
 * {@code refusal}/{@code reason} fields {@code client.ts} shows), and the wire, which must not have
 * carried the command - a 409 with the bytes sent anyway would be a different lie. Two machine
 * profiles, because one refusal (a second hotend) is a fact about the machine and must flip to
 * accepted on a machine that has one.
 */
class CommandOutcomeIntegrationTest extends FarmIntegrationTest {

    @Test
    void aCommandToAMachineTheFarmDoesNotHoldIsNotFound() {
        var body = refused(command(UUID.randomUUID(), "/set-temp", "{\"temp\":200}")
                .expectStatus().isNotFound(), "ABSENT");
        assertTrue(((String) body.get("reason")).contains("no machine"), "reason: " + body);
    }

    @Test
    void aCommandToAMachineWithNoLinkIsAConflictAndOpensNothing() {
        var printer = machine(MockPrinter.marlin());
        var id = register("never dialled", printer);

        refused(command(id, "/home", "{}").expectStatus().isEqualTo(409), "WRONG_STATE");

        quiet();
        assertEquals(0, printer.sessions(), "a refused command must not be what dials a machine");
    }

    // MarlinSim and MockPrinter.marlin() both report Cap:Z_PROBE:0, so G29 is the aggregate's to refuse.
    @Test
    void levelingAMachineWithoutAProbeIsAConflictAndNoG29GoesOut() {
        var printer = machine(MockPrinter.marlin());
        var id = register("no probe", printer);
        connectAndSettle(id, printer);

        var body = refused(command(id, "/bed-leveling", "{}").expectStatus().isEqualTo(409),
                "WRONG_STATE");
        assertTrue(((String) body.get("reason")).contains("Z_PROBE"), "reason: " + body);

        quiet();
        assertFalse(printer.sent("G29"), "a refused G29 reached the machine: " + printer.commands());
    }

    @Test
    void aTargetForAHotendTheMachineLacksIsABadRequestAndNoM104GoesOut() {
        var printer = machine(MockPrinter.marlin());
        var id = register("one tool", printer);
        connectAndSettle(id, printer);

        refused(command(id, "/set-temp", "{\"index\":1,\"temp\":210}").expectStatus().isBadRequest(),
                "MALFORMED");

        quiet();
        assertFalse(printer.sent("M104"), "a refused M104 reached the machine: " + printer.commands());
    }

    // The control run for the one above: the same request, a machine that has the tool.
    @Test
    void theSameTargetIsAcceptedByAMachineThatHasTheHotend() {
        var printer = machine(MockPrinter.dualExtruder());
        var id = register("two tools", printer);
        connectAndSettle(id, printer);

        command(id, "/set-temp", "{\"index\":1,\"temp\":210}")
                .expectStatus().isOk()
                .expectBody().isEmpty();

        await("M104 T1 for the second tool", () -> printer.sent("M104"));
    }

    // Two commands in one request (M301 then M500): the M500 is refused with the M301, so the answer
    // is the refusal and neither reaches the wire.
    @Test
    void applyingPidConstantsWithNoMeasurementIsAConflictAndWritesNothing() {
        var printer = machine(MockPrinter.marlin());
        var id = register("no measurement", printer);
        connectAndSettle(id, printer);

        refused(command(id, "/pid/apply", "{\"kp\":22.2,\"ki\":1.08,\"kd\":114}")
                .expectStatus().isEqualTo(409), "WRONG_STATE");

        quiet();
        assertFalse(printer.sent("M301"), "M301: " + printer.commands());
        assertFalse(printer.sent("M500"), "M500: " + printer.commands());
    }

    private static Map<String, Object> refused(WebTestClient.ResponseSpec response, String refusal) {
        var body = json(response);
        assertEquals(refusal, body.get("refusal"), "the wrong kind of refusal: " + body);
        var reason = (String) body.get("reason");
        assertNotNull(reason, "a refusal with no sentence in it is one the browser cannot show");
        assertFalse(reason.isBlank(), "a blank reason: " + body);
        return body;
    }
}
