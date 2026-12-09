package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.TerminalTraffic;
import org.qw3rtrun.p3d.terminal.msg.Priority;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Issue #194: whether a host whose printer answers {@code B0} can still send. {@code B} is the free
 * space in Marlin's command buffer as of the {@code ok} that carried it, it is revised by nothing but
 * another {@code ok}, and an {@code ok} is earned by nothing but another block - so {@code B0} with
 * nothing outstanding is a door the host shut on itself, and the only question is whether it opens.
 * The answer is a count of blocks written, and it is binary.
 *
 * <p>Two phases, and the first is the control:
 *
 * <ol>
 *   <li><strong>Dwells from this host alone.</strong> Twelve {@code G4 P400} offered to the send
 *       window, nothing else touching the machine. This <em>cannot</em> reach the state, and showing
 *       that is the point - the window never sends more than the last {@code B} allowed, so the loop
 *       is self-limiting and settles with slots to spare.</li>
 *   <li><strong>The same host commands during a card print.</strong> A file of dwells is uploaded and
 *       started, so the card reader holds the command buffer full while this host is otherwise idle,
 *       and twenty {@code M27} polls are offered into that. This is the state a print really holds,
 *       and the one the capture below was taken in.</li>
 * </ol>
 *
 * <p>A hand-run probe and not a test: it needs a listener on the far end, so it must never be part
 * of {@code check}. Run it with {@code gradlew :backend:terminal:probeBlockQueueFloor}.
 *
 * <p>Usage: {@code BlockQueueFloorProbe [host] [port] [budgetSeconds]}, defaulting to
 * {@code localhost 8099 45}. It moves nothing - every line it sends or prints is a {@code G4}, which
 * only waits - and it deletes the file it wrote on the way out. It needs a quiet machine, and phase 1
 * is where that shows: its control asserts no {@code B0} was seen <em>at all</em>, so a run that meets
 * a print someone left going, or a simulator still rebooting from the previous disconnect, fails for
 * reasons that say nothing about the floor. The answer to either is to run it again.
 *
 * <h2>What the reference run measured</h2>
 *
 * <p>2026-12-09 against MarlinSim (Marlin bugfix-2.1.x) on {@code localhost:8099}.
 *
 * <p><strong>Phase 1, the control.</strong> Identical with the floor and without it - 12 of 12
 * written, <strong>no {@code B0} at all</strong>, lowest {@code B} seen 1, grants
 * {@code [3, 1, 1, 1, 1, 1, 1, 1, 1, 1]}: the window sends three while the printer reports
 * {@code B3} and then exactly one per acknowledgement, so it refills the buffer no faster than the
 * firmware empties it and the count never reaches the bottom. A host pacing itself off {@code B}
 * cannot drive {@code B} to zero. That is why this defect is a card-print defect, and why no probe
 * before this one met it.
 *
 * <p><strong>Phase 2, during the card print.</strong> The second producer is the card reader, and
 * every acknowledgement of a host command comes back {@code B0}:
 *
 * <pre>
 * -&gt; N109 M27*30  -&gt; N110 M27*22  -&gt; N111 M27*23        (one grant of 3, the last B3 bought)
 * &lt;- SD printing byte 53/810
 * &lt;- ok N109 P15 B0
 * &lt;- ok N110 P15 B0
 * &lt;- ok N111 P15 B0     grant 1   -&gt; N112 M27*20       &lt;-- the closed door, opened
 * &lt;- ok N112 P15 B0     grant 1   -&gt; N113 M27*21
 * ... one block per B0 acknowledgement, about 1.6 s apart, to the twentieth
 * blocks written 20 of 20, B0 acks 19, lowest B 0, written after a B0 yes
 * grants [3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1]
 * </pre>
 *
 * <p>The same phase against the unfloored code, which is the control for the fix. <strong>No run of
 * this probe produces the column below</strong>: it was taken on this branch with the floor in
 * {@code canProcess()} switched off by a {@code false &&} in front of its guard - arithmetically the
 * expression {@code master} has - so reproducing it means commenting the floor out again and running
 * phase 2.
 *
 * <pre>
 * &lt;- ok N109 P15 B0
 * &lt;- ok N110 P15 B0
 * &lt;- ok N111 P15 B0     (no grant)                     &lt;-- and nothing, ever again
 * blocks written 3 of 20, B0 acks 3, lowest B 0, written after a B0 no
 * grants [3]
 * </pre>
 *
 * <p>Two facts the capture settles. The firmware <strong>accepts a block written while it last
 * reported {@code B0}</strong>: every poll from {@code N112} on went out at {@code B0} and every one
 * was answered {@code ok N<n> P15 B0}, with no {@code Error:} and no {@code Resend:} - at most one
 * block waits in the serial receive ring while the command buffer is full, which is why the floor is
 * one and not the window's four. And the firmware <strong>volunteers no {@code ok} of its own</strong>:
 * the unfloored run sat at three written for the whole 45-second budget, with the print running on
 * and the reply stream alive (its auto-reports kept arriving), so the stall is permanent rather than
 * slow recovery - as the {@code :app} capture in {@code canProcess()}'s javadoc also found,
 * outliving the print it began in.
 */
public final class BlockQueueFloorProbe {

    private BlockQueueFloorProbe() {
    }

    /** More than the four a {@code BUFSIZE} of 4 holds, so phase 1 runs on past a full buffer. */
    private static final int DWELLS = 12;

    /** Enough polls that a stall is unmistakable, and few enough to fit the budget one per
     * acknowledgement. */
    private static final int POLLS = 20;

    private static final String DWELL = "G4 P400";

    /**
     * The printed file: 90 half-second dwells, so the card reader holds the command buffer full for
     * about 45 seconds. That has to outlast phase 2, which is paced by the firmware at roughly one
     * poll per freed slot - measured at 1.2 s each, since the card reader is competing for the same
     * slots - and a 60-line file did not: the budget caught the last two polls after the print had
     * already ended.
     */
    private static final String PRINTED_DWELL = "G4 P500";
    private static final int PRINTED_LINES = 90;
    private static final String FILE = "b0floor.gco";

    /** Whichever phase is being measured; the traffic observer reports into it. */
    private static volatile Census current;

    /**
     * {@code Error:}/{@code Resend:} lines, which invalidate a run rather than being part of it. A
     * firmware that was not power-cycled remembers the line it last accepted, so a probe started
     * while the simulator is still up from the previous run opens a drifted session, and the replay
     * storm that follows writes each block more than once - which this probe counts as blocks
     * written. Measured as noise: one such run reported "19 of 12" in phase 1.
     */
    private static final AtomicInteger drift = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;
        var budget = Duration.ofSeconds(args.length > 2 ? Long.parseLong(args[2]) : 45);

        System.out.printf("connecting to %s:%d%n", host, port);
        var manager = new TerminalManager(new ConnectionDetails(host, port));
        var terminal = manager.connect().block(Duration.ofSeconds(10));
        Objects.requireNonNull(terminal, "no connection to " + host + ":" + port);

        terminal.observeTraffic(BlockQueueFloorProbe::observe);
        Disposable replies = terminal.messageFlux().subscribe();

        var queue = new PublisherQueue<String, Priority>();
        Disposable sending = terminal.start(Flux.from(queue)).subscribe();

        System.out.println();
        System.out.printf("=== phase 1 (control): %d dwells from this host alone ===%n", DWELLS);
        var alone = new Census("host alone", DWELL, DWELLS);
        current = alone;
        queue.addPublisher(Priority.REGULAR, offer(DWELLS, DWELL, alone));
        var aloneDone = alone.all.await(budget.toSeconds(), TimeUnit.SECONDS);
        // Let the dwells this phase queued run out, so the upload below starts on an idle machine.
        Thread.sleep(3000);

        System.out.println();
        System.out.printf("=== uploading and starting %s ===%n", FILE);
        current = null;
        queue.addPublisher(Priority.REGULAR, Flux.just("M21", "M30 " + FILE))
                .block(Duration.ofSeconds(30));
        queue.addExclusivePublisher(Priority.REALTIME, Flux.fromIterable(printedFile()))
                .block(Duration.ofSeconds(60));
        queue.addPublisher(Priority.REGULAR, Flux.just("M23 " + FILE, "M24"))
                .block(Duration.ofSeconds(30));
        Thread.sleep(1000);

        System.out.println();
        System.out.printf("=== phase 2: %d M27 polls while the card print holds the buffer ===%n", POLLS);
        var printing = new Census("during a card print", "M27", POLLS);
        current = printing;
        queue.addPublisher(Priority.BACKGROUND, offer(POLLS, "M27", printing));
        var printingDone = printing.all.await(budget.toSeconds(), TimeUnit.SECONDS);

        current = null;
        // After the report, and forgiving: a stalled window cannot clean up either, and the census
        // is the measurement - losing it to the symptom would be perverse.
        System.out.println();
        System.out.println("=== checks ===");
        alone.report(DWELLS);
        printing.report(POLLS);
        System.out.println();
        if (alone.b0.get() > 0) {
            System.out.println("  !! phase 1 reached B0, which it is not supposed to be able to do -");
            System.out.println("     the control no longer explains why this needs a card print.");
        }
        if (printing.b0.get() == 0) {
            System.out.println("  !! phase 2 never saw a B0, so the state was not reproduced and");
            System.out.println("     nothing here measures the floor. Is the print actually running?");
        }
        if (drift.get() > 0) {
            System.out.printf("  !! %d Error:/Resend: line(s) - this session was drifted, so the%n",
                    drift.get());
            System.out.println("     counts above include replays and measure nothing. Let the");
            System.out.println("     simulator finish rebooting and run it again.");
        }

        try {
            queue.addPublisher(Priority.REGULAR, Flux.just("M524", "M30 " + FILE))
                    .block(Duration.ofSeconds(20));
        } catch (RuntimeException stalled) {
            System.out.printf("  !! could not stop the print and delete %s: %s%n", FILE, stalled);
        }

        sending.dispose();
        replies.dispose();
        terminal.stop();
        System.exit(aloneDone && printingDone && printing.b0.get() > 0 && printing.afterB0.get()
                && alone.b0.get() == 0 && drift.get() == 0 ? 0 : 1);
    }

    /** One phase's blocks, request-driven so the grants measure {@code canProcess()} and not a
     * source pushing. */
    private static Flux<String> offer(int count, String payload, Census census) {
        return Flux.range(1, count).map(i -> payload)
                .doOnRequest(n -> System.out.printf("   grant %d%n", n))
                .doOnRequest(census.grants::add);
    }

    /** Inert content: a {@code G4} waits and moves nothing, so a file printed by accident later
     * cannot damage a machine. */
    private static List<String> printedFile() {
        var transfer = new ArrayList<String>();
        transfer.add("M28 " + FILE);
        for (int i = 0; i < PRINTED_LINES; i++) {
            transfer.add(PRINTED_DWELL);
        }
        transfer.add("M29");
        return transfer;
    }

    private static void observe(TerminalTraffic line) {
        var raw = line.raw();
        var census = current;
        if (line.direction() == TerminalTraffic.Direction.SENT) {
            System.out.printf("-> %s%n", raw);
            if (census != null && raw.contains(census.marker)) {
                census.wrote();
            }
            return;
        }
        System.out.printf("<- %-28s %s%n", raw, line.decodedAs() == null ? "" : "[" + line.decodedAs() + "]");
        if (raw.startsWith("Resend:") || raw.startsWith("Error:")) {
            drift.incrementAndGet();
        }
        if (census != null && raw.startsWith("ok")) {
            census.acknowledged(blockQueue(raw));
        }
    }

    /** The {@code B} field of an advanced {@code ok}, or -1 when the line carries none. Read here
     * rather than off {@code messageFlux()} because an {@code ok} is window credit and never reaches
     * the bus - the traffic observer is the only place a probe can see one. */
    private static int blockQueue(String ok) {
        int at = ok.lastIndexOf(" B");
        if (at < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(ok.substring(at + 2).trim());
        } catch (NumberFormatException notACount) {
            return -1;
        }
    }

    /** What one phase saw: how much went out, what the printer reported about its buffer, and
     * whether anything was written after it said there was no room. */
    private static final class Census {

        private final String name;
        private final String marker;
        private final CountDownLatch all;
        private final List<Long> grants = new CopyOnWriteArrayList<>();
        private final AtomicInteger blocks = new AtomicInteger();
        private final AtomicInteger b0 = new AtomicInteger();
        private final AtomicInteger lowestB = new AtomicInteger(Integer.MAX_VALUE);
        private final AtomicBoolean afterB0 = new AtomicBoolean();

        private Census(String name, String marker, int expected) {
            this.name = name;
            this.marker = marker;
            this.all = new CountDownLatch(expected);
        }

        private void wrote() {
            blocks.incrementAndGet();
            if (b0.get() > 0) {
                afterB0.set(true);
            }
            all.countDown();
        }

        private void acknowledged(int blockQueue) {
            if (blockQueue < 0) {
                return;
            }
            lowestB.updateAndGet(low -> Math.min(low, blockQueue));
            if (blockQueue == 0) {
                b0.incrementAndGet();
            }
        }

        private void report(int expected) {
            System.out.printf("  %-22s blocks written %s (%d of %d), B0 acks %d, lowest B %s,"
                            + " written after a B0 %s%n",
                    name,
                    blocks.get() == expected ? "PASS" : "FAIL", blocks.get(), expected,
                    b0.get(),
                    lowestB.get() == Integer.MAX_VALUE ? "none seen" : lowestB.get(),
                    afterB0.get() ? "yes" : "no");
            System.out.printf("  %-22s what canProcess() asked for: %s%n", "", grants);
        }
    }
}
