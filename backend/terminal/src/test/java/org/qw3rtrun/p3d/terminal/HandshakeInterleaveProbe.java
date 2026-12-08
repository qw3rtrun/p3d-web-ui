package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.g.code.core.GEncoder;
import org.qw3rtrun.p3d.g.code.core.session.GSendWindow;
import org.qw3rtrun.p3d.g.marlin.MarlinG;
import org.qw3rtrun.p3d.g.marlin.command.GetCurrentPosition;
import org.qw3rtrun.p3d.g.marlin.command.ReportSDPrintStatus;
import org.qw3rtrun.p3d.g.marlin.command.TemperatureAutoReport;
import org.qw3rtrun.p3d.g.marlin.event.MarlinRsDecoder;
import org.qw3rtrun.p3d.g.protocol.AdvancedOkRs;
import org.qw3rtrun.p3d.g.protocol.BaseRsDecoder;
import org.qw3rtrun.p3d.g.protocol.ErrorRs;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.g.protocol.GRs;
import org.qw3rtrun.p3d.g.protocol.OkRs;
import org.qw3rtrun.p3d.g.protocol.ResendRs;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Issue #192: measures what one unasked {@code M27} costs when it lands in the middle of a session's
 * opening handshake. {@code PrinterState} opens a session as {@code M110 N0}, {@code M115},
 * {@code M155 S1}, {@code M114}, {@code M27} on a machine reporting {@code Cap:AUTOREPORT_POS:0} and
 * {@code Cap:SDCARD:1}; {@code SdStatusPoll} is eligible from the instant the link is re-established,
 * which is before the {@code M115} answer arrives, so on every session after the first its bare
 * {@code M27} can land between {@code M155 S1} and {@code M114}. CI saw exactly that. The decision
 * taken was to leave the production code alone because the extra read is harmless - this probe is
 * what turns "harmless" into a measurement.
 *
 * <p><strong>Two runs, each over its own freshly opened socket, and the first is the control.</strong>
 * Run 1 is the handshake as {@code PrinterState} sends it. Run 2 is the same sequence with one bare
 * {@code M27} inserted at the position the poll's task lands at. Both are printed in full and neither
 * is collapsed into the other: an interleaved run on its own cannot say whether what it shows is the
 * interleaving or just what this firmware does.
 *
 * <p><strong>Every block is numbered and checksummed, by {@code GSendWindow} itself</strong> - the
 * production framer in this module - because line numbering and ordering is the whole question.
 * {@code GSendWindow.reset(0)} frames the opening {@code M110 N0} with the number that was next and
 * then renumbers so the block behind it carries the same {@code N}, so on a fresh window both are
 * {@code N1}; that is what production puts on the wire and it is deliberately not corrected here. The
 * window is acknowledged after each answer, so only one block is ever outstanding and its capacity of
 * four is never reached.
 *
 * <p>A hand-run probe and not a test: it needs a listener on the far end, so it must never be part of
 * {@code check}. It prints and does not assert - reading it is the measurement.
 *
 * <p>Two properties of the simulator bound what can be concluded. It <strong>reboots when a client
 * disconnects</strong>, so run 2's socket can land mid-boot and read a banner as an answer - hence
 * the {@link #REBOOT_MS} pause between the runs and the {@link #BANNER_MS} banner drain before either
 * run's first block goes out. And it <strong>always has an SD card</strong>, so the no-card form of
 * {@code M27} ({@code echo:No SD card}) cannot be measured here at all: what this probe shows is the
 * cost of the extra read on a machine that answers it.
 *
 * <p>Usage: {@code HandshakeInterleaveProbe [host] [port]}, defaulting to {@code localhost 8099}.
 */
public final class HandshakeInterleaveProbe {

    private HandshakeInterleaveProbe() {
    }

    /** How long to leave the simulator alone between the runs, since disconnecting reboots it. */
    private static final int REBOOT_MS = 2500;

    /** How long to read a run's boot banner before its first block goes out. */
    private static final int BANNER_MS = 2500;

    /** The label the inserted block carries, and the only block the verdict expects to differ by. */
    private static final String INSERTED = "M27 (inserted)";

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;

        var control = run(host, port,
                "CONTROL - the handshake PrinterState opens a session with", false);

        TimeUnit.MILLISECONDS.sleep(REBOOT_MS);

        var interleaved = run(host, port,
                "INTERLEAVED - one bare M27 inserted between M155 S1 and M114", true);

        verdict(control, interleaved);
    }

    // ------------------------------------------------------------------------------- one run

    private static Run run(String host, int port, String title, boolean insert) throws Exception {
        var run = new Run(title);

        System.out.println();
        System.out.println("=================================================================");
        System.out.println("=== " + title);
        System.out.println("=================================================================");

        var payloads = new ArrayList<Named>();
        payloads.add(new Named("M115", enc(MarlinG.INSTANCE.m115())));
        payloads.add(new Named("M155 S1", enc(new TemperatureAutoReport(1))));
        if (insert) {
            payloads.add(new Named(INSERTED, enc(new ReportSDPrintStatus())));
        }
        payloads.add(new Named("M114", enc(new GetCurrentPosition())));
        payloads.add(new Named("M27", enc(new ReportSDPrintStatus())));

        var window = new GSendWindow();

        try (var socket = new Socket(host, port)) {
            var in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            var out = socket.getOutputStream();

            System.out.println();
            System.out.println("  -- boot banner, drained before the first block goes out --");
            for (var line : listen(socket, in, BANNER_MS)) System.out.println("  << " + line);

            block(socket, in, out, run, "M110 N0", window.getNext(), window.reset(0));

            for (var named : payloads) {
                var number = window.getNext();
                var framed = window.send(named.payload());
                if (framed == null) {
                    System.out.println("  !! the send window refused " + named.label()
                            + " - nothing was acknowledged, so the run stops here");
                    break;
                }
                block(socket, in, out, run, named.label(), number, framed);
                window.acknowledge();
            }
        }

        summarise(run);
        return run;
    }

    /**
     * Writes one framed block, reads its whole answer up to and including the {@code ok}, and records
     * the block's own {@code N} against the {@code N} the {@code ok} carried - which is the run's
     * measurement, one line per block.
     */
    private static void block(Socket socket, BufferedReader in, OutputStream out, Run run,
                              String label, int number, String framed) throws Exception {
        System.out.println();
        System.out.println("  >> " + framed);

        var replies = exchange(socket, in, out, framed);
        Integer okNumber = null;
        var bareOk = false;

        for (var line : replies) {
            var decoded = report(line);
            if (line.startsWith("FIRMWARE_NAME:")) {
                run.firmware = line;
            }
            if (decoded instanceof AdvancedOkRs ok) {
                okNumber = ok.getLineNumber();
            } else if (decoded instanceof OkRs<?>) {
                bareOk = true;
            } else if (decoded instanceof ErrorRs || line.startsWith("Error:")) {
                run.errors.add(line);
            } else if (decoded instanceof ResendRs || line.startsWith("Resend:")) {
                run.resends.add(line);
            }
        }

        run.blocks.add(new Measured(label, number, okNumber, bareOk, replies.size()));
    }

    // ------------------------------------------------------- what the run measured, per block

    private static void summarise(Run run) {
        System.out.println();
        System.out.println("  -- " + run.title + " --");
        System.out.println("  " + run.firmware);
        System.out.printf("  %-18s %7s %7s %7s %6s%n", "block", "sent N", "ok N", "match?", "lines");
        for (var m : run.blocks) {
            System.out.printf("  %-18s %7d %7s %7s %6d%n",
                    m.label(), m.number(), m.okAs(), m.matched() ? "yes" : "NO", m.replyLines());
        }
        System.out.printf("  %d block(s), %d Error: line(s), %d Resend: line(s)%n",
                run.blocks.size(), run.errors.size(), run.resends.size());
        run.errors.forEach(l -> System.out.println("    Error:  " + l));
        run.resends.forEach(l -> System.out.println("    Resend: " + l));
    }

    // --------------------------------------------------------- the three questions, in words

    private static void verdict(Run control, Run interleaved) {
        System.out.println();
        System.out.println("=================================================================");
        System.out.println("=== VERDICT - control vs interleaved");
        System.out.println("=================================================================");

        var unmatched = interleaved.blocks.stream().filter(m -> !m.matched()).toList();
        System.out.println();
        System.out.println("1. did every block in the interleaved run get its own ok N<its own number>, in order, 1:1?");
        System.out.println(unmatched.isEmpty()
                ? "   YES - " + interleaved.blocks.size() + " block(s) framed, "
                        + interleaved.blocks.size() + " acknowledgement(s), each naming the N it was sent with"
                : "   NO  - " + unmatched.size() + " of " + interleaved.blocks.size()
                        + " block(s) were not answered by their own number: " + unmatched);
        System.out.println("   (each answer was read to completion before the next block went out, so"
                + " \"in order\" is by construction here; and the opening M110 N0 shares N1 with the"
                + " block behind it, which is what GSendWindow.reset puts on the wire)");

        System.out.println();
        System.out.println("2. did the extra M27 cause any Error: or Resend: line, in either run?");
        System.out.printf("   control:     %d Error:, %d Resend:%n",
                control.errors.size(), control.resends.size());
        System.out.printf("   interleaved: %d Error:, %d Resend:%n",
                interleaved.errors.size(), interleaved.resends.size());
        System.out.println(interleaved.errors.isEmpty() && interleaved.resends.isEmpty()
                ? "   NO - the interleaved run produced neither"
                : "   YES - see the lines listed under the run above");

        System.out.println();
        System.out.println("3. are M114 and the trailing M27 behind the inserted block still sent and"
                + " answered normally - is the one extra M27 and its own answer the only difference?");
        var controlLabels = control.blocks.stream().map(Measured::label).toList();
        var withoutInserted = interleaved.blocks.stream()
                .filter(m -> !INSERTED.equals(m.label())).map(Measured::label).toList();
        System.out.println("   control:                " + controlLabels);
        System.out.println("   interleaved:            "
                + interleaved.blocks.stream().map(Measured::label).toList());
        System.out.println("   interleaved less M27:   " + withoutInserted);
        var sameBlocks = controlLabels.equals(withoutInserted);
        var allAnswered = control.blocks.stream().allMatch(Measured::matched)
                && interleaved.blocks.stream().allMatch(Measured::matched);
        System.out.println(sameBlocks && allAnswered
                ? "   YES - the same blocks in the same order, every one answered by its own N; the"
                        + " numbers behind the insertion are one higher, which is the extra block and"
                        + " nothing else"
                : "   NO  - " + (sameBlocks ? "the blocks match but something went unanswered"
                        : "the sequences differ by more than the inserted M27"));
    }

    // ------------------------------------------------------------------------------- plumbing

    private record Named(String label, String payload) {
    }

    /** One block's measurement: the N it was framed with, and the N its {@code ok} named. */
    private record Measured(String label, int number, Integer okNumber, boolean bareOk, int replyLines) {

        boolean matched() {
            return okNumber != null && okNumber == number;
        }

        String okAs() {
            return okNumber != null ? okNumber.toString() : bareOk ? "(bare)" : "(none)";
        }

        @Override
        public String toString() {
            return label + " sent N" + number + ", ok " + okAs();
        }
    }

    /** One run's capture, filled as its blocks go out. */
    private static final class Run {

        private final String title;
        private final List<Measured> blocks = new ArrayList<>();
        private final List<String> errors = new ArrayList<>();
        private final List<String> resends = new ArrayList<>();
        private String firmware = "(no FIRMWARE_NAME: line in this run)";

        private Run(String title) {
            this.title = title;
        }
    }

    /** Writes one line and reads up to and including the {@code ok} that ends the answer. */
    private static List<String> exchange(Socket socket, BufferedReader in, OutputStream out, String wire)
            throws Exception {
        socket.setSoTimeout(8000);
        out.write((wire + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        var lines = new ArrayList<String>();
        try {
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
                var trimmed = line.trim();
                if (trimmed.length() >= 2 && trimmed.regionMatches(true, 0, "ok", 0, 2)) break;
                if (lines.size() > 400) break;
            }
        } catch (SocketTimeoutException quiet) {
            lines.add("!! no ok within 8000 ms");
        }
        return lines;
    }

    /**
     * Everything that arrives unasked within {@code millis} - here, the boot banner. The read timeout
     * is reset to what is left of the window on every pass, or a silent window would cost the 8 s
     * {@link #exchange} set instead of the one asked for here.
     */
    private static List<String> listen(Socket socket, BufferedReader in, int millis) throws Exception {
        var lines = new ArrayList<String>();
        var deadline = System.currentTimeMillis() + millis;
        while (true) {
            var remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            try {
                socket.setSoTimeout((int) remaining);
                String line = in.readLine();
                if (line == null) break;
                lines.add(line);
            } catch (SocketTimeoutException quiet) {
                break;
            }
        }
        return lines;
    }

    /** Prints one line and what this module decodes it to - NONE is a decoder gap worth seeing. */
    private static GRs<?> report(String line) {
        GRs<?> marlin = MarlinRsDecoder.INSTANCE.decode(line);
        GRs<?> base = marlin == null ? BaseRsDecoder.INSTANCE.decode(line) : null;
        var decoded = marlin != null ? marlin : base;
        var who = marlin != null ? "marlin" : base != null ? "base" : "NONE";
        var shown = line.length() > 60 ? line.substring(0, 57) + "..." : line;
        System.out.printf("  << %-60s [%-6s] %s%n", shown, who, decoded == null ? "" : decoded);
        return decoded;
    }

    private static String enc(GRq<?> rq) {
        return GEncoder.INSTANCE.encode(rq.encode());
    }
}
