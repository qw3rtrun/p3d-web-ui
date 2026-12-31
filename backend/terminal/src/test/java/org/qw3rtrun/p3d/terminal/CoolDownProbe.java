package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.TerminalTraffic;
import org.qw3rtrun.p3d.terminal.msg.Priority;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Measures what a cancelled print's cool-down leaves the extruder in - issue #236. The old
 * cool-down was {@code M107, M104 S0, M140 S0, M83, G1 E-2 F2400}: it retracted by switching E to
 * relative and never switched back. The replacement retracts with {@code G92 E0} then
 * {@code G1 E-2}, which is a 2 mm retract in either E mode and changes neither.
 *
 * <p>Each run sets a known E mode, extrudes to a known position, sends a cool-down, and then asks
 * which E mode is left with {@code G92 E10, G1 E1, M114}: absolute reads {@code E:1.00}, relative
 * reads {@code E:11.00}. Run A is the control (the old sequence); B and C are the new one from an
 * absolute and a relative print; D asks whether {@code G90} - the other obvious way to restore a
 * mode - clobbers {@code M83} too. {@code M302 P1} first, because the simulator's hotend is cold and
 * a cold E move is skipped rather than refused. The {@code M104 S0.00 T1} at the end is a tool the
 * simulator does not have ({@code EXTRUDER_COUNT:1}), to see what it answers.
 *
 * <p>A hand-run probe and not a test. Usage: {@code CoolDownProbe [host] [port]}, defaulting to
 * {@code localhost 8099}; {@code gradlew :backend:terminal:probeCoolDown}. The simulator reboots on
 * disconnect, so a run started straight after another can land mid-boot.
 *
 * <h2>What the reference run measured</h2>
 *
 * <p>2026-12-31 against MarlinSim (Marlin bugfix-2.1.x, {@code EXTRUDER_COUNT:1}) on
 * {@code localhost:8099}. Position lines only, oks and temperature reports dropped; the simulator
 * answers a {@code G92} with a position line of its own, so each run reads one more than it asked:
 *
 * <pre>
 * A  M82 G92 E0 G1 E5 M114            E:5.00
 *    M107 M104 S0 M140 S0 M83 G1 E-2  M114 E:3.00
 *    G92 E10 G1 E1 M114               E:11.00   the old cool-down left E relative
 * B  M82 ... E5, M107 M104 S0.00 T0 M140 S0.00 G92 E0 G1 E-2 F2400
 *                                     M114 E:-2.00
 *    G92 E10 G1 E1 M114               E:1.00    absolute kept
 * C  M83 ... E5, the same cool-down   M114 E:-2.00
 *    G92 E10 G1 E1 M114               E:11.00   relative kept
 * D  M83 G90 G92 E10 G1 E1 M114       E:1.00    G90 clears M83 as well
 * E  M104 S0.00 T1                    echo:M104 Invalid extruder 1, then ok
 * </pre>
 */
public final class CoolDownProbe {

    private CoolDownProbe() {
    }

    private static final List<String> MODE_CHECK = List.of("G92 E10", "G1 E1 F2400", "M114");

    public static void main(String[] args) throws InterruptedException {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;

        System.out.printf("connecting to %s:%d%n", host, port);
        var terminal = new TerminalManager(new ConnectionDetails(host, port)).connect()
                .block(Duration.ofSeconds(10));
        Objects.requireNonNull(terminal, "no connection to " + host + ":" + port);
        var queue = new PublisherQueue<String, Priority>();
        terminal.observeTraffic(line -> {
            if (line.direction() == TerminalTraffic.Direction.SENT || !line.raw().startsWith("T:")) {
                System.out.printf("%s %s%n", line.direction() == TerminalTraffic.Direction.SENT ? "->" : "<-",
                        line.raw());
            }
        });
        Disposable replies = terminal.messageFlux().subscribe();
        Disposable sending = terminal.start(Flux.from(queue)).subscribe();
        Thread.sleep(3000); // past the boot banner

        run(queue, "setup", List.of("M155 S0", "M302 P1"));
        run(queue, "A control: old cool-down from an absolute print",
                concat(List.of("M82", "G92 E0", "G1 E5 F2400", "M114",
                        "M107", "M104 S0", "M140 S0", "M83", "G1 E-2 F2400", "M114"), MODE_CHECK));
        run(queue, "B new cool-down from an absolute print",
                concat(List.of("M82", "G92 E0", "G1 E5 F2400", "M114",
                        "M107", "M104 S0.00 T0", "M140 S0.00", "G92 E0", "G1 E-2 F2400", "M114"), MODE_CHECK));
        run(queue, "C new cool-down from a relative print",
                concat(List.of("M83", "G92 E0", "G1 E5 F2400", "M114",
                        "M107", "M104 S0.00 T0", "M140 S0.00", "G92 E0", "G1 E-2 F2400", "M114"), MODE_CHECK));
        run(queue, "D does G90 clear M83?", concat(List.of("M83", "G90"), MODE_CHECK));
        run(queue, "E a hotend the machine does not have", List.of("M104 S0.00 T1", "M82"));

        sending.dispose();
        replies.dispose();
        terminal.stop();
        System.exit(0);
    }

    private static void run(PublisherQueue<String, Priority> queue, String title, List<String> blocks)
            throws InterruptedException {
        System.out.println();
        System.out.println("=== " + title + " ===");
        queue.addPublisher(Priority.REGULAR, Flux.fromIterable(blocks));
        Thread.sleep(2000);
    }

    private static List<String> concat(List<String> a, List<String> b) {
        return java.util.stream.Stream.concat(a.stream(), b.stream()).toList();
    }
}
