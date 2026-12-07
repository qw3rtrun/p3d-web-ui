package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.TerminalTraffic;
import org.qw3rtrun.p3d.g.marlin.event.FirmwareInfoRs;
import org.qw3rtrun.p3d.g.marlin.event.SdFileOpened;
import org.qw3rtrun.p3d.g.marlin.event.TemperatureRs;
import org.qw3rtrun.p3d.terminal.msg.Priority;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Settles the two unmeasured assumptions under issue #186's "preheat while the file transfers":
 * <b>(A)</b> that a set-and-continue temperature command is acknowledged in milliseconds while a
 * wait-for-temperature one is not, and <b>(B)</b> that a preheat issued just before an SD transfer
 * reaches the wire as a command rather than being written into the file. A hand-run probe, not a
 * test - it needs a listener, heats both heaters and writes to the card, so it must never be part of
 * {@code check}. {@link SdUploadProbe} is the model and the structure is deliberately the same:
 * everything goes through {@link TerminalManager}, {@link HostTerminal} and {@link PublisherQueue},
 * which is the only way to exercise what is being measured.
 *
 * <p><b>Why a byte count settles the leak question.</b> {@code M28 <name>} turns the wire into a file
 * sink until {@code M29}, so a command from another source reaching the wire in between is silently
 * stored in the file and acknowledged exactly as if it had run. The firmware strips the {@code N}
 * word and the checksum before writing ({@code SdWriteProbe} established that), so a finished file is
 * exactly its payloads plus a {@code CRLF} each - one byte over what was uploaded is a file something
 * got into. The size is read back with {@code M23}'s decoded {@code File opened: <name> Size: <n>}.
 * There is no Marlin command that reads a file's bytes back, so the size and the {@code ->} trace are
 * the whole evidence; nothing here prints stored content it could not obtain.
 *
 * <p><b>Why the competitor must hold demand.</b> A {@code Flux.just} preheat spends its demand
 * instantly and completes, so nothing is left holding demand when the transfer is queued and the race
 * cannot fire - that is the trap {@link SdUploadProbe}'s first version fell into. {@link HeldPreheat}
 * is handed demand, sits on it for {@link #HOLD} and only then spends it, which is the real hazard: a
 * source given demand <em>before</em> the transfer was queued. Run 3 is that case, with a shared
 * transfer as its control, because a clean exclusive result means nothing unless the shared one
 * proves the race can fire at all.
 *
 * <p><b>Five connections, each with a settle and a printed handshake.</b> A run started straight
 * after another can land on a machine that is mid-boot, or - as this capture found - on one that
 * never rebooted and is still warm and still draining the previous session's acknowledgements. The
 * settle window's lines and the {@code M115} identification are printed for exactly that reason, so
 * the condition a number was measured in is in the output rather than assumed.
 *
 * <p>Usage: {@code SdPreheatProbe [host] [port]}, defaulting to {@code localhost 8099}.
 *
 * <h2>What was captured, MarlinSim on {@code localhost:8099}, 2026-12-04 - two runs</h2>
 *
 * <p>The handshake identified it the same way on all ten connections:
 * {@code FIRMWARE_NAME:Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)},
 * {@code MACHINE_TYPE:MarlinSim}, {@code PROTOCOL_VERSION:1.0},
 * {@code Cap:SDCARD:1 Cap:SD_WRITE:1 Cap:AUTOREPORT_TEMP:1}. Run A started from a genuinely cold
 * machine ({@code T:25.00 /0.00 B:25.00 /0.00}); run B, started minutes later, found the hotend at
 * 37.67 C and the bed at 35.67 C, with run A's {@code ok N52}/{@code ok N53} and
 * {@code //action:notification Print Paused} still arriving in its settle window. <b>So this
 * simulator did not reboot when the previous client disconnected</b>, and the handshake is what makes
 * that visible rather than silent.
 *
 * <h3>Run 1, assumption A - the four acknowledgement latencies</h3>
 *
 * <pre>
 *                  run A (from 25.00 C)      run B (from 37.67 C)
 * M104 S40                    10 ms                      6 ms
 * M140 S40                     4 ms                      5 ms
 * M109 S40                37,636 ms                 11,922 ms
 * M190 S40                50,464 ms                 26,215 ms
 * the switch-offs   M104 S0 2 ms, M140 S0 3 ms  |  M104 S0 6 ms, M140 S0 8 ms
 * </pre>
 *
 * <p><b>Assumption A holds, by three to four orders of magnitude.</b> {@code M104}/{@code M140} are
 * acknowledged in single-digit milliseconds with nothing in between but an
 * {@code //action:notification E1 Heating...} / {@code Bed Heating...}. {@code M109}/{@code M190}
 * block the command queue for the whole heat-up <em>and</em> a residency wait, and announce it on the
 * wire the whole time - 20 and 42 replies arrived between the block and its {@code ok} in run B:
 *
 * <pre>
 * -&gt; N9 M109 S40*85
 * &lt;- //action:notification E1 Heating...        [ActionRs]
 * &lt;-  T:37.67 /40.00 B:35.60 /0.00 &#64;:0 B&#64;:0 W:?
 * &lt;-  T:38.44 /40.00 B:35.33 /0.00 &#64;:33 B&#64;:0 W:?
 * &lt;- echo:busy: processing                     [BusyNotice]
 *    (... climbing, then W: counting 9 down to 0 ...)
 * &lt;-  T:40.29 /40.00 B:35.33 /0.00 &#64;:0 B&#64;:0 W:0
 * &lt;- ok N9 P15 B3                              [AdvancedOkRs]   +11,922 ms
 * </pre>
 *
 * <p>Three things in that worth not re-deriving. The {@code W:} field is the residency countdown and
 * it is the reason a hotend that reaches 40 C in seconds still costs ten: the wait is 0.3 C/s of
 * heating plus ten seconds of holding. The {@code echo:busy: processing} lines mean the send window is
 * told the printer has stalled (they are routed to {@code onBusy}), so a preheat sent this way does
 * not merely delay the transfer - it zeroes {@code sentWithoutAck} repeatedly while it runs. And the
 * duration is dominated by the starting temperature, not by the target: the identical {@code M109 S40}
 * took 37.6 s from 25 C and 11.9 s from 37.67 C.
 *
 * <h3>Runs 2 and 3, assumption B - 675 bytes expected, and where the preheat landed</h3>
 *
 * <p>41 payload lines ({@code G90} plus 40 {@code M118 P0 line n}) plus a CRLF each = 675 bytes.
 * Identical in both runs:
 *
 * <pre>
 * run 2 treatment  pre1.gco  675  exact   both preheat lines before M28   M28 at +2 ms
 * run 2 control    ctl1.gco  675  exact   no preheat                      M28 at +0 ms
 * run 3 treatment  pre2.gco  675  exact   both preheat lines before M28   M28 at +1,316 ms
 * run 3 control    ctl2.gco  685  +10     M104 before M28, M140 INSIDE    M28 at +1,304 ms
 * </pre>
 *
 * <p><b>Assumption B holds, and only because the transfer is queued with
 * {@code addExclusivePublisher}.</b> The two clean runs are not a quiet moment: run 3's control is the
 * same held preheat against a <em>shared</em> transfer, and it put {@code M140 S40} into the file -
 * {@code N7 M28 ctl2.gco}, {@code N8 G90}, <b>{@code N9 M140 S40}</b>, {@code N10 M118 P0 line 0} -
 * for exactly the 10 bytes {@code M140 S40\r\n} is. Nothing anywhere reported a problem: the firmware
 * answered {@code ok N9 P15 B2} for the line it had stored, the transfer completed, and only the byte
 * count says the file is wrong and the bed never heated.
 *
 * <p><b>And the exclusive slot buys that at a measured price.</b>
 * {@code PublisherQueue.headThatMayRun} withholds demand from an exclusive head while any other
 * source still holds some, so run 3's treatment did not open the file until the held preheat had spent
 * its demand: {@code M28} reached the wire <b>1,316 ms</b> after the transfer was queued, against
 * 2 ms in run 2 where the preheat had already spent. A preheat that holds demand therefore delays the
 * transfer rather than corrupting it, which is the right way round.
 */
public final class SdPreheatProbe {

    private SdPreheatProbe() {
    }

    private static final Duration CONNECT = Duration.ofSeconds(10);

    /** Long enough for a simulator that rebooted on the previous run's disconnect to finish booting. */
    private static final Duration SETTLE = Duration.ofMillis(2500);

    /** Per command in run 1. A timeout here IS the measurement for {@code M109}. */
    private static final Duration ACK_BUDGET = Duration.ofSeconds(180);

    private static final Duration SHORT_ACK = Duration.ofSeconds(20);
    private static final Duration TRANSFER = Duration.ofSeconds(120);

    /** How often {@link HeldPreheat} looks at its demand once it has decided to spend it. */
    private static final Duration TICK = Duration.ofMillis(15);

    /** How long {@link HeldPreheat} sits on granted demand - long enough for the transfer to be
     * queued and, in the shared control, to be well under way. */
    private static final Duration HOLD = Duration.ofMillis(1500);

    /** A harmless target the simulator reaches in seconds; every run follows it with {@code S0}. */
    private static final String HOT_ON = "M104 S40";
    private static final String BED_ON = "M140 S40";
    private static final String HOT_OFF = "M104 S0";
    private static final String BED_OFF = "M140 S0";

    /** What a preheat the run queues alongside the transfer looks like. */
    private enum Preheat {
        /** No preheat at all - the control for the file size. */
        NONE,
        /** {@code Flux.just}: spends its demand before the transfer is queued. */
        SPENT,
        /** {@link HeldPreheat}: granted demand before the transfer was queued, spent after. */
        HELD
    }

    /**
     * The file's content - long enough that a held preheat has many lines to cut in between.
     *
     * <p>Every line is inert on purpose, the same choice {@link SdUploadProbe} makes: {@code M118}
     * prints a message and moves nothing and {@code G90} is idempotent, so a file printed by accident
     * later cannot damage a machine.
     */
    private static List<String> content() {
        var lines = new ArrayList<String>();
        lines.add("G90");
        for (int i = 0; i < 40; i++) {
            lines.add("M118 P0 line " + i);
        }
        return lines;
    }

    /** What the card should report if nothing leaked: the payloads plus a CRLF each. */
    private static long expectedSize(List<String> lines) {
        long total = 0;
        for (var line : lines) {
            total += line.getBytes(StandardCharsets.UTF_8).length + 2;
        }
        return total;
    }

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;

        latencies(host, port);

        var treated2 = transfer(host, port, "RUN 2 TREATMENT - preheat that spends its demand, exclusive transfer",
                "pre1.gco", Preheat.SPENT, true);
        var control2 = transfer(host, port, "RUN 2 CONTROL - no preheat at all, exclusive transfer",
                "ctl1.gco", Preheat.NONE, true);
        var treated3 = transfer(host, port, "RUN 3 TREATMENT - preheat HOLDING demand, exclusive transfer",
                "pre2.gco", Preheat.HELD, true);
        var control3 = transfer(host, port, "RUN 3 CONTROL - the same held preheat, SHARED transfer",
                "ctl2.gco", Preheat.HELD, false);

        System.out.println();
        System.out.println("################ what to read out of it ################");
        System.out.println();
        System.out.println("--- assumption B: did a preheat leak into the file? ---");
        for (var result : List.of(treated2, control2, treated3, control3)) {
            System.out.println("  " + result);
        }
        System.out.println();
        System.out.println("  treatment vs control, run 2: " + compare(treated2, control2));
        System.out.println("  treatment vs control, run 3: " + compare(treated3, control3));
        System.out.println();
        if (control3.intact()) {
            System.out.println("  !! run 3's SHARED control came back clean, so the held preheat never");
            System.out.println("     actually got into the file and run 3's exclusive leg proves nothing.");
            System.out.println("     Lengthen HOLD or the file and run it again.");
        } else {
            System.out.println("  Run 3's shared control came back too long, which is the held preheat");
            System.out.println("  reaching the wire between M28 and M29. That is what makes the exclusive");
            System.out.println("  leg a measurement of the mechanism rather than of a quiet moment.");
        }
    }

    private static String compare(Result treatment, Result control) {
        if (!treatment.measured() || !control.measured()) {
            return "one of the two was not measured";
        }
        long difference = treatment.actual() - control.actual();
        if (difference == 0) {
            return "identical at " + treatment.actual() + " bytes - nothing leaked into either";
        }
        var bigger = difference > 0 ? treatment : control;
        return String.format("%s is %d byte(s) longer, so a preheat leaked into it",
                bigger.file(), Math.abs(difference));
    }

    // ----- run 1: acknowledgement latency of the four temperature commands -------------------

    /**
     * One connection, four commands, each timed from its framed block being written to the next
     * {@code ok}. The order is a measurement decision: {@code M104} and {@code M140} are measured
     * first, so that a stalled {@code M109} cannot contaminate the two numbers the feature's design
     * rests on. If {@code M109} does not return inside {@link #ACK_BUDGET} the window is still owed
     * its {@code ok} and everything after it is reported as not independent.
     */
    private static void latencies(String host, int port) throws Exception {
        var session = open(host, port, "RUN 1 - acknowledgement latency, no transfer in progress");
        try {
            System.out.println();
            System.out.println("--- M104/M140, set-and-continue ---");
            long hotSet = session.timed(HOT_ON, ACK_BUDGET);
            long hotClear = session.timed(HOT_OFF, SHORT_ACK);
            long bedSet = session.timed(BED_ON, ACK_BUDGET);
            long bedClear = session.timed(BED_OFF, SHORT_ACK);

            System.out.println();
            System.out.println("--- M109/M190, wait-for-temperature ---");
            System.out.println("  reading before M109: " + session.reading());
            System.out.println("  (a hotend already at or above 40 C makes the M109 number meaningless -"
                    + " M109 S only waits while heating)");
            long waitHot = session.timed("M109 S40", ACK_BUDGET);
            long waitHotClear = session.timed(HOT_OFF, SHORT_ACK);

            System.out.println("  reading before M190: " + session.reading());
            long waitBed = session.timed("M190 S40", ACK_BUDGET);
            long waitBedClear = session.timed(BED_OFF, SHORT_ACK);

            System.out.println();
            System.out.println("=== RUN 1 RESULT - the four acknowledgement latencies ===");
            System.out.printf("  M104 S40   %s%n", ms(hotSet));
            System.out.printf("  M140 S40   %s%n", ms(bedSet));
            System.out.printf("  M109 S40   %s%n", ms(waitHot));
            System.out.printf("  M190 S40   %s%n", ms(waitBed));
            System.out.printf("  (the switch-offs: M104 S0 %s, M140 S0 %s, after M109 %s, after M190 %s)%n",
                    ms(hotClear), ms(bedClear), ms(waitHotClear), ms(waitBedClear));
            System.out.println();
            verdict(hotSet, bedSet, waitHot, waitBed);
        } finally {
            session.close();
        }
    }

    /** The one conclusion run 1 is allowed to draw, including the inconclusive one. */
    private static void verdict(long hotSet, long bedSet, long waitHot, long waitBed) {
        boolean setIsFast = hotSet >= 0 && hotSet < 1000 && bedSet >= 0 && bedSet < 1000;
        boolean waitBlocks = waitHot < 0 || waitHot >= 1000 || waitBed < 0 || waitBed >= 1000;
        if (setIsFast && waitBlocks) {
            System.out.println("  -> M104/M140 answer immediately and M109/M190 do not, so assumption A");
            System.out.println("     holds on this printer: a preheat ahead of a transfer must be M104/M140.");
            return;
        }
        if (setIsFast) {
            System.out.println("  -> !! BOTH forms answered immediately. This simulator does NOT model");
            System.out.println("     M109/M190 blocking, so the measurement is INCONCLUSIVE - it does not");
            System.out.println("     show M109 is safe, only that this peer does not reproduce the stall.");
            return;
        }
        System.out.println("  -> !! even M104/M140 did not answer promptly, so nothing was measured here;");
        System.out.println("     look at the wire trace above before reading anything into the numbers.");
    }

    private static String ms(long millis) {
        return millis < 0 ? "TIMED OUT - no ok came back inside the budget" : millis + " ms";
    }

    // ----- runs 2 and 3: where does a preheat land relative to M28/M29? ----------------------

    /** What one transfer run found: the size the card reported, and where the preheat landed. */
    private record Result(String label, String file, boolean measured, long expected, long actual,
                          String where, long startDelay) {

        boolean intact() {
            return measured && expected == actual;
        }

        @Override
        public String toString() {
            if (!measured) {
                return String.format("%-66s %s: nothing was measured", label, file);
            }
            long over = actual - expected;
            var size = over == 0
                    ? String.format("exact at %d bytes", actual)
                    : String.format("%d bytes, %+d over expected %d", actual, over, expected);
            return String.format("%-66s %s: %s%n      the preheat: %s%n      M28 reached the wire %d ms"
                            + " after the transfer was queued", label, file, size, where, startDelay);
        }
    }

    private static Result transfer(String host, int port, String label, String file,
                                   Preheat preheat, boolean exclusive) throws Exception {
        var session = open(host, port, label);
        var lines = content();
        var expected = expectedSize(lines);
        try {
            // Mount and clear any leftover of this name, and WAIT for it: REALTIME outranks REGULAR,
            // so an unawaited M30 runs after the M28 that created the file and deletes it again.
            session.queue.addPublisher(Priority.REGULAR, Flux.just("M21", "M30 " + file))
                    .block(SHORT_ACK);

            var held = new HeldPreheat();
            switch (preheat) {
                case SPENT -> {
                    session.queue.addPublisher(Priority.REGULAR, Flux.just(HOT_ON, BED_ON));
                    Thread.sleep(300);
                }
                case HELD -> {
                    session.queue.addPublisher(Priority.REGULAR, held);
                    Thread.sleep(200);
                }
                case NONE -> {
                }
            }

            var transfer = new ArrayList<String>();
            transfer.add("M28 " + file);
            transfer.addAll(lines);
            transfer.add("M29");

            System.out.println();
            System.out.printf("--- the transfer: %s, %s ---%n", file,
                    exclusive ? "exclusive" : "SHARED (so anything holding demand can cut in)");
            long queuedAt = System.currentTimeMillis();
            Mono<Void> done = exclusive
                    ? session.queue.addExclusivePublisher(Priority.REALTIME, Flux.fromIterable(transfer))
                    : session.queue.addPublisher(Priority.REALTIME, Flux.fromIterable(transfer));

            boolean finished = true;
            try {
                done.block(TRANSFER);
                System.out.println("  the transfer finished");
            } catch (Exception failed) {
                finished = false;
                System.out.println("  !! the transfer did not finish: " + failed);
            }
            if (preheat == Preheat.HELD) {
                System.out.printf("  the held preheat sat on its demand for %d ms before spending it%n",
                        held.heldFor());
            }

            boolean answered = session.sizeOf(file, Duration.ofSeconds(30));
            if (preheat != Preheat.NONE) {
                session.queue.addPublisher(Priority.REGULAR, Flux.just(HOT_OFF, BED_OFF)).block(SHORT_ACK);
            }
            held.stop();

            var where = session.whereThePreheatLanded();
            long startDelay = session.sentAt("M28 ") - queuedAt;
            System.out.printf("  expected %d bytes (%d payload lines plus a CRLF each)%n", expected, lines.size());
            if (!finished || !answered) {
                System.out.println("  !! no size came back, so nothing was measured");
                return new Result(label, file, false, expected, 0, where, startDelay);
            }
            long actual = session.opened.get().getSize();
            System.out.printf("  the card reports %d bytes for %s%n", actual, session.opened.get().getFile());
            var result = new Result(label, file, true, expected, actual, where, startDelay);
            System.out.println("  -> " + result);
            return result;
        } finally {
            session.close();
        }
    }

    // ----- the session ------------------------------------------------------------------------

    private static Session open(String host, int port, String label) throws Exception {
        System.out.println();
        System.out.println("########################################################################");
        System.out.println("# " + label);
        System.out.println("########################################################################");
        var manager = new TerminalManager(new ConnectionDetails(host, port));
        var terminal = manager.connect().block(CONNECT);
        Objects.requireNonNull(terminal, "no connection to " + host + ":" + port);
        var session = new Session(terminal);
        session.handshake();
        return session;
    }

    /** One framed block and the {@code ok} that answered it, with everything that arrived between. */
    private static final class Ack {

        private final String payload;
        private final CountDownLatch done = new CountDownLatch(1);
        private final List<String> between = Collections.synchronizedList(new ArrayList<>());
        private volatile long sentAt;
        private volatile long ackAt;

        Ack(String payload) {
            this.payload = payload;
        }
    }

    /**
     * One connection with the traffic observer attached and the reply bus subscribed, driven the way
     * production drives it: {@link PublisherQueue} orders by priority, the send window decides when a
     * block goes out. Latches on the main thread are fine here - this is a {@code main}, not pipeline
     * code - and nothing in it blocks a pipeline thread.
     */
    private static final class Session implements AutoCloseable {

        private final HostTerminal terminal;
        private final PublisherQueue<String, Priority> queue = new PublisherQueue<>();
        private final Disposable sending;
        private final Disposable replies;

        /** Every line that crossed the wire, in order - one drain loop serialises the reports, so
         * the order here is the protocol's own. */
        private final List<TerminalTraffic> wire = Collections.synchronizedList(new ArrayList<>());

        private final AtomicReference<FirmwareInfoRs> firmware = new AtomicReference<>();
        private final AtomicReference<TemperatureRs<?>> temperature = new AtomicReference<>();
        private final AtomicReference<SdFileOpened> opened = new AtomicReference<>();
        private volatile CountDownLatch sawFirmware = new CountDownLatch(1);
        private volatile CountDownLatch sawSize = new CountDownLatch(1);
        private volatile CountDownLatch sawTemperature = new CountDownLatch(1);
        private volatile String sizeWanted = "";

        /** The command being timed, or null. Volatile: written from the main thread, read from
         * whichever thread is in the bus drain loop. */
        private volatile Ack awaiting;

        Session(HostTerminal terminal) {
            this.terminal = terminal;
            this.replies = terminal.messageFlux().subscribe(this::onReply);
            terminal.observeTraffic(this::onTraffic);
            this.sending = terminal.start(Flux.from(queue)).subscribe();
        }

        private void onReply(Object message) {
            if (message instanceof FirmwareInfoRs info) {
                firmware.set(info);
                sawFirmware.countDown();
            }
            if (message instanceof TemperatureRs<?> temp) {
                temperature.set(temp);
                sawTemperature.countDown();
            }
            if (message instanceof SdFileOpened file && file.getFile().equalsIgnoreCase(sizeWanted)) {
                opened.set(file);
                sawSize.countDown();
            }
        }

        private void onTraffic(TerminalTraffic line) {
            wire.add(line);
            boolean sent = line.direction() == TerminalTraffic.Direction.SENT;
            System.out.printf("  %s %-52s %s%n", sent ? "->" : "<-", line.raw(),
                    line.decodedAs() == null ? "" : "[" + line.decodedAs() + "]");

            var ack = this.awaiting;
            if (ack == null) {
                return;
            }
            if (sent) {
                if (ack.sentAt == 0 && line.raw().contains(ack.payload)) {
                    ack.sentAt = line.at();
                }
            } else if (ack.sentAt != 0 && ack.ackAt == 0) {
                // Every ok shape carries "Ok" in its decoded name - SimpleOkRs, AdvancedOkRs,
                // OkTemperatureRs - and no other reply does, so this is the acknowledgement.
                if (line.decodedAs() != null && line.decodedAs().contains("Ok")) {
                    ack.ackAt = line.at();
                    ack.done.countDown();
                } else {
                    ack.between.add(line.raw()
                            + (line.decodedAs() == null ? "" : "   [" + line.decodedAs() + "]"));
                }
            }
        }

        /** Prints the boot banner and the firmware identification, so a run that landed mid-boot is
         * visible in the output rather than silently wrong. */
        void handshake() throws Exception {
            Thread.sleep(SETTLE.toMillis());
            System.out.printf("  (%d line(s) crossed the wire while settling - the banner above)%n",
                    wire.size());
            timed("M155 S0", SHORT_ACK, false);
            timed("M115", SHORT_ACK, false);
            if (sawFirmware.await(15, TimeUnit.SECONDS)) {
                var info = firmware.get();
                System.out.println("  HANDSHAKE firmware : " + info.firmwareName());
                System.out.println("  HANDSHAKE machine  : " + info.machineType());
                System.out.println("  HANDSHAKE protocol : " + info.protocolVersion());
            } else {
                System.out.println("  !! no FIRMWARE_NAME came back, so this run may have landed mid-boot");
            }
            System.out.println("  HANDSHAKE reading  : " + reading());
        }

        /** The same, listing every reply that arrived between the block and its {@code ok} - what
         * run 1 measures and the only form the four temperature commands are sent with. */
        long timed(String command, Duration budget) throws Exception {
            return timed(command, budget, true);
        }

        /**
         * Sends one command and waits for the {@code ok} that answers it.
         *
         * @param detail whether to list the replies that arrived in between; off for the handshake,
         *               whose {@code M115} buries the run under 39 {@code Cap:} lines
         * @return the milliseconds between the framed block being written and the {@code ok}, or -1
         * when none came back inside {@code budget}
         */
        long timed(String command, Duration budget, boolean detail) throws Exception {
            var ack = new Ack(command);
            awaiting = ack;
            queue.addPublisher(Priority.REGULAR, Mono.just(command));
            boolean answered = ack.done.await(budget.toMillis(), TimeUnit.MILLISECONDS);
            awaiting = null;
            if (!answered) {
                System.out.printf("  ** %-10s TIMED OUT after %s with no ok (%d line(s) in between)%n",
                        command, budget, ack.between.size());
            } else {
                System.out.printf("  ** %-10s ok after %d ms, %d line(s) in between%n",
                        command, ack.ackAt - ack.sentAt, ack.between.size());
            }
            if (detail) {
                for (var line : ack.between) {
                    System.out.println("       between: " + line);
                }
            }
            return answered ? ack.ackAt - ack.sentAt : -1;
        }

        /**
         * An {@code M105} and what it answered. The {@code ok} is reported to the traffic observer
         * from inside {@code ReplyFlux.decode}, <em>before</em> the decoded value is pushed down the
         * pipeline, so the acknowledgement latch fires ahead of the reply reaching
         * {@code messageFlux()} - the first version of this read the field straight after the latch
         * and printed "no temperature report yet" every time. Hence a latch of its own.
         */
        String reading() throws Exception {
            sawTemperature = new CountDownLatch(1);
            timed("M105", SHORT_ACK, false);
            if (!sawTemperature.await(SHORT_ACK.toMillis(), TimeUnit.MILLISECONDS)) {
                return "(no temperature report came back)";
            }
            var temp = temperature.get();
            return "hotend " + show(temp, true) + ", bed " + show(temp, false);
        }

        private static String show(TemperatureRs<?> temp, boolean hotend) {
            var heater = hotend ? temp.getHotend() : temp.getBed();
            if (heater == null) {
                return "absent";
            }
            return heater.getCurrent().toPlainString()
                    + (heater.getTarget() == null ? "" : " -> " + heater.getTarget().toPlainString());
        }

        /** Asks the card how big the file is and waits for {@code M23}'s decoded answer. */
        boolean sizeOf(String file, Duration budget) throws Exception {
            sizeWanted = file;
            sawSize = new CountDownLatch(1);
            queue.addPublisher(Priority.EMERGENCY, Mono.just("M23 " + file));
            return sawSize.await(budget.toMillis(), TimeUnit.MILLISECONDS);
        }

        /** When a block whose payload contains {@code text} was written, or 0 if it never was. */
        long sentAt(String text) {
            synchronized (wire) {
                for (var line : wire) {
                    if (line.direction() == TerminalTraffic.Direction.SENT && line.raw().contains(text)) {
                        return line.at();
                    }
                }
            }
            return 0;
        }

        /**
         * Where each preheat line landed relative to the {@code M28}/{@code M29} window - the whole
         * answer to assumption B, read off the outbound side of the wire rather than inferred. Three
         * outcomes matter and only one is the feature working: before {@code M28} it preheats, between
         * {@code M28} and {@code M29} it is written into the file and preheats nothing, after
         * {@code M29} it preheats only once the transfer is already over.
         */
        String whereThePreheatLanded() {
            var sent = new ArrayList<String>();
            synchronized (wire) {
                for (var line : wire) {
                    if (line.direction() == TerminalTraffic.Direction.SENT) {
                        sent.add(line.raw());
                    }
                }
            }
            int open = -1;
            int close = -1;
            for (int i = 0; i < sent.size(); i++) {
                if (open < 0 && sent.get(i).contains("M28 ")) {
                    open = i;
                }
                if (close < 0 && sent.get(i).contains("M29")) {
                    close = i;
                }
            }
            var found = new ArrayList<String>();
            for (int i = 0; i < sent.size(); i++) {
                var raw = sent.get(i);
                if (!raw.contains(HOT_ON) && !raw.contains(BED_ON)) {
                    continue;
                }
                String position;
                if (open < 0) {
                    position = "no M28 was ever written";
                } else if (i < open) {
                    position = "before M28 - executed as a command, so it really preheats";
                } else if (close >= 0 && i > close) {
                    position = "after M29 - executed, but only once the transfer was over";
                } else {
                    position = "*** BETWEEN M28 AND M29 - WRITTEN INTO THE FILE ***";
                }
                found.add(raw.trim() + "  " + position);
            }
            if (found.isEmpty()) {
                return "no preheat was queued in this run";
            }
            return String.join("; ", found);
        }

        @Override
        public void close() {
            sending.dispose();
            replies.dispose();
            terminal.stop();
        }
    }

    /**
     * A preheat handed demand before the transfer was queued that does not spend it for
     * {@link #HOLD} - the case a {@code Flux.just} cannot produce, and the only one in which a
     * temperature command can still be on its way to the wire when {@code M28} has already opened the
     * file. Deliberately well-behaved: it never emits without demand, so it never trips
     * {@link PublisherQueue}'s overrun guard and a fixture failure cannot be mistaken for the thing
     * being measured.
     */
    private static final class HeldPreheat implements Publisher<String> {

        private final Requested demand = new Requested();
        private final Queue<String> lines = new ConcurrentLinkedQueue<>(List.of(HOT_ON, BED_ON));
        private final AtomicLong grantedAt = new AtomicLong();
        private final AtomicLong heldFor = new AtomicLong(-1);
        private volatile Disposable ticker;
        private volatile boolean stopped;

        long heldFor() {
            return heldFor.get();
        }

        void stop() {
            stopped = true;
            var running = ticker;
            if (running != null) {
                running.dispose();
            }
        }

        @Override
        public void subscribe(Subscriber<? super String> s) {
            s.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                    grantedAt.compareAndSet(0, System.currentTimeMillis());
                    demand.inc(n);
                }

                @Override
                public void cancel() {
                    stop();
                }
            });
            ticker = Schedulers.parallel().schedulePeriodically(() -> {
                long granted = grantedAt.get();
                if (stopped || granted == 0 || System.currentTimeMillis() - granted < HOLD.toMillis()) {
                    return;
                }
                if (demand.get() <= 0 || lines.isEmpty()) {
                    return;
                }
                demand.dec();
                heldFor.compareAndSet(-1, System.currentTimeMillis() - granted);
                s.onNext(lines.poll());
                if (lines.isEmpty()) {
                    stopped = true;
                    s.onComplete();
                }
            }, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public String toString() {
            return "held-preheat";
        }
    }
}
