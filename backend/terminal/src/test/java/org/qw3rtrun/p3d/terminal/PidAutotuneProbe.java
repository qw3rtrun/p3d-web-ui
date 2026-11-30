package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.g.code.core.GEncoder;
import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.marlin.command.SetBedPID;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendPID;
import org.qw3rtrun.p3d.g.marlin.event.BareTemperatureRs;
import org.qw3rtrun.p3d.g.marlin.event.MarlinRsDecoder;
import org.qw3rtrun.p3d.g.protocol.BaseRsDecoder;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.g.protocol.GRs;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Measures what Marlin's PID autotune surface actually answers - {@code M303}, and the
 * {@code M301}/{@code M304}/{@code M500} apply path behind it - so the Calibration tab's autotune
 * can be designed against a capture rather than against marlinfw.org. Issue #178.
 *
 * <p>A hand-run probe and not a test: it heats both heaters, runs several full autotunes, writes the
 * EEPROM once and loads it back, has no assertions, and must never be part of {@code check}.
 * {@link BedLevelingProbe} is the model for the shape; five of its conventions are deliberately
 * <em>inverted</em> here and each inversion is load-bearing, see <i>Five differences</i> below.
 *
 * <p>Usage: {@code PidAutotuneProbe [host] [port]}, defaulting to {@code localhost 8099}.
 *
 * <h2>The questions this exists to answer</h2>
 *
 * <ol>
 *   <li><b>What does the encoder emit for a negative heater index?</b> The bed is {@code E-1} and
 *       the chamber {@code E-2} in Marlin, and {@code PIDAutotune.index} is an {@code Int} with no
 *       sign handling of its own - so step 1 prints the bytes rather than reasoning about them.</li>
 *   <li><b>What does an autotune stream, and in what order relative to its {@code ok}?</b> Real
 *       Marlin writes a {@code bias:}/{@code d:}/{@code min:}/{@code max:} line and a
 *       {@code Kp:}/{@code Ki:}/{@code Kd:} line per cycle, then a completion notice. Whether
 *       progress arrives <em>as it happens</em> or all at once <em>with</em> the {@code ok} decides
 *       whether the tab can show a progress readout at all - which is why every line here carries a
 *       millisecond offset.</li>
 *   <li><b>Does an autotune change the stored constants by itself?</b> {@code M503} before and
 *       after, as the control; Marlin's own completion text says to copy the numbers out by hand.</li>
 *   <li><b>Does {@code E-1} reach the bed, and is the reply shape the hotend's?</b></li>
 *   <li><b>Does the duration scale with the cycle count?</b> C3 against C5 against C10.</li>
 *   <li><b>Is a running autotune interruptible, and is the command queue blocked while it runs?</b>
 *       An {@code M105} and then an {@code M108} are written into a live C10 run, timestamped. This
 *       is the second most important measurement: a tab that offers a Cancel button needs it, and a
 *       tab whose temperature readout freezes for the whole run needs to say so.</li>
 *   <li><b>What do the refusal paths say?</b> A target above any sane maximum, a heater index this
 *       machine does not have, the chamber (explicitly out of the feature's scope - the exact
 *       wording is what gets cited), and a target at or below ambient that heating cannot reach.</li>
 *   <li><b>Does the apply path land?</b> {@code M301}/{@code M304}, read back with {@code M503},
 *       persisted with {@code M500} and then reverted with {@code M501}.</li>
 * </ol>
 *
 * <h2>Five differences from {@link BedLevelingProbe}, each one load-bearing</h2>
 *
 * <ol>
 *   <li><b>Every received line carries the elapsed ms since the command that triggered it was
 *       written</b> - {@code << [ +1234ms]}. A capture without offsets cannot answer question 2,
 *       which is the whole point of the run.</li>
 *   <li><b>Temperature auto-report suppression is a switch, and it is OFF for every {@code M303}
 *       step.</b> {@link BedLevelingProbe#isAutoReport} drops anything decoding to
 *       {@link BareTemperatureRs}, and Marlin's autotune progress includes periodic heater-state
 *       lines of exactly that shape - so that filter would discard the lines being measured.
 *       {@code M155 S0} still goes out first, which stops the <em>timer-driven</em> reports; what
 *       arrives during an autotune is printed whatever it decodes to.</li>
 *   <li><b>No truncation.</b> A {@code bias: … d: … min: … max: …} line is longer than
 *       {@link BedLevelingProbe}'s 72-character cut, and the numbers are the measurement.</li>
 *   <li><b>Read windows sized for minutes, not seconds.</b> Each {@code M303} step gets a
 *       600,000 ms budget and a 30,000 ms per-read socket timeout, and a quiet read does not end the
 *       drain as long as the step has already produced a line - up to
 *       {@link #QUIET_WINDOWS} consecutive quiet windows, so a lull between cycles is not mistaken
 *       for the end. The budget is still the hard bound, so a command nothing answers cannot hang
 *       the run.</li>
 *   <li><b>Step 7 interleaves writing and reading</b> on a reader thread, because the strict
 *       send-then-drain helper owns the reader until an {@code ok} and therefore cannot write
 *       anything mid-run. See {@link #interleaved}.</li>
 * </ol>
 *
 * <h2>What was captured, MarlinSim ({@code Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)},
 * {@code MACHINE_TYPE:MarlinSim}) on {@code localhost:8099}, 2026-11-30</h2>
 *
 * <p><b>Read the scope first. This is a partial capture, and the session did not survive it.</b> The
 * run reached step 7d, where writing {@code M104 S0} into a live autotune left the firmware silent
 * for thirty seconds and then closed the socket; the simulator did not come back, so steps 8, 9 and
 * 10 were never measured and no re-run was possible. The reordering and the {@link #coolTo} wait
 * this class now carries are the answer to that, and <b>both are themselves unexercised</b> - see
 * UNMEASURED.
 *
 * <p><b>The encoded request bytes - question 1 is answered, and the answer is yes:</b>
 *
 * <pre>
 * PIDAutotune(0, 3, 200, null, false)      -&gt; M303 E0 C3 S200
 * PIDAutotune(-1, 3, 60, null, false)      -&gt; M303 E-1 C3 S60
 * PIDAutotune(-2, 3, 50, null, false)      -&gt; M303 E-2 C3 S50
 * SetHotendPID(0, 22.20, 1.08, 114.00)     -&gt; M301 E0 P22.20 I1.08 D114.00
 * SetBedPID(10.00, 0.023, 305.4)           -&gt; M304 P10.00 I0.023 D305.4
 * </pre>
 *
 * <p>A negative index survives {@code GEncoder} intact in both spellings, so no sign handling is
 * owed anywhere above this layer. {@code SetBedPID}'s {@code D305.4} goes out with one decimal -
 * {@code toPlainString()} and not a fixed format.
 *
 * <p><b>An autotune the firmware refused, {@code M303 E0 C3 S200} with the hotend already at
 * 230 C - eight lines in 157 ms:</b>
 *
 * <pre>
 * &gt;&gt; M303 E0 C3 S200
 * &lt;&lt; [    +31ms] //action:notification PID Autotune                 [marlin] ActionRs
 * &lt;&lt; [    +35ms] PID Autotune start                                 [NONE  ]
 * &lt;&lt; [    +36ms] //action:notification Heating...                   [marlin] ActionRs
 * &lt;&lt; [    +39ms]  T:230.00 /0.00 B:75.00 /0.00 &#64;:127 B&#64;:0           [marlin] BareTemperatureRs
 * &lt;&lt; [   +155ms] PID Autotune failed! Temperature too high          [NONE  ]
 * &lt;&lt; [   +156ms] //action:notification Autotune failed! Temperature too high.
 * &lt;&lt; [   +156ms] //action:notification MarlinSim Ready.
 * &lt;&lt; [   +157ms] ok P15 B3                                          [marlin] AdvancedOkRs
 * ** 8 line(s) in 157 ms; ended with an ok: true
 * </pre>
 *
 * <p>Six things the tab depends on, all visible there:
 *
 * <ul>
 *   <li><b>Every autotune line arrives strictly before the {@code ok}</b>, and the {@code ok} is
 *       last. So a progress readout is possible in principle, and the send window gets its credit
 *       only once the autotune is over - which is the fact flow control turns on.</li>
 *   <li><b>{@code PID Autotune start} opens it and nothing decodes that line.</b> Neither
 *       {@code MarlinRsDecoder} nor {@code BaseRsDecoder} claims it, nor
 *       {@code PID Autotune failed! …}. That is the decoder work this probe exists to scope, and it
 *       belongs in {@code :gcode}.</li>
 *   <li><b>Each one is announced twice, once as prose and once as an {@code //action:notification}</b>
 *       that already decodes to {@code ActionRs} and already reaches the browser. A tab could be
 *       built on the notifications alone for the start/fail transitions - but not for the
 *       constants, which only ever appear in undecoded prose.</li>
 *   <li><b>{@code Temperature too high} is a refusal of a <em>current</em> temperature, not of the
 *       requested one.</b> {@code S200} was refused at 230 C and the same {@code S200} ran at
 *       218 C (step 7d below). Marlin's own {@code PID_autotune} tests the target against
 *       {@code maxtemp - HOTEND_OVERSHOOT}; this build does something else, and the boundary sits
 *       between 218 and 230.</li>
 *   <li><b>The heater-state line has a leading space and decodes to
 *       {@link BareTemperatureRs}</b> - {@code  T:230.00 /0.00 B:75.00 /0.00 @:127 B@:0}. It is
 *       written <em>by the autotune</em> and not by {@code M155}, which this probe had switched off
 *       at step 0. Difference 2 above is why it is in the capture at all.</li>
 *   <li><b>The target reads {@code /0.00} throughout.</b> An autotune drives the heater without
 *       setting a target, so a readout that shows "current of target" has nothing to show for the
 *       duration of one.</li>
 * </ul>
 *
 * <p><b>The bed: {@code E-1} reaches the firmware and is refused by name, in 5 ms:</b>
 *
 * <pre>
 * &gt;&gt; M303 E-1 C3 S60
 * &lt;&lt; [     +4ms] PID Autotune failed! Bad heater id                 [NONE  ]
 * &lt;&lt; [     +4ms] ok P15 B3                                          [marlin] AdvancedOkRs
 * </pre>
 *
 * <p>So this build has no bed PID - which {@code M503} says the same way by omission: its dump
 * carries {@code echo:; Hotend PID:} and {@code echo:  M301 P22.20 I1.08 D114.00} and
 * <b>no {@code M304} line at all</b>. {@code Cap:} says nothing about PID either way; the 38-line
 * roster has no entry for it, so the only test of "can this machine autotune its bed" is to ask and
 * read the refusal. <b>{@code PID Autotune failed! Bad heater id} is the wording to cite</b>, and it
 * is the same refusal the chamber would have drawn - which is why step 8c was not needed to make the
 * out-of-scope case.
 *
 * <p><b>Step 2 against step 4 - identical, though as a control it is weak:</b>
 *
 * <pre>
 * before: echo:  M301 P22.20 I1.08 D114.00
 * after:  echo:  M301 P22.20 I1.08 D114.00
 * </pre>
 *
 * <p>The autotune in between was refused, so what this proves is that a <em>failed</em> autotune
 * stores nothing. A completed one is UNMEASURED.
 *
 * <p><b>Interruptibility, question 6 - the one finding worth the whole run. A live autotune does not
 * acknowledge anything.</b> By step 7d the hotend had drifted down to 218 C, so {@code M303 E0 C10
 * S200} ran for real, and this is what it did:
 *
 * <pre>
 * &gt;&gt; M303 E0 C10 S200
 * &lt;&lt; [     +3ms] //action:notification PID Autotune
 * &lt;&lt; [     +4ms] PID Autotune start
 * &lt;&lt; [    +17ms] //action:notification Heating...
 * &lt;&lt; [    +22ms]  T:218.33 /0.00 B:70.00 /0.00 &#64;:127 B&#64;:0
 * &lt;&lt; [  +2329ms]  T:223.75 /0.00 B:69.68 /0.00 &#64;:127 B&#64;:0
 * &gt;&gt; [  +3013ms] M105       (d) is anything answered mid-run?
 * &lt;&lt; [  +4455ms]  T:227.00 /0.00 B:69.48 /0.00 &#64;:0 B&#64;:0
 * &gt;&gt; [  +6019ms] M104 S0    (d) does a zero target abort the run?
 * &lt;&lt; [  +6641ms]  T:227.00 /0.00 B:69.14 /0.00 &#64;:0 B&#64;:0
 * &lt;&lt; [  +8958ms]  T:226.00 /0.00 B:68.97 /0.00 &#64;:0 B&#64;:0
 * &lt;&lt; [ +11261ms]  T:225.00 /0.00 B:68.63 /0.00 &#64;:0 B&#64;:0
 * &lt;&lt; [ +13477ms]  T:224.29 /0.00 B:68.45 /0.00 &#64;:0 B&#64;:0
 * &lt;&lt; [ +15657ms]  T:223.57 /0.00 B:68.23 /0.00 &#64;:0 B&#64;:0
 * ** 11 line(s) in 36124 ms; ended with an ok: false
 * </pre>
 *
 * <p>Four things in that, and three of them are bad news for a Cancel button:
 *
 * <ul>
 *   <li><b>Neither {@code M105} nor {@code M104 S0} was ever acknowledged.</b> Not one {@code ok} in
 *       36 seconds - the line after the {@code M105} is another heater-state report, not an
 *       {@code ok T:…}. The control for that is step 7a, where the same two writes landed on an idle
 *       machine 105 ms after a <em>refused</em> autotune and were answered in 11 ms and 6 ms. So a
 *       running autotune blocks the command queue, and <b>nothing a host sends during one takes
 *       effect or comes back</b>.</li>
 *   <li><b>{@code M104 S0} did not abort it</b> - the heater-state reports carry straight on past it.
 *       Whether {@code M108} aborts one is still unknown: step 7a's autotune was refused in 105 ms,
 *       so the {@code M108} scheduled for +6s never landed inside a live run.</li>
 *   <li><b>The heater PWM drops to {@code @:0} at +4455ms</b>, four seconds in and well before the
 *       {@code M104 S0}, and never comes back. So the run was already not heating.</li>
 *   <li><b>Then the firmware went silent and the session died.</b> No line arrived between
 *       +15657ms and the end of the 36 s window, and the next write - step 8a's
 *       {@code M303 E0 S500} - read end-of-stream. Everything after it reported
 *       {@code SocketException: An established connection was aborted by the software in your host
 *       machine}, the simulator did not come back up, and steps 8-10 are unmeasured. That is what
 *       step 7 being last is for.</li>
 * </ul>
 *
 * <p><b>Duration against cycle count, question 5 - unanswered.</b> C3 took 157 ms and C5 208 ms, but
 * both were the {@code Temperature too high} refusal, so the figures time a refusal and not an
 * autotune. The one real run (C10) had not finished after 36 s.
 *
 * <p><b>The control for an ordinary command's latency</b>, which is what a blocked queue has to be
 * told apart from: {@code M105} answered {@code ok T:230.00 /230.00 B:75.00 /75.00 @:13 B@:0} in
 * 86 ms on connect, and 11 ms mid-session. An autotune answers in neither.
 *
 * <h2>UNMEASURED - and this list is long, because the session died</h2>
 *
 * <ul>
 *   <li><b>A completed autotune. Nothing in this capture contains a constant.</b> No
 *       {@code bias:}/{@code d:}/{@code min:}/{@code max:}, no {@code Ku:}/{@code Tu:}, no
 *       {@code Kp:}/{@code Ki:}/{@code Kd:}, and no completion notice - so whether this build writes
 *       Marlin's {@code PID Autotune finished! Put the last Kp, Ki and Kd constants from above into
 *       Configuration.h} is unknown, and <b>the result lines a decoder would have to read have not
 *       been seen on this wire</b>. Every autotune here was either refused or still running when the
 *       session ended.</li>
 *   <li><b>Steps 8, 9 and 10 entirely</b> - the refusal paths for {@code S500}, {@code E5} and
 *       {@code E0 S20}, the chamber, and the whole {@code M301}/{@code M304}/{@code M500}/{@code M501}
 *       apply path. Every one reported only {@code write failed}.</li>
 *   <li><b>Whether {@code M108} aborts a running autotune</b> - question 6's second half. Marlin's
 *       loop checks {@code wait_for_heatup}, which {@code M108} clears, so it is plausible; it was
 *       not reached, and {@code M104 S0} - which was - did not abort.</li>
 *   <li><b>Why the firmware went silent.</b> A thermal-protection {@code kill()} fits (the heater was
 *       at {@code @:0} with an autotune expecting it to drive), but nothing on the wire says so: it
 *       stopped mid-report with no {@code Error:}, no {@code kill} text and no {@code //action:}.
 *       Whether {@code M104 S0} mid-autotune caused it or merely preceded it is <b>not
 *       established</b>, and it needs a simulator somebody can restart to find out.</li>
 *   <li><b>This class's own reordering and {@link #coolTo}.</b> Both were written because of the run
 *       above and neither has been run: the capture here comes from a version that ran steps in the
 *       briefed order and did not cool. A re-run is the first thing to do with this file.</li>
 *   <li><b>A build with no PID at all</b> ({@code PIDTEMP} off), which answers {@code M303} as an
 *       unknown command - the same capability-absent limitation {@link BedLevelingProbe} records for
 *       its leveling variants.</li>
 * </ul>
 */
public final class PidAutotuneProbe {

    private PidAutotuneProbe() {
    }

    /** How many consecutive quiet read windows a patient drain tolerates once a step has spoken. */
    private static final int QUIET_WINDOWS = 3;

    /** The budget for one {@code M303} step: a real autotune is minutes per cycle. */
    private static final long AUTOTUNE_BUDGET_MS = 600_000;

    /** The per-read socket timeout inside an autotune - long enough for a lull between cycles. */
    private static final int AUTOTUNE_READ_MS = 30_000;

    /** The hotend ceiling {@link #coolTo} waits for before an autotune - see that method for why. */
    private static final int COOL_CEILING_C = 190;

    /** How long {@link #coolTo} will wait; this simulator sheds about 0.3 C per second. */
    private static final long COOL_BUDGET_MS = 150_000;

    /**
     * Off for every {@code M303} step - Marlin's autotune progress includes heater-state lines that
     * decode to {@link BareTemperatureRs}, and those are exactly the lines being measured.
     */
    private static boolean suppressAutoReports = true;

    /** Lines dropped as {@code M155} temperature auto-reports while suppression was on. */
    private static int suppressed;

    /** When the command whose answer is being read was written - the base for every {@code <<} offset. */
    private static long stepStarted = System.nanoTime();

    /** Held so a drain can size its own per-read window rather than inheriting the previous step's. */
    private static Socket socket;

    /**
     * Set when a read returns end-of-stream. Every later step then says so once instead of stacking
     * up {@code SocketException}s, and the run is reported as the partial capture it is. One socket
     * per run is the rule - the simulator reboots when a client disconnects - so there is no
     * reconnecting out of this.
     */
    private static boolean remoteClosed;

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;

        // One connection for the whole run: the simulator reboots when a client disconnects, so a
        // second connection would land mid-boot and measure a half-started machine.
        try (var connection = new Socket(host, port)) {
            socket = connection;
            var in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
            var out = connection.getOutputStream();

            baseline(out, in);
            var encoded = encodedRequests();
            var before = storedPid(out, in, "STEP 2: stored PID BEFORE anything (control)");
            hotendAutotune(out, in, encoded);
            var after = storedPid(out, in, "STEP 4: stored PID AFTER the autotune (the other half)");
            compareStored(before, after);
            bedAutotune(out, in, encoded);
            cycleCount(out, in);
            refusals(out, in, encoded);
            applyPath(out, in, encoded);
            restore(out, in);
            interruptibility(out, in);

            System.out.println();
            System.out.println("total temperature auto-report lines suppressed: " + suppressed);
            if (remoteClosed) {
                System.out.println("!! the far end closed the connection during the run - see the step"
                        + " that reported it first");
            }
        }
    }

    // ----- step 0: baseline and controls -----------------------------------------------------

    private static void baseline(OutputStream out, BufferedReader in) {
        System.out.println("##### STEP 0: baseline and controls #####");
        System.out.println("=== banner, and whatever the previous session left queued ===");
        stepStarted = System.nanoTime();
        drain(in, 6_000, 1_500, 0, 2000, line -> false, true);
        System.out.println("  (" + suppressed + " temperature auto-report lines suppressed so far)");

        send(out, in, "0a. M155 S0 - stop the timer-driven auto-reports", "M155 S0");
        send(out, in, "0b. M115 - firmware and capability roster", "M115");
        var control = timed(out, in, "0c. M105 - the CONTROL for what a normal command's latency looks like",
                "M105", 20_000, 5_000);
        System.out.println("  control reading: " + pick(control, "T:"));
    }

    // ----- step 1: the encoded request bytes -------------------------------------------------

    /**
     * Prints what the generated command classes encode to, which is the only honest answer to
     * "does the encoder emit {@code E-1}" - {@code PIDAutotune.index} is a plain {@code Int} and
     * nothing in the class handles a sign, so the bytes are the evidence.
     */
    private static List<String> encodedRequests() {
        System.out.println();
        System.out.println("##### STEP 1: what the generated command classes encode to #####");

        var hotend = enc(new PIDAutotune(0, 3, new BigDecimal("200"), null, false));
        var bed = enc(new PIDAutotune(-1, 3, new BigDecimal("60"), null, false));
        var chamber = enc(new PIDAutotune(-2, 3, new BigDecimal("50"), null, false));
        var setHotend = enc(new SetHotendPID(0, new BigDecimal("22.20"), new BigDecimal("1.08"),
                new BigDecimal("114.00"), null, null, null));
        var setBed = enc(new SetBedPID(new BigDecimal("10.00"), new BigDecimal("0.023"), new BigDecimal("305.4")));

        System.out.printf("  PIDAutotune(0, 3, 200, null, false)      -> %s%n", hotend);
        System.out.printf("  PIDAutotune(-1, 3, 60, null, false)      -> %s%n", bed);
        System.out.printf("  PIDAutotune(-2, 3, 50, null, false)      -> %s%n", chamber);
        System.out.printf("  SetHotendPID(0, 22.20, 1.08, 114.00)     -> %s%n", setHotend);
        System.out.printf("  SetBedPID(10.00, 0.023, 305.4)           -> %s%n", setBed);
        System.out.println();
        System.out.println("  --- the open question: does a negative index survive the encoder? ---");
        System.out.println("  bed line contains 'E-1':     " + bed.contains("E-1"));
        System.out.println("  chamber line contains 'E-2': " + chamber.contains("E-2"));

        return List.of(hotend, bed, chamber, setHotend, setBed);
    }

    // ----- steps 2 and 4: the stored constants, before and after -----------------------------

    private static List<String> storedPid(OutputStream out, BufferedReader in, String heading) {
        System.out.println();
        System.out.println("##### " + heading + " #####");
        var lines = send(out, in, "M503 - report the live settings", "M503");
        var pid = new ArrayList<String>();
        for (var line : lines) if (line.contains("M301") || line.contains("M304")) pid.add(line);
        System.out.println();
        System.out.println("  --- the M301/M304 lines of this dump ---");
        if (pid.isEmpty()) System.out.println("  (no M301 or M304 line in the dump)");
        for (var line : pid) System.out.println("  " + line);
        return pid;
    }

    private static void compareStored(List<String> before, List<String> after) {
        System.out.println();
        System.out.println("  --- did the autotune change the stored constants by itself? ---");
        for (var i = 0; i < Math.max(before.size(), after.size()); i++) {
            System.out.printf("  before  %s%n", i < before.size() ? before.get(i) : "(absent)");
            System.out.printf("  after   %s%n", i < after.size() ? after.get(i) : "(absent)");
        }
        System.out.println("  identical: " + (before.equals(after)
                ? "YES - an autotune reports constants and stores nothing"
                : "no - the dump changed, so the autotune wrote something"));
    }

    // ----- step 3: the main measurement ------------------------------------------------------

    private static void hotendAutotune(OutputStream out, BufferedReader in, List<String> encoded) {
        System.out.println();
        System.out.println("##### STEP 3: THE MAIN MEASUREMENT - a hotend autotune, timed #####");
        System.out.println("# Auto-report suppression is OFF from here: a heater-state line inside an");
        System.out.println("# autotune decodes to BareTemperatureRs and is exactly what is being measured.");
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        suppressAutoReports = false;
        timed(out, in, "3. " + encoded.get(0) + " - a hotend autotune via PIDAutotune",
                encoded.get(0), AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        suppressAutoReports = true;
    }

    // ----- step 5: the bed -------------------------------------------------------------------

    private static void bedAutotune(OutputStream out, BufferedReader in, List<String> encoded) {
        System.out.println();
        System.out.println("##### STEP 5: a bed autotune - does E-1 reach the bed? #####");
        suppressAutoReports = false;
        timed(out, in, "5. " + encoded.get(1) + " - a bed autotune via PIDAutotune",
                encoded.get(1), AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        suppressAutoReports = true;
    }

    // ----- step 6: does the cycle count move the duration? -----------------------------------

    private static void cycleCount(OutputStream out, BufferedReader in) {
        System.out.println();
        System.out.println("##### STEP 6: does the cycle count change the duration? #####");
        System.out.println("# Compare the ms below against step 3's C3 on the same heater and target.");
        System.out.println("# Both steps are cooled to the same ceiling first, which is what makes the");
        System.out.println("# two durations comparable at all.");
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        suppressAutoReports = false;
        timed(out, in, "6. " + enc(new PIDAutotune(0, 5, new BigDecimal("200"), null, false)) + " - five cycles",
                enc(new PIDAutotune(0, 5, new BigDecimal("200"), null, false)),
                AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        suppressAutoReports = true;
    }

    // ----- step 7: interruptibility ----------------------------------------------------------

    private static void interruptibility(OutputStream out, BufferedReader in) throws Exception {
        System.out.println();
        System.out.println("#########################################################################");
        System.out.println("##### STEP 7: INTERRUPTIBILITY - writing into a live autotune        #####");
        System.out.println("#########################################################################");
        System.out.println("# A long C10 run, then M105 at +3s (is the command queue blocked?) and");
        System.out.println("# M108 at +6s (does clearing wait_for_heatup abort the loop?). Both are");
        System.out.println("# written without waiting for the autotune, so the reader runs on its own");
        System.out.println("# thread and every line below is stamped from the M303 write.");
        System.out.println("#");
        System.out.println("# Run last on purpose - see the note under step 8 for what it cost the first");
        System.out.println("# time it ran in the middle.");

        var wire = enc(new PIDAutotune(0, 10, new BigDecimal("200"), null, false));
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        var first = interleaved(out, in, "7a/7b/7c. " + wire + " interrupted by M105 then M108", wire,
                List.of(new Interjection(3_000, "M105", "(a) is anything answered mid-run?"),
                        new Interjection(6_000, "M108", "(b) does M108 abort the run?")),
                90_000);

        System.out.println();
        System.out.println("  --- 7c. how did the run end? ---");
        System.out.println("  " + first.verdict());

        if (first.endMarkerAt() < 0 && !remoteClosed) {
            System.out.println();
            System.out.println("=== 7c continued: the run had not ended, so wait for it before starting another ===");
            suppressAutoReports = false;
            stepStarted = System.nanoTime();
            drain(in, 300_000, AUTOTUNE_READ_MS, QUIET_WINDOWS, 4000, PidAutotuneProbe::endsAnAnswer, true);
            suppressAutoReports = true;
        }

        System.out.println();
        System.out.println("  --- 7d. again, with M104 S0 as the interruption instead of M108 ---");
        if (first.endedBefore(3_000)) {
            System.out.println("  NOTE: the first run ended at +" + first.endMarkerAt() + "ms, before the");
            System.out.println("  interjection scheduled for +3000ms could be written, so 7b never landed");
            System.out.println("  inside a live autotune and is UNMEASURABLE in this run.");
        }
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        var second = interleaved(out, in, "7d. " + wire + " interrupted by M104 S0", wire,
                List.of(new Interjection(3_000, "M105", "(d) is anything answered mid-run?"),
                        new Interjection(6_000, "M104 S0", "(d) does a zero target abort the run?")),
                90_000);
        System.out.println();
        System.out.println("  --- 7d verdict ---");
        System.out.println("  " + second.verdict());

        System.out.println();
        System.out.println("=== clearing anything the two interleaved runs left in flight ===");
        stepStarted = System.nanoTime();
        drain(in, 20_000, 5_000, 0, 2000, line -> false, true);
        send(out, in, "7e. M105 - is the session still alive after all that?", "M105");
        send(out, in, "7f. M104 S0 - final restore", "M104 S0");
        send(out, in, "7g. M140 S0 - final restore", "M140 S0");
    }

    /** One command written into a live run, and why it is being written. */
    private record Interjection(long afterMs, String wire, String why) {
    }

    /** What an interleaved run produced - enough for a reader to judge it without the raw lines. */
    private record Interleaved(int lines, long elapsedMs, long endMarkerAt, String endMarkerLine,
                               long firstOkAt, int oks, List<String> written) {

        boolean endedBefore(long ms) {
            return endMarkerAt >= 0 && endMarkerAt < ms;
        }

        String verdict() {
            if (endMarkerAt < 0 && firstOkAt < 0) {
                return "no ok and no end marker arrived at all within the window";
            }
            if (endMarkerAt < 0) {
                return "an ok arrived at +" + firstOkAt + "ms but NO 'PID Autotune' completion"
                        + " message ever did; " + oks + " ok line(s) in total";
            }
            return "ended at +" + endMarkerAt + "ms with: " + endMarkerLine.trim()
                    + " (first ok at +" + firstOkAt + "ms, " + oks + " ok line(s) in total,"
                    + " interjections actually written: " + written + ")";
        }
    }

    /**
     * Writes {@code wire}, then writes each {@link Interjection} on a schedule while a reader thread
     * prints every arriving line stamped from the first write.
     *
     * <p>{@link #send} and {@link #timed} cannot do this: they own the reader until an {@code ok},
     * so there is no thread left to write with, and the first {@code ok} they see would end the
     * drain - whereas here an {@code ok} may belong to an interjection rather than to the autotune.
     * A thread per step is fine in a hand-run probe and would not be anywhere else in this module.
     *
     * <p>The reader is bounded three ways: the socket's own 2,000 ms read window, which it simply
     * loops over so a lull is not the end; a stop flag the writer sets; and {@code graceMs} after
     * the last interjection, after which the run is reported however it stands. An interjection
     * whose autotune has already ended is still written, and flagged {@code NOT MID-RUN}: what it
     * answers on an idle machine is the control for what it would have answered on a busy one.
     */
    private static Interleaved interleaved(OutputStream out, BufferedReader in, String label,
                                           String wire, List<Interjection> plan, long graceMs) throws Exception {
        System.out.println();
        System.out.println("=== " + label + " ===");
        if (remoteClosed) {
            System.out.println("  >> " + wire + "   SKIPPED: the far end has closed the connection");
            return new Interleaved(0, 0, -1, "", -1, 0, List.of());
        }
        suppressAutoReports = false;
        socket.setSoTimeout(2_000);

        var lines = Collections.synchronizedList(new ArrayList<String>());
        var state = new long[]{-1, -1, 0};          // endMarkerAt, firstOkAt, oks
        var endMarkerLine = new String[]{""};
        var stop = new boolean[]{false};

        System.out.println("  >> " + wire);
        var t0 = System.nanoTime();
        stepStarted = t0;
        out.write((wire + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();

        var reader = new Thread(() -> {
            while (!stop[0]) {
                try {
                    var line = in.readLine();
                    if (line == null) {
                        remoteClosed = true;
                        System.out.println("  !! the far end closed the connection");
                        return;
                    }
                    lines.add(line);
                    report(line);
                    if (endsAnAnswer(line)) {
                        state[2]++;
                        if (state[1] < 0) state[1] = sinceMs(t0);
                    }
                    if (isEndMarker(line) && state[0] < 0) {
                        state[0] = sinceMs(t0);
                        endMarkerLine[0] = line;
                    }
                } catch (Exception quiet) {
                    // the 2,000 ms read window elapsed; a lull inside an autotune is not the end,
                    // so loop and let the stop flag or the grace period decide
                }
            }
        }, "pid-probe-reader");
        reader.setDaemon(true);
        reader.start();

        long written = 0;
        var actuallyWritten = new ArrayList<String>();
        for (var step : plan) {
            var wait = step.afterMs() - written;
            if (wait > 0) Thread.sleep(wait);
            written = step.afterMs();
            if (state[0] >= 0 || state[1] >= 0) {
                System.out.printf("  -- [%+7dms] NOT MID-RUN: the autotune was already over at +%dms,"
                                + " so what follows measures %s on an idle machine%n",
                        sinceMs(t0), Math.max(state[0], state[1]), step.wire());
            }
            System.out.printf("  >> [%+7dms] %-10s %s%n", sinceMs(t0), step.wire(), step.why());
            try {
                out.write((step.wire() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                actuallyWritten.add(step.wire());
            } catch (Exception failed) {
                System.out.println("  !! write failed: " + failed);
                remoteClosed = true;
                break;
            }
        }

        var deadline = System.nanoTime() + graceMs * 1_000_000L;
        while (System.nanoTime() < deadline && !remoteClosed) Thread.sleep(200);
        stop[0] = true;
        reader.join(5_000);

        var elapsed = sinceMs(t0);
        System.out.printf("  ** %d line(s) in %d ms; ended with an ok: %s%n",
                lines.size(), elapsed, state[1] >= 0);
        suppressAutoReports = true;
        return new Interleaved(lines.size(), elapsed, state[0], endMarkerLine[0], state[1],
                (int) state[2], actuallyWritten);
    }

    /** A line that says an autotune is over, one way or the other - not an {@code ok}, which an interjection also earns. */
    private static boolean isEndMarker(String line) {
        var l = line.toLowerCase();
        return l.contains("pid autotune finished") || l.contains("pid autotune failed")
                || l.contains("autotune aborted") || l.contains("unknown command");
    }

    // ----- step 8: failure and refusal paths -------------------------------------------------

    private static void refusals(OutputStream out, BufferedReader in, List<String> encoded) {
        System.out.println();
        System.out.println("##### STEP 8: failure and refusal paths #####");
        System.out.println("# No M112: it kills the firmware, and the later steps must not be measured");
        System.out.println("# against a killed machine. The real abort path is measured separately.");
        System.out.println("#");
        System.out.println("# ORDER DEVIATION, and the reason for it: steps 8, 9 and 10 run BEFORE step 7.");
        System.out.println("# The first run of this probe wrote M104 S0 into a live autotune at step 7d,");
        System.out.println("# after which the firmware went silent for 30s and then closed the socket, and");
        System.out.println("# every one of steps 8, 9 and 10 reported only 'write failed'. One socket per");
        System.out.println("# run is the rule - the simulator reboots on disconnect - so there is no");
        System.out.println("# recovering from that. Step 7 is therefore last, where losing the session");
        System.out.println("# costs nothing.");
        suppressAutoReports = false;

        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        timed(out, in, "8a. M303 E0 S500 - a target above any sane max: refused, clamped or attempted?",
                "M303 E0 S500", AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        timed(out, in, "8b. M303 E5 C3 S200 - a heater index this machine does not have",
                "M303 E5 C3 S200", AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        timed(out, in, "8c. " + encoded.get(2) + " - the chamber, expected absent on this build"
                        + " (the exact refusal wording is what gets cited)",
                encoded.get(2), AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);

        // A deliberately short budget: a target at ambient cannot be reached by heating, so this is
        // the one step whose interesting outcome is "it never finished".
        var ambient = timed(out, in, "8d. M303 E0 C3 S20 - a target at or below ambient, 60s budget only",
                "M303 E0 C3 S20", 60_000, AUTOTUNE_READ_MS);
        System.out.println("  --- 8d is the one step whose budget is deliberately short: a target at");
        System.out.println("      ambient cannot be reached by heating, so NOT finishing is a result ---");
        System.out.println("  8d finished inside 60s: "
                + (!ambient.isEmpty() && endsAnAnswer(ambient.get(ambient.size() - 1))));

        suppressAutoReports = true;
    }

    // ----- step 9: the apply path ------------------------------------------------------------

    private static void applyPath(OutputStream out, BufferedReader in, List<String> encoded) {
        System.out.println();
        System.out.println("##### STEP 9: the apply path - M301/M304, M500, M501 #####");

        send(out, in, "9a. " + encoded.get(3) + " - set the hotend constants", encoded.get(3));
        send(out, in, "9b. " + encoded.get(4) + " - set the bed constants", encoded.get(4));
        storedPid(out, in, "STEP 9c: stored PID after M301/M304 - did they land?");
        send(out, in, "9d. M500 - persist to EEPROM", "M500");
        send(out, in, "9e. M501 - load the EEPROM back, so a re-run starts from a known place", "M501");
        storedPid(out, in, "STEP 9f: stored PID after M501");
    }

    // ----- step 10: restore ------------------------------------------------------------------

    private static void restore(OutputStream out, BufferedReader in) {
        System.out.println();
        System.out.println("##### STEP 10: restore - both heaters off, so a re-run starts cold #####");
        send(out, in, "10a. M104 S0", "M104 S0");
        send(out, in, "10b. M140 S0", "M140 S0");
    }

    // ----- plumbing --------------------------------------------------------------------------

    /**
     * As {@link #send}, but with its own read window and the elapsed time printed - the point of a
     * timed step is that the wall clock to the {@code ok} is the measurement.
     */
    private static List<String> timed(OutputStream out, BufferedReader in, String label, String wire,
                                      long budgetMs, int readTimeoutMs) {
        System.out.println();
        System.out.println("=== " + label + " ===");
        if (remoteClosed) {
            System.out.println("  >> " + wire + "   SKIPPED: the far end has closed the connection");
            return List.of();
        }
        System.out.println("  >> " + wire);
        var started = System.nanoTime();
        stepStarted = started;
        try {
            out.write((wire + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception failed) {
            System.out.println("  !! write failed: " + failed);
            remoteClosed = true;
            return List.of();
        }
        var replies = drain(in, budgetMs, readTimeoutMs, QUIET_WINDOWS, 4000, PidAutotuneProbe::endsAnAnswer, true);
        var elapsed = (System.nanoTime() - started) / 1_000_000L;
        var acked = !replies.isEmpty() && endsAnAnswer(replies.get(replies.size() - 1));
        System.out.printf("  ** %d line(s) in %d ms; ended with an ok: %s%n", replies.size(), elapsed, acked);
        if (!acked) {
            System.out.println("  !! NO ok inside " + budgetMs + "ms - the send window would still be waiting");
        }
        return replies;
    }

    /**
     * Cools the hotend below {@code maxC} before an autotune, bounded by {@code budgetMs}, printing
     * one compact line per poll rather than a full step block.
     *
     * <p>It exists because of a measured refusal, not out of tidiness: this build answers
     * {@code M303} with {@code PID Autotune failed! Temperature too high} when the hotend is already
     * near the requested target - at 230 C against {@code S200} it refused in 155 ms, and at 218 C
     * against the same {@code S200} it ran for over 36 s. The first run of this probe inherited
     * {@code T:230.00 /230.00} from a previous session and so measured that one refusal five times
     * and nothing else. Cooling to the same ceiling before every autotune is also what makes step
     * 6's duration comparable with step 3's.
     */
    private static void coolTo(OutputStream out, BufferedReader in, int maxC, long budgetMs) {
        if (remoteClosed) return;
        System.out.println();
        System.out.printf("--- cooling below %d C before the next autotune (budget %d ms) ---%n", maxC, budgetMs);
        quietly(out, "M104 S0");
        quietly(out, "M140 S0");
        var deadline = System.nanoTime() + budgetMs * 1_000_000L;
        var started = System.nanoTime();
        while (!remoteClosed && System.nanoTime() < deadline) {
            stepStarted = System.nanoTime();
            quietly(out, "M105");
            var replies = drain(in, 10_000, 5_000, 0, 40, PidAutotuneProbe::endsAnAnswer, false);
            var reading = pick(replies, "T:");
            var current = celsius(reading);
            System.out.printf("  .. [%+7dms] %s%n", sinceMs(started), reading.trim());
            if (current != null && current <= maxC) {
                System.out.printf("  -- below %d C after %d ms%n", maxC, sinceMs(started));
                return;
            }
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        System.out.printf("  !! still above %d C when the %d ms budget ran out - the autotune below"
                + " may be refused as 'Temperature too high'%n", maxC, budgetMs);
    }

    /** The {@code T:} field of a temperature reading, or null if the line has none. */
    private static Double celsius(String reading) {
        var at = reading.indexOf("T:");
        if (at < 0) return null;
        var end = at + 2;
        while (end < reading.length() && (Character.isDigit(reading.charAt(end)) || reading.charAt(end) == '.')) end++;
        try {
            return Double.parseDouble(reading.substring(at + 2, end));
        } catch (RuntimeException unparseable) {
            return null;
        }
    }

    /** Writes a line without a step block of its own - for the housekeeping inside {@link #coolTo}. */
    private static void quietly(OutputStream out, String wire) {
        try {
            out.write((wire + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception failed) {
            System.out.println("  !! write failed: " + failed);
            remoteClosed = true;
        }
    }

    /** Sends one line, prints it, and prints every line that came back with what the module made of it. */
    private static List<String> send(OutputStream out, BufferedReader in, String label, String wire) {
        System.out.println();
        System.out.println("=== " + label + " ===");
        if (remoteClosed) {
            System.out.println("  >> " + wire + "   SKIPPED: the far end has closed the connection");
            return List.of();
        }
        System.out.println("  >> " + wire);
        var started = System.nanoTime();
        stepStarted = started;
        try {
            out.write((wire + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception failed) {
            System.out.println("  !! write failed: " + failed);
            remoteClosed = true;
            return List.of();
        }
        var replies = drain(in, 20_000, 5_000, 0, 1000, PidAutotuneProbe::endsAnAnswer, true);
        if (replies.isEmpty()) System.out.println("  !! no reply within the read window");
        return replies;
    }

    /**
     * Reads until {@code isEnd}, until the far end has gone quiet {@code quietWindows}+1 times,
     * until {@code cap} kept lines, or until {@code budgetMs} of wall clock - whichever comes first.
     * Every kept line is printed as it arrives, with its offset from the write, since in an autotune
     * <em>when</em> a line showed up is the measurement.
     *
     * <p>{@code quietWindows} is what {@link BedLevelingProbe#drain} has no need of: a lull between
     * autotune cycles must not be read as the end of the answer, so a quiet read is tolerated once
     * the step has already produced a line. The wall-clock budget is still the one bound a silent or
     * a flooding far end cannot outrun; see {@link SettingsProbe#drain} and issue #92.
     *
     * <p>{@code print} is off only for {@link #coolTo}'s polling, which prints one compact line of
     * its own per poll instead.
     */
    private static List<String> drain(BufferedReader in, long budgetMs, int readTimeoutMs,
                                      int quietWindows, int cap, Predicate<String> isEnd, boolean print) {
        var lines = new ArrayList<String>();
        var deadline = System.nanoTime() + budgetMs * 1_000_000L;
        var quiet = 0;
        try {
            socket.setSoTimeout(readTimeoutMs);
        } catch (Exception ignored) {
            System.out.println("  !! could not set the read window");
        }
        while (System.nanoTime() < deadline) {
            String line;
            try {
                line = in.readLine();
            } catch (Exception window) {
                if (lines.isEmpty() || quiet++ >= quietWindows) break;
                System.out.printf("  .. [%+7dms] %dms quiet, still waiting (%d/%d windows)%n",
                        sinceMs(stepStarted), readTimeoutMs, quiet, quietWindows);
                continue;
            }
            if (line == null) {
                remoteClosed = true;
                System.out.println("  !! the far end closed the connection");
                break;
            }
            if (suppressAutoReports && isAutoReport(line)) {
                suppressed++;
                continue;
            }
            quiet = 0;
            lines.add(line);
            if (print) report(line);
            if (isEnd.test(line)) break;
            if (lines.size() > cap) break;
        }
        return lines;
    }

    private static boolean endsAnAnswer(String line) {
        var trimmed = line.trim();
        return trimmed.length() >= 2 && trimmed.regionMatches(true, 0, "ok", 0, 2);
    }

    private static boolean isAutoReport(String line) {
        return MarlinRsDecoder.INSTANCE.decode(line) instanceof BareTemperatureRs;
    }

    /**
     * Prints one received line, its offset from the command that triggered it, and what this module
     * decodes it to - {@code NONE} included, which is the point: a reply shape no decoder claims is
     * the work this feature has to scope. Untruncated, because the numbers in a {@code bias:} or a
     * {@code Kp:} line are the measurement.
     */
    private static void report(String line) {
        GRs<?> marlin = MarlinRsDecoder.INSTANCE.decode(line);
        GRs<?> base = marlin == null ? BaseRsDecoder.INSTANCE.decode(line) : null;
        var decoded = marlin != null ? marlin : base;
        var who = marlin != null ? "marlin" : base != null ? "base" : "NONE";
        System.out.printf("  << [%+7dms] %-56s [%-6s] %s%n",
                sinceMs(stepStarted), line, who, decoded == null ? "" : decoded);
    }

    private static long sinceMs(long fromNanos) {
        return (System.nanoTime() - fromNanos) / 1_000_000L;
    }

    private static String enc(GRq<?> rq) {
        return GEncoder.INSTANCE.encode(rq.encode());
    }

    private static String pick(List<String> lines, String needle) {
        for (var line : lines) if (line.contains(needle)) return line;
        return "(no line containing '" + needle + "')";
    }
}
