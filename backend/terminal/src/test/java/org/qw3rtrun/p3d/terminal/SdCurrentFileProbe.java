package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.g.code.core.GEncoder;
import org.qw3rtrun.p3d.g.code.core.block.XorCheckSum;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * What {@code M27 C} answers, and when - the capture issue #201 needs before the Monitor tab can
 * claim to name the file a card is printing. A hand-run probe, not a test: it needs a listener and
 * it writes to the card, so it is never part of {@code check}.
 *
 * <p>{@code SdCurrentFile} was already decodable in {@code :gcode} and {@code ReportSDPrintStatus(c
 * = true)} already encodes the command, but nothing had ever sent one from this repository, so three
 * things the design turns on were unmeasured: whether {@code M27 C} reports the byte position as
 * well as the name (it must not, or the poll could send one block instead of two), which <em>spelling</em>
 * of the name comes back (the matching rule against a stored {@code GcodeFile} depends on it), and
 * what an idle or finished machine answers (whether a lingering name can outlive the print it named).
 *
 * <h2>What it found, against MarlinSim on 2026-12-10</h2>
 *
 * <p>{@code FIRMWARE_NAME:Marlin bugfix-2.1.x MACHINE_TYPE:MarlinSim} on {@code localhost:8099}.
 *
 * <ul>
 *   <li><strong>{@code M27 C} is a different answer, not an extra field.</strong> One line, never a
 *       byte position, so the name and the progress are two blocks:
 *       <pre>
 *       &gt;&gt; N27 M27 C*64   &lt;&lt; Current file: CUR.GCO      &lt;&lt; ok N27 P15 B3
 *       &gt;&gt; N28 M27*44     &lt;&lt; SD printing byte 0/269     &lt;&lt; ok N28 P15 B3
 *       </pre></li>
 *   <li><strong>The name is the card's DOS 8.3 upper-case spelling.</strong> The file was written
 *       {@code M28 cur.gco} and selected {@code M23 cur.gco}, and both of those echo the lower case
 *       back - only this reply upper-cases it. So a host matching the name against its own store has
 *       to try a DOS-8.3 name and not only the long one.</li>
 *   <li><strong>A file merely selected is named too</strong> - {@code M27 C} after an {@code M23}
 *       with no {@code M24} behind it answers the name, which agrees with plain {@code M27} already
 *       answering {@code SD printing byte 0/<size>} there ({@code SdPrintProbe}).</li>
 *   <li><strong>A paused print is still printing and still named</strong>, which is the finding the
 *       Monitor tab's hide-when-idle rule rests on and which corrected both
 *       {@code MockPrinter.sdPaused} and a comment in {@code PrinterMonitor.vue}:
 *       <pre>
 *       &gt;&gt; N30 M25*39     &lt;&lt; //action:notification Print Paused / //action:pause
 *       &gt;&gt; N31 M27*36     &lt;&lt; SD printing byte 164/269
 *       &gt;&gt; N33 M27*38     &lt;&lt; SD printing byte 164/269      (x5 over 7 s, position frozen)
 *       &gt;&gt; N32 M27 C*68   &lt;&lt; Current file: CUR.GCO
 *       &gt;&gt; N41 M24*32     &lt;&lt; //action:resume
 *       &gt;&gt; N42 M27*32     &lt;&lt; SD printing byte 250/269      (moving again)
 *       </pre></li>
 *   <li><strong>{@code (no file)} once nothing is open, and it can lead plain {@code M27} by a round
 *       trip.</strong> At EOF one capture read {@code SD printing byte 250/269} and then
 *       {@code Current file: (no file)} one block later: the card's file handle closes while the last
 *       position reading is still the live one. After {@code M524} the two agree
 *       ({@code Not SD printing} / {@code (no file)}), and a refused select
 *       ({@code M23 nosuch.gco} -&gt; {@code open failed}) leaves {@code (no file)}.</li>
 *   <li><strong>A long name cannot be written to this card at all</strong>, so the "long name or 8.3"
 *       question has only one answer here: {@code M28 currentfile.gcode} answers
 *       {@code echo:Now fresh file: currentfile.gcode} and then {@code open failed, File:
 *       currentfile.gcode.} - the echo arrives before the refusal, which is worth knowing for anything
 *       that reads the first line as success. {@code Cap:LFN_WRITE:0}, {@code Cap:LONG_FILENAME:0}.</li>
 * </ul>
 *
 * <p><strong>The methodological point, since the first run got it wrong.</strong> The {@code sweep}
 * mode asked {@code M27 C} once mid-print, got {@code (no file)}, and the tidy conclusion was that
 * this firmware does not name a running print - which would have killed the feature. It was an
 * artefact of the file: 67 bytes, five lines, and the queued {@code M27 C} did not execute until
 * after EOF. The {@code midprint} mode exists to put a plain {@code M27} either side of each
 * {@code M27 C} on a file long enough to hold a dozen round trips, and it is the run that matters;
 * {@code pause} exists because {@code midprint}'s own {@code M25} landed on a print that had already
 * finished and therefore proved nothing. One sample of a reply is not a measurement of when it is
 * given.
 *
 * <p>Usage: {@code SdCurrentFileProbe [host] [port] [sweep|midprint|pause]}, defaulting to
 * {@code localhost 8099 sweep}; or {@code ./gradlew :backend:terminal:probeSdCurrentFile
 * -PprobeMode=midprint}. Read {@code midprint} and {@code pause} first.
 */
public final class SdCurrentFileProbe {

    private SdCurrentFileProbe() {
    }

    /** Lower case and 8.3, so what comes back says whether the firmware normalises the case. */
    private static final String SHORT = "cur.gco";

    /**
     * Longer than 8.3 and written anyway, to ask which spelling {@code M27 C} would then report.
     *
     * <p><strong>The question turned out not to arise on this build: the write is refused.</strong>
     * {@code M28 currentfile.gcode} answers {@code echo:Now fresh file: currentfile.gcode} and then
     * {@code open failed, File: currentfile.gcode.} - the optimistic echo first and the refusal
     * behind it. So nothing with a long name ever reaches this card, and the only spelling the reply
     * can carry is the DOS one. Kept in the run as the control that says so, since
     * {@code Cap:LFN_WRITE:0} alone ({@code LongFileNameProbe}, 2026-11-21) says a long name cannot
     * be <em>written</em> and not that it cannot be <em>created</em>.
     */
    private static final String LONG = "currentfile.gcode";

    /** Long enough to be caught mid-print; the markers say the lines really executed. */
    private static final List<String> CONTENT = List.of(
            "M118 P0 CUR-START",
            "G4 S2",
            "M118 P0 CUR-MID",
            "G4 S2",
            "M118 P0 CUR-END");

    private static int next = 1;

    private static final List<String> transcript = new ArrayList<>();

    private static final List<String> onCard = new ArrayList<>();

    /** A print long enough that a dozen round trips fit inside it - see {@link #midPrint}. */
    private static final List<String> LONG_CONTENT = new ArrayList<>();

    static {
        LONG_CONTENT.add("M118 P0 LONG-START");
        for (int i = 1; i <= 10; i++) {
            LONG_CONTENT.add("G4 S2");
            LONG_CONTENT.add("M118 P0 LONG-" + i);
        }
        LONG_CONTENT.add("M118 P0 LONG-END");
    }

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;
        var mode = args.length > 2 ? args[2] : "sweep";
        System.out.println("  mode: " + mode);

        if (mode.equalsIgnoreCase("midprint")) {
            midPrintRun(host, port);
            return;
        }
        if (mode.equalsIgnoreCase("pause")) {
            pauseRun(host, port);
            return;
        }

        try (var socket = connect(host, port)) {
            var in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            var out = socket.getOutputStream();

            for (var leftover : listen(in, socket, 1500)) {
                System.out.println("  (settling) << " + leftover);
            }
            socket.setSoTimeout(12000);

            try {
                step(out, in, "=== reset the counter ===", framed("M110 N0"));
                next = 1;
                step(out, in, "=== mount the card ===", framed("M21"));

                // A1/A2: the idle machine, both forms, nothing selected. The (no file) half of
                // SdCurrentFile's own doc was captured on an EMPTY card; this is a card with files
                // on it and nothing selected, which is the state the farm actually polls in.
                step(out, in, "=== A1: M27 C with nothing selected ===", framed("M27 C"));
                step(out, in, "=== A2: plain M27, same moment (control) ===", framed("M27"));

                write(out, in, SHORT, CONTENT);
                write(out, in, LONG, CONTENT);
                step(out, in, "=== what the card calls them (M20) ===", framed("M20"));

                // B: selected but not started. M27 already answers `SD printing byte 0/<size>` here
                // (SdPrintProbe), so this says whether M27 C agrees that something is current.
                step(out, in, "=== B1: M23 " + SHORT + " ===", framed("M23 " + SHORT));
                step(out, in, "=== B2: M27 C after the select, before the start ===", framed("M27 C"));
                step(out, in, "=== B3: plain M27, same moment (control) ===", framed("M27"));

                // C: mid-print. The pair in both orders, so neither answer can be an artefact of
                // the other having just run.
                step(out, in, "=== C1: M24 starts it ===", framed("M24"));
                step(out, in, "=== C2: M27 C mid-print ===", framed("M27 C"));
                step(out, in, "=== C3: plain M27 mid-print (control) ===", framed("M27"));
                step(out, in, "=== C4: M27 C again, after the plain one ===", framed("M27 C"));
                quiet(in, socket, "while " + SHORT + " finishes");
                step(out, in, "=== C5: M27 C after it finished ===", framed("M27 C"));
                step(out, in, "=== C6: plain M27 after it finished (control) ===", framed("M27"));

                // D: the long name, shortened on the card by a firmware with no LFN_WRITE. Which
                // spelling M27 C reports is the whole of the matching rule.
                step(out, in, "=== D1: M23 " + LONG + " ===", framed("M23 " + LONG));
                step(out, in, "=== D2: M27 C on the long-named file ===", framed("M27 C"));
                step(out, in, "=== D3: M24 starts it ===", framed("M24"));
                step(out, in, "=== D4: M27 C mid-print ===", framed("M27 C"));
                step(out, in, "=== D5: plain M27 mid-print (control) ===", framed("M27"));

                // E: an abort, which is the one transition that could leave a stale name behind.
                step(out, in, "=== E1: M524 aborts it ===", framed("M524"));
                quiet(in, socket, "after the abort");
                step(out, in, "=== E2: M27 C after the abort ===", framed("M27 C"));
                step(out, in, "=== E3: plain M27 after the abort (control) ===", framed("M27"));

                // F: a name that is not on the card at all, so a refused select cannot be mistaken
                // for a select that worked.
                step(out, in, "=== F1: M23 nosuch.gco ===", framed("M23 nosuch.gco"));
                step(out, in, "=== F2: M27 C after the refusal ===", framed("M27 C"));
            } finally {
                tidyUp(out, in);
            }
        }

        report();
    }

    /**
     * The control run the first sweep needed and did not have: one long print, and the two forms of
     * {@code M27} asked alternately inside it, so a {@code Current file: (no file)} can be set
     * against a {@code SD printing byte <at>/<of>} measured seconds either side of it. One sample of
     * each, taken once, cannot tell "this firmware does not name a running print" from "the print
     * had already ended".
     */
    private static void midPrintRun(String host, int port) throws Exception {
        try (var socket = connect(host, port)) {
            var in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            var out = socket.getOutputStream();
            for (var leftover : listen(in, socket, 1500)) {
                System.out.println("  (settling) << " + leftover);
            }
            socket.setSoTimeout(12000);

            try {
                step(out, in, "=== reset the counter ===", framed("M110 N0"));
                next = 1;
                step(out, in, "=== mount the card ===", framed("M21"));
                write(out, in, SHORT, LONG_CONTENT);

                step(out, in, "=== select ===", framed("M23 " + SHORT));
                step(out, in, "=== M27 C while selected, before M24 ===", framed("M27 C"));
                step(out, in, "=== M27  while selected, before M24 ===", framed("M27"));
                step(out, in, "=== start ===", framed("M24"));

                // Alternated, and each pair is one round trip apart on loopback, so the two answers
                // describe the same moment of the same print to within a few milliseconds.
                for (int i = 1; i <= 8; i++) {
                    step(out, in, "=== mid-print pass " + i + ": plain M27 ===", framed("M27"));
                    step(out, in, "=== mid-print pass " + i + ": M27 C ===", framed("M27 C"));
                    Thread.sleep(1200);
                }

                step(out, in, "=== pause (M25) ===", framed("M25"));
                step(out, in, "=== M27 C while paused ===", framed("M27 C"));
                step(out, in, "=== M27  while paused ===", framed("M27"));
                step(out, in, "=== resume (M24) ===", framed("M24"));
                step(out, in, "=== M27 C after the resume ===", framed("M27 C"));
                step(out, in, "=== abort (M524) ===", framed("M524"));
                quiet(in, socket, "after the abort");
                step(out, in, "=== M27 C after the abort ===", framed("M27 C"));
                step(out, in, "=== M27  after the abort ===", framed("M27"));
            } finally {
                tidyUp(out, in);
            }
        }
        report();
    }

    /**
     * What a <em>genuinely running</em> print answers once {@code M25} has paused it.
     *
     * <p>This is the measurement the Monitor tab's hide-when-idle rule turns on (#201). The
     * {@code midprint} run paused a print that had already finished, which proves nothing; if a
     * paused print answers {@code Not SD printing}, then a page that hides itself on the absence of
     * {@code SdPrinting} hides the Resume button in the one state it exists for.
     */
    private static void pauseRun(String host, int port) throws Exception {
        try (var socket = connect(host, port)) {
            var in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            var out = socket.getOutputStream();
            for (var leftover : listen(in, socket, 1500)) {
                System.out.println("  (settling) << " + leftover);
            }
            socket.setSoTimeout(12000);

            try {
                step(out, in, "=== reset the counter ===", framed("M110 N0"));
                next = 1;
                step(out, in, "=== mount the card ===", framed("M21"));
                write(out, in, SHORT, LONG_CONTENT);

                step(out, in, "=== select ===", framed("M23 " + SHORT));
                step(out, in, "=== start ===", framed("M24"));
                // Proof the print is running before it is paused - the whole point.
                step(out, in, "=== running? plain M27 ===", framed("M27"));
                step(out, in, "=== running? M27 C ===", framed("M27 C"));

                step(out, in, "=== PAUSE: M25 ===", framed("M25"));
                for (int i = 1; i <= 5; i++) {
                    step(out, in, "=== paused pass " + i + ": plain M27 ===", framed("M27"));
                    step(out, in, "=== paused pass " + i + ": M27 C ===", framed("M27 C"));
                    Thread.sleep(1500);
                }
                // If the position has not moved across five passes the print really is held, which
                // is the other half of the claim: "Not SD printing" would be a lie about a held file.
                step(out, in, "=== RESUME: M24 ===", framed("M24"));
                step(out, in, "=== resumed? plain M27 ===", framed("M27"));
                step(out, in, "=== resumed? M27 C ===", framed("M27 C"));
                step(out, in, "=== abort (M524) ===", framed("M524"));
                quiet(in, socket, "after the abort");
                step(out, in, "=== after the abort: plain M27 ===", framed("M27"));
                step(out, in, "=== after the abort: M27 C ===", framed("M27 C"));
            } finally {
                tidyUp(out, in);
            }
        }
        report();
    }

    private static void write(OutputStream out, BufferedReader in, String file, List<String> content)
            throws Exception {
        onCard.add(file);
        step(out, in, "=== open " + file + " for write ===", framed("M28 " + file));
        for (var line : content) {
            step(out, in, "=== content: " + line + " ===", framed(line));
        }
        step(out, in, "=== close " + file + " ===", framed("M29"));
    }

    /** Never throws: it runs from a {@code finally} and may not mask what sent it there. */
    private static void tidyUp(OutputStream out, BufferedReader in) {
        for (var file : List.copyOf(onCard)) {
            try {
                step(out, in, "=== tidy up: delete " + file + " ===", framed("M30 " + file));
                onCard.remove(file);
            } catch (Exception failed) {
                System.out.println("  !! " + file + " may still be on the card: " + failed);
            }
        }
    }

    private static void quiet(BufferedReader in, Socket socket, String what) throws Exception {
        System.out.println("  (listening " + what + ")");
        for (var line : listen(in, socket, 6000)) {
            record("<< " + line);
            System.out.println("  << " + line);
        }
        socket.setSoTimeout(12000);
    }

    private static List<String> step(OutputStream out, BufferedReader in, String title, String line)
            throws Exception {
        System.out.println();
        System.out.println(title);
        System.out.println("  >> " + line);
        record(">> " + line);

        send(out, line);
        List<String> replies = drain(in, 20000);
        if (replies.isEmpty()) {
            System.out.println("  !! nothing came back inside the window");
        }
        for (var reply : replies) {
            System.out.println("  << " + reply);
            record("<< " + reply);
        }
        return replies;
    }

    private static String framed(String payload) {
        return GEncoder.INSTANCE.frame(next++, payload, new XorCheckSum());
    }

    private static void record(String line) {
        transcript.add(line);
    }

    private static void report() {
        System.out.println();
        System.out.println("=== transcript ===");
        for (var line : transcript) {
            System.out.println("  " + line);
        }
        System.out.println();
        System.out.println("=== what to read out of it ===");
        System.out.println("  * does M27 C print a byte position too -> if not, the name needs its own block");
        System.out.println("  * A1 vs C2                             -> whether an idle machine names a file");
        System.out.println("  * C5/E2 vs C6/E3                       -> whether a name outlives its print");
        System.out.println("  * D2/D4 against the M20 listing        -> long name or 8.3, the matching rule");
        System.out.println("  * F2                                   -> what a refused select leaves current");
    }

    private static void send(OutputStream out, String line) throws Exception {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static List<String> drain(BufferedReader in, long budget) {
        var lines = new ArrayList<String>();
        var deadline = System.currentTimeMillis() + budget;
        try {
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
                var trimmed = line.trim();
                if (trimmed.length() >= 2 && trimmed.regionMatches(true, 0, "ok", 0, 2)) break;
                if (lines.size() > 600) break;
                if (System.currentTimeMillis() > deadline) break;
            }
        } catch (Exception quiet) {
            // a read timeout: either there is no answer, or it is slower than the window
        }
        return lines;
    }

    private static List<String> listen(BufferedReader in, Socket socket, long millis) throws Exception {
        var lines = new ArrayList<String>();
        var deadline = System.currentTimeMillis() + millis;
        socket.setSoTimeout(500);
        while (System.currentTimeMillis() < deadline) {
            try {
                var line = in.readLine();
                if (line == null) break;
                lines.add(line);
            } catch (Exception quiet) {
                // nothing in this slice of the window; keep waiting
            }
        }
        return lines;
    }

    /**
     * A socket with a printer on the other end that is ready to answer. The simulator reboots when a
     * client disconnects, so a connection right after a previous probe lands on a machine that is
     * still starting and drops the first write.
     */
    private static Socket connect(String host, int port) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            Socket socket = null;
            try {
                socket = new Socket(host, port);
                socket.setSoTimeout(2500);
                var in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                drain(in, 2500);
                send(socket.getOutputStream(), "M115");
                if (!drain(in, 2500).isEmpty()) return socket;
                throw new IllegalStateException("no answer to M115");
            } catch (Exception notReady) {
                last = notReady;
                if (socket != null) socket.close();
                System.out.printf("  attempt %d: %s, retrying%n", attempt, notReady.getMessage());
                Thread.sleep(1500);
            }
        }
        throw new IllegalStateException("no printer answering on " + host + ":" + port, last);
    }
}
