package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #228: a machine whose bridge lost power - silent, with its socket still open - is dropped
 * and redialled, rather than read as linked for ever.
 *
 * <p>The limit here is {@code p3d.terminal.silence-limit=3s} from {@code application-test.properties},
 * which every other test in the shared context runs under too. That costs them nothing: the watchdog
 * arms only on a real auto-report, and a {@link MockPrinter} has no clock and pushes one only when a
 * test asks it to.
 */
class SilentLinkIntegrationTest extends FarmIntegrationTest {

    @Test
    void aMachineThatFallsSilentWithItsSocketOpenIsDroppedAndRedialled() throws InterruptedException {
        var printer = machine(MockPrinter.marlin());
        var id = register("silent", printer);
        var events = watch(id);
        connectAndWait(id);
        // M155 S1 goes out only after M115's ok, so the Cap: lines are already read when the
        // first auto-report below lands on the same socket.
        await("M155 S1 to reach the machine", () -> printer.sent("M155 S1"));

        // A heartbeat for longer than the limit: the negative half, so a bounded pause is the claim.
        for (int tick = 0; tick < 5; tick++) {
            printer.reportTemperature("25.00", "0.00", "25.00", "0.00");
            Thread.sleep(1000);
        }
        assertEquals(1, printer.sessions(), "a machine that keeps reporting must not be dropped");
        assertEquals("IDLE", connectionState(id));

        printer.freeze();

        // The mock serves one socket at a time, so a second session also proves the first was closed.
        await(() -> "the farm to drop the silent link and redial. The machine has seen "
                        + printer.sessions() + " session(s) and the farm says " + connectionState(id),
                () -> printer.sessions() > 1);
        var dropped = events.allOf("ConnectionStateChanged").stream()
                .filter(change -> "CONNECTING".equals(change.get("to")) && "IDLE".equals(change.get("from")))
                .findFirst()
                .orElse(Map.of());
        assertTrue(String.valueOf(dropped.get("reason")).contains("said nothing"),
                "the drop must say why, and the browser is told: " + events.allOf("ConnectionStateChanged"));

        await(() -> "machine " + id + " to settle after the redial. It is " + connectionState(id),
                () -> "IDLE".equals(connectionState(id)));
    }
}
