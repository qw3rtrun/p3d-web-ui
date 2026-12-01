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
 * {@link BedLevelingProbe} is the model for the shape; six of its conventions are deliberately
 * <em>inverted</em> here and each inversion is load-bearing, see <i>Six differences</i> below.
 *
 * <p>Usage: {@code PidAutotuneProbe [host] [port]}, defaulting to {@code localhost 8099}.
 *
 * <h2>The questions this exists to answer</h2>
 *
 * <p>All eight are answered by the three captures below, except question 5's C5 leg and everything
 * about a bed or chamber heater this build does not have - see UNMEASURED. Question 3's {@code U1}
 * variant was the previous capture's top open item and run C answered it: <b>{@code U1} stores</b>.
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
 *   <li><b>Does an autotune change the stored constants by itself, and does {@code U1} make it?</b>
 *       {@code M503} before and after, as the control; Marlin's own completion text says to copy the
 *       numbers out by hand, and its {@code U} flag says otherwise. Step 4b sends the two forms of
 *       the same command and diffs the one dump line that could move.</li>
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
 *       persisted with {@code M500} and reloaded with {@code M501} - which is <em>not</em> a revert
 *       once {@code M500} has run, as the capture shows.</li>
 * </ol>
 *
 * <p><b>Step order is a measurement decision, not housekeeping.</b> The steps run 0, 1, 2, 3, 4, 4b,
 * 9, 8, 5, 6, 10, 7 - a completed autotune first, then the {@code U1} question, then the quick apply
 * path, then the refusals, and the one that writes into a live run <em>last</em>, where losing the
 * session costs nothing. Run A was run in the briefed order and lost steps 8, 9 and 10 to the
 * firmware going silent at step 7. <b>The ordering has now paid for itself twice:</b> run C's session
 * died at step 6 and lost only step 7, which run B had already measured in full.
 *
 * <h2>Six differences from {@link BedLevelingProbe}, each one load-bearing</h2>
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
 *   <li><b>Every step counts replies, so the stream is kept at a known point.</b> Each write's
 *       acknowledgement is read before the next write ({@link #acked}), and anything left unread is
 *       swallowed by {@link #resync} rather than being attributed to the following step. A
 *       {@code BedLevelingProbe}-style "write and look at what arrives" is wrong here because the
 *       answers that matter take a minute to arrive and a stale {@code ok} ends a drain instantly -
 *       measured, see {@link #acked}.</li>
 * </ol>
 *
 * <h2>What was captured, MarlinSim ({@code Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)},
 * {@code MACHINE_TYPE:MarlinSim}) on {@code localhost:8099}, 2026-11-30 - three runs</h2>
 *
 * <p><b>Read the scope first.</b> There are three captures below and they are kept together because
 * none supersedes the others.
 *
 * <ul>
 *   <li><b>Run A</b>, the first, is partial: it reached step 7d, where writing {@code M104 S0} into a
 *       live autotune left the firmware silent for thirty seconds and then closed the socket, and
 *       steps 8, 9 and 10 reported only {@code write failed}. Everything it did measure is still
 *       measured and is marked <i>(A)</i>.</li>
 *   <li><b>Run B</b>, after the operator restarted the simulator, reached <b>every</b> step - a
 *       completed autotune included - and <b>the session survived it</b>: the closing {@code M105}
 *       answered in 6 ms. Marked <i>(B)</i>. Run B started with the hotend at 175.56 C and the bed at
 *       25 C, left hot by run A's last autotune.</li>
 *   <li><b>Run C</b>, after a second restart, started genuinely <b>cold</b> - {@code T:25.00 /0.00
 *       B:25.00 /0.00 @:0 B@:0} - and added step 4b, the {@code U1} question. It reached steps 0-4b,
 *       9, 8 and 5, then <b>the session died inside step 6's {@code M303 E0 C5 S200} at +7,103 ms
 *       with no interjection written at all</b>, losing steps 6, 10 and 7. Marked <i>(C)</i>. That
 *       death is the single most useful thing it contributed after the {@code U1} answer - see
 *       UNMEASURED.</li>
 * </ul>
 *
 * <p><b>The encoded request bytes - question 1 is answered, and the answer is yes:</b>
 *
 * <pre>
 * PIDAutotune(0, 3, 200, null, false)      -&gt; M303 E0 C3 S200
 * PIDAutotune(-1, 3, 60, null, false)      -&gt; M303 E-1 C3 S60
 * PIDAutotune(-2, 3, 50, null, false)      -&gt; M303 E-2 C3 S50
 * SetHotendPID(0, 22.20, 1.08, 114.00)     -&gt; M301 E0 P22.20 I1.08 D114.00
 * SetBedPID(10.00, 0.023, 305.4)           -&gt; M304 P10.00 I0.023 D305.4
 * PIDAutotune(0, 3, 200, true, false)      -&gt; M303 E0 C3 S200 U1          (C)
 * </pre>
 *
 * <p>A negative index survives {@code GEncoder} intact in both spellings, so no sign handling is
 * owed anywhere above this layer. {@code SetBedPID}'s {@code D305.4} goes out with one decimal -
 * {@code toPlainString()} and not a fixed format, and {@code u = true} renders as the word
 * {@code U1} rather than a bare {@code U}.
 *
 * <h3>(B) A COMPLETED hotend autotune - {@code M303 E0 C3 S200} from 175.56 C, 47 lines in
 * 58,839 ms</h3>
 *
 * <p>These are the bytes no previous run had ever seen. Printed exactly as they arrived; the 20
 * intermediate {@code T:} heater-state reports between the start and cycle 1 are elided at
 * {@code (...)} and nothing else is.
 *
 * <pre>
 * &gt;&gt; M303 E0 C3 S200
 * &lt;&lt; [     +2ms] //action:notification PID Autotune                 [marlin] ActionRs
 * &lt;&lt; [     +2ms] PID Autotune start                                 [NONE  ]
 * &lt;&lt; [     +3ms] //action:notification Heating...                   [marlin] ActionRs
 * &lt;&lt; [     +4ms]  T:175.56 /0.00 B:25.00 /0.00 &#64;:127 B&#64;:0           [marlin] BareTemperatureRs
 * &lt;&lt; [  +8006ms]  T:199.94 /0.00 B:25.00 /0.00 &#64;:127 B&#64;:0           [marlin] BareTemperatureRs
 * &lt;&lt; [ +12438ms] //action:notification PID Cycles 0/3               [marlin] ActionRs
 * &lt;&lt; [ +16005ms]  T:209.37 /0.00 B:25.00 /0.00 &#64;:0 B&#64;:0             [marlin] BareTemperatureRs
 *                 (... 2s heater-state reports, 209.37 decaying to 200.00 ...)
 * &lt;&lt; [ +46358ms]  bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3   [NONE]
 * &lt;&lt; [ +52760ms]  bias: 22 d: 22 min: 199.63 max: 200.56//action:notification PID Cycles 2/3   [NONE]
 * &lt;&lt; [ +58838ms]  bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08   [NONE]
 * &lt;&lt; [ +58838ms]  Classic PID                                       [NONE  ]
 * &lt;&lt; [ +58838ms]  Kp: 33.28 Ki: 10.95 Kd: 25.29                      [NONE  ]
 * &lt;&lt; [ +58838ms] //action:notification PID Cycles 3/3               [marlin] ActionRs
 * &lt;&lt; [ +58839ms] PID Autotune finished! Put the last Kp, Ki and Kd constants from below into Configuration.h   [NONE]
 * &lt;&lt; [ +58839ms] //action:notification PID tuning done              [marlin] ActionRs
 * &lt;&lt; [ +58839ms] #define DEFAULT_KP 33.28                           [NONE  ]
 * &lt;&lt; [ +58839ms] #define DEFAULT_KI 10.95                           [NONE  ]
 * &lt;&lt; [ +58839ms] #define DEFAULT_KD 25.29                           [NONE  ]
 * &lt;&lt; [ +58839ms] //action:notification MarlinSim Ready.             [marlin] ActionRs
 * &lt;&lt; [ +58839ms] ok P15 B3                                          [marlin] AdvancedOkRs
 * ** 47 line(s) in 58839 ms; ended with an ok: true
 * </pre>
 *
 * <p>Seven things in that, and two of them are not what Marlin's source would have predicted:
 *
 * <ul>
 *   <li><b>A per-cycle line and its {@code //action:} notice arrive glued together with no newline
 *       between them</b> - {@code  bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID
 *       Cycles 1/3} is <em>one</em> framed line. So for cycles 1 and 2 there is no standalone
 *       {@code ActionRs} at all, and a decoder for the {@code bias:} shape has to tolerate a glued
 *       {@code //action:} tail rather than assuming the line ends after {@code max:}. The last cycle
 *       is <em>not</em> glued: it carries {@code Ku:}/{@code Tu:} instead and its {@code PID Cycles
 *       3/3} notice is its own line.</li>
 *   <li><b>{@code Ku:} and {@code Tu:} appear on the last cycle's {@code bias:} line</b>, not on a
 *       line of their own - {@code  bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08}.</li>
 *   <li><b>The completion notice says "from <em>below</em>"</b>, not Marlin's "from above":
 *       {@code PID Autotune finished! Put the last Kp, Ki and Kd constants from below into
 *       Configuration.h} - and it is literally below, because the three {@code #define} lines follow
 *       it. A decoder matching Marlin's source text would not match this build.</li>
 *   <li><b>{@code say_default_()}'s three lines are exactly {@code #define DEFAULT_KP 33.28}</b>,
 *       {@code #define DEFAULT_KI 10.95}, {@code #define DEFAULT_KD 25.29}, one per line, in that
 *       order, after the completion notice, and they repeat the {@code Kp:}/{@code Ki:}/{@code Kd:}
 *       numbers verbatim.</li>
 *   <li><b>Not one result line decodes.</b> {@code bias:}, {@code Classic PID}, {@code Kp:},
 *       the completion notice and all three {@code #define}s are {@code NONE} under both
 *       {@code MarlinRsDecoder} and {@code BaseRsDecoder}. Only the notifications
 *       ({@code PID Autotune}, {@code Heating...}, {@code PID Cycles n/N}, {@code PID tuning done})
 *       already arrive as {@code ActionRs}, and {@code PID Cycles 1/3} and {@code 2/3} do not even do
 *       that because of the gluing above.</li>
 *   <li><b>Progress is live, and the {@code ok} is last.</b> Cycle notices at +12,438 ms, +46,358 ms,
 *       +52,760 ms and +58,838 ms, heater-state reports every 2 s throughout, and the single
 *       {@code ok P15 B3} at +58,839 ms. A progress readout is therefore possible from the wire
 *       alone, and the send window gets its credit once, at the end.</li>
 *   <li><b>The target reads {@code /0.00} for the whole run</b> and the PWM swings between
 *       {@code &#64;:127} and {@code &#64;:0} - confirmed over a completed run, not just a refused one.</li>
 * </ul>
 *
 * <h3>(B) A completed autotune stores nothing by itself - the control that was missing</h3>
 *
 * <pre>
 * before the autotune: echo:  M301 P22.20 I1.08 D114.00
 * after  the autotune: echo:  M301 P22.20 I1.08 D114.00     identical
 * </pre>
 *
 * <p>So the completion notice means what it says for the default form: the numbers are reported and
 * the host must apply them.
 *
 * <h3>(C) But {@code U1} DOES store it - and that deletes a step from the tab</h3>
 *
 * <p>Step 4b sends the same command as step 3 with one word added, and diffs the one {@code M503}
 * line that could move. Nothing else was sent in between.
 *
 * <pre>
 * &gt;&gt; M303 E0 C3 S200        &lt;&lt; … Kp: 46.30 Ki: 15.23 Kd: 35.19 …
 * &gt;&gt; M503                   &lt;&lt; echo:  M301 P33.28 I10.95 D25.29      unchanged - no store
 *
 * &gt;&gt; M303 E0 C3 S200 U1     &lt;&lt; … Kp: 46.30 Ki: 15.23 Kd: 35.19 …
 * &gt;&gt; M503                   &lt;&lt; echo:  M301 P46.30 I15.23 D35.19      STORED, by itself
 * </pre>
 *
 * <p>Four things follow, and the first is a feature decision rather than a protocol detail:
 *
 * <ul>
 *   <li><b>With {@code U1} the tab needs no {@code M301} step at all</b> - the firmware applies its
 *       own result to the live settings. The {@code M301} round trip measured above is then only
 *       needed for a host that wants to <em>edit</em> the numbers, and {@code M500} is still needed
 *       to make either survive a power cycle.</li>
 *   <li><b>The stored numbers are exactly the reported ones</b>, to the digit: {@code Kp: 46.30 Ki:
 *       15.23 Kd: 35.19} on the wire and {@code M301 P46.30 I15.23 D35.19} in the dump. So a host
 *       that reads the prose and a host that sends {@code U1} end up in the same state.</li>
 *   <li><b>{@code U1} changes nothing else about the answer.</b> The 44-line reply is the same shape
 *       line for line as the default form's - same {@code PID Autotune start}, same glued
 *       {@code bias:…//action:} lines, same {@code #define} trio, same single trailing {@code ok}.
 *       Nothing in the output says the result was kept; only {@code M503} reveals it.</li>
 *   <li><b>It does not write the EEPROM.</b> Only the live settings moved - run C's own
 *       {@code M500} at step 9c is what persisted them, and the proof that {@code M500} persists
 *       across a simulator restart is run C's <em>opening</em> {@code M503}: it read
 *       {@code M301 P33.28 I10.95 D25.29}, which is run B's autotuned result, written by run B's
 *       {@code M500} and survived through a restart.</li>
 * </ul>
 *
 * <h3>(C) A cold-start C3 - 69 lines in 103,717 ms, and heat-up is most of it</h3>
 *
 * <p>Run C is the only capture that starts at ambient, so it is the only one that shows what the
 * duration is actually made of. Elided at {@code (...)} are 24 two-second heater-state reports
 * climbing 25.00 to 195.54; nothing else is.
 *
 * <pre>
 * &gt;&gt; M303 E0 C3 S200                     (from T:25.00, a freshly booted machine)
 * &lt;&lt; [     +7ms] PID Autotune start
 * &lt;&lt; [    +10ms]  T:25.00 /0.00 B:25.00 /0.00 &#64;:127 B&#64;:0
 *                (... 24 reports, 2s apart, 25.00 -&gt; 195.54, &#64;:127 throughout ...)
 * &lt;&lt; [ +54056ms]  T:200.56 /0.00 B:25.00 /0.00 &#64;:0 B&#64;:0        target reached, heater off
 * &lt;&lt; [ +57067ms] //action:notification PID Cycles 0/3
 * &lt;&lt; [ +91221ms]  bias: 23 d: 23 min: 199.55 max: 209.37//action:notification PID Cycles 1/3
 * &lt;&lt; [ +97631ms]  bias: 22 d: 22 min: 199.57 max: 200.56//action:notification PID Cycles 2/3
 * &lt;&lt; [+103714ms]  bias: 22 d: 22 min: 199.83 max: 200.56 Ku: 77.16 Tu: 6.08
 * &lt;&lt; [+103715ms]  Kp: 46.30 Ki: 15.23 Kd: 35.19
 * &lt;&lt; [+103716ms] ok P15 B3
 * ** 69 line(s) in 103717 ms; ended with an ok: true
 * </pre>
 *
 * <p>Three numbers a progress estimate can be built on, and one trap:
 *
 * <ul>
 *   <li><b>Heat-up is 54 s of the 104 s</b> - 25 C to 200 C at {@code @:127}, about 3.2 C/s, and the
 *       same stretch takes 4 s when the run starts at 190 C (step 4b, which is why its identical C3
 *       took 53,591 ms rather than 103,717 ms). <b>So the duration is dominated by the starting
 *       temperature, not by the cycle count</b>, and a tab's "about N minutes" has to be computed
 *       from the current reading rather than from {@code C}.</li>
 *   <li><b>The first overshoot costs another ~37 s</b>: cycle 0/3 is announced at +57 s, the peak is
 *       209.37 C, and cycle 1/3 only lands at +91 s once it has decayed back past 200 C at ~0.3 C/s.
 *       Cycles 2 and 3 then take 6.4 s and 6.1 s each - which is what {@code Tu: 6.08} says.</li>
 *   <li><b>{@code PID Cycles 0/3} is announced before any cycle has been measured</b>, right after
 *       the target is first reached. So the notice counts cycles <em>completed</em> and a progress
 *       bar reading it gets 0, 1, 2, 3 for a {@code C3} run - four notices, not three.</li>
 *   <li><b>The trap: {@code Ku:}/{@code Tu:} only ever appear on the <em>last</em> cycle's line</b>,
 *       and the first two cycles' lines carry a glued {@code //action:} tail instead. Reproduced on
 *       all four completed runs (B's one, C's two), so it is systematic and not a one-off.</li>
 * </ul>
 *
 * <h3>(B) The apply path, measured end to end</h3>
 *
 * <pre>
 * &gt;&gt; M301 E0 P33.28 I10.95 D25.29      &lt;&lt; [+3ms] ok P15 B3
 * &gt;&gt; M503                              &lt;&lt; echo:  M301 P33.28 I10.95 D25.29      it landed, live
 * &gt;&gt; M500                              &lt;&lt; [+3ms] //action:notification Settings Stored
 *                                      &lt;&lt; [+3ms] ok P15 B3
 * &gt;&gt; M501                              &lt;&lt; [+6ms] ok P15 B3                      bare, no echo at all
 * &gt;&gt; M503                              &lt;&lt; echo:  M301 P33.28 I10.95 D25.29      still the new numbers
 * &gt;&gt; M304 P10.00 I0.023 D305.4         &lt;&lt; echo:Unknown command: "M304 P10.00 I0.023 D305.4"
 *                                      &lt;&lt; ok P15 B3
 * </pre>
 *
 * <p>Four facts for the tab, and one warning:
 *
 * <ul>
 *   <li><b>{@code M301 E0 P… I… D…} is accepted with a bare {@code ok}</b> and the new constants are
 *       live immediately - the next {@code M503} reports them.</li>
 *   <li><b>{@code M500} announces itself</b> as {@code //action:notification Settings Stored}, which
 *       already decodes to {@code ActionRs}. {@code M501} says <em>nothing at all</em> but its
 *       {@code ok}.</li>
 *   <li><b>{@code M501} is not an undo.</b> It reloads what {@code M500} wrote, so after this
 *       sequence the EEPROM and the live settings both hold the autotuned numbers. <b>This run left
 *       {@code M301 P33.28 I10.95 D25.29} persisted on the simulator</b>; the factory
 *       {@code P22.20 I1.08 D114.00} is gone until somebody writes it back or runs {@code M502}
 *       {@code M500}. The probe's step 9 comment calling {@code M501} "a known place" is right only
 *       in the sense that it is <em>known</em>.</li>
 *   <li><b>{@code M304} does not exist on this build</b> - {@code echo:Unknown command: "…"},
 *       decoded as {@code UnknownCommand}. That is the second, independent proof there is no bed PID
 *       here; the first is {@code Bad heater id} below.</li>
 * </ul>
 *
 * <h3>(A) An autotune the firmware refused, {@code M303 E0 C3 S200} with the hotend already at
 * 230 C - eight lines in 157 ms</h3>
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
 *       218 C (step 7d below) and at 175.56 C and 190.00 C in run B. Marlin's own
 *       {@code PID_autotune} tests the target against {@code maxtemp - HOTEND_OVERSHOOT}; this build
 *       does something else, and the boundary sits between 218 and 230. <b>Run B found that the same
 *       wording covers two different guards</b>, told apart by whether {@code PID Autotune start} is
 *       printed - see the refusal table below.</li>
 *   <li><b>The heater-state line has a leading space and decodes to
 *       {@link BareTemperatureRs}</b> - {@code  T:230.00 /0.00 B:75.00 /0.00 @:127 B@:0}. It is
 *       written <em>by the autotune</em> and not by {@code M155}, which this probe had switched off
 *       at step 0. Difference 2 above is why it is in the capture at all.</li>
 *   <li><b>The target reads {@code /0.00} throughout.</b> An autotune drives the heater without
 *       setting a target, so a readout that shows "current of target" has nothing to show for the
 *       duration of one.</li>
 * </ul>
 *
 * <h3>(A, B) Every refusal this wire produces, with the exact wording to cite</h3>
 *
 * <p>All five wordings were measured, and run C reproduced four of them to the byte on a second
 * restart. The last column is the distinction run B turned up: a refusal that prints
 * {@code PID Autotune start} first has <em>entered</em> the routine, and one that does not was
 * rejected before it.
 *
 * <pre>
 * M303 E0 C3 S200 at 230 C   PID Autotune failed! Temperature too high   157 ms   start printed  (A)
 * M303 E0 S500    at 190 C   PID Autotune failed! Temperature too high     6 ms   NO start line  (B)
 *                            ... and again, 2nd restart                    4 ms   NO start line  (C)
 * M303 E0 C3 S20  at 190 C   PID Autotune failed! Temperature too high    13 ms   start printed  (B)
 *                            ... and again, 2nd restart                  100 ms   start printed  (C)
 * M303 E5 C3 S200            PID Autotune failed! Bad heater id            4 ms   NO start line  (B)
 *                            ... and again, 2nd restart                    3 ms   NO start line  (C)
 * M303 E-2 C3 S50            PID Autotune failed! Bad heater id            7 ms   NO start line  (B)
 *                            ... and again, 2nd restart                    2 ms   NO start line  (C)
 * M303 E-1 C3 S60            PID Autotune failed! Bad heater id            5 ms   NO start line  (A, B, C)
 * M303 E0 C5 S200 at 190 C   PID Autotune failed! timeout                 34 ms   start printed  (B)
 * </pre>
 *
 * <p>The milliseconds vary and the wordings do not, which is the right way round: a re-run is correct
 * for the conditions it ran in - the same rule {@link SettingsProbe} records for its line counts -
 * while the strings are what a decoder would be built on.
 *
 * <p>Six things, and the last two are new wording:
 *
 * <ul>
 *   <li><b>{@code S500} is refused in 6 ms with no {@code PID Autotune start} and no
 *       {@code Heating...}</b>, while {@code S20} at the same 190 C prints
 *       {@code //action:notification PID Autotune}, {@code PID Autotune start},
 *       {@code //action:notification Heating...} and one heater-state line <em>before</em> failing at
 *       +10 ms. Same sentence, two different guards: a target the machine will not accept, and a
 *       current temperature already past the target.</li>
 *   <li><b>A {@code Temperature too high} refusal is announced three ways</b> -
 *       {@code PID Autotune failed! Temperature too high} as prose,
 *       {@code //action:notification Autotune failed! Temperature too high.} (note the full stop and
 *       the dropped {@code PID}) and then {@code //action:notification MarlinSim Ready.}</li>
 *   <li><b>A {@code Bad heater id} refusal is announced <em>once</em></b>, as prose, with no
 *       {@code //action:} of any kind - two lines in total including the {@code ok}. A tab built on
 *       notifications alone would show nothing at all for a bad heater index.</li>
 *   <li><b>{@code E-2} (the chamber) and {@code E5} draw the identical wording to {@code E-1}</b>:
 *       {@code PID Autotune failed! Bad heater id}. That is the wording to cite for "out of scope",
 *       and it is now measured rather than inferred from the bed's.</li>
 *   <li><b>{@code M303 E0 C5 S200} at exactly 190.00 C failed as a <em>timeout</em> in 34 ms</b> -
 *       {@code PID Autotune failed! timeout} (lower case) with
 *       {@code //action:notification Autotune failed! Timeout.} (capitalised) one line <em>before</em>
 *       it. A fifth distinct failure wording, and the prose and the notification disagree on case, so
 *       a decoder must not match them to each other.</li>
 *   <li><b>So this build has no bed PID</b> - {@code M503}'s dump carries {@code echo:; Hotend PID:}
 *       and {@code echo:  M301 …} and <b>no {@code M304} line</b>, and {@code M304} sent anyway
 *       answers {@code echo:Unknown command:}. {@code Cap:} says nothing about PID either way; the
 *       38-line roster has no entry for it, so asking and reading the refusal is the only test.</li>
 * </ul>
 *
 * <p><b>(A) A refused autotune stores nothing either</b> - the weaker half of the control above, kept
 * because it is a separate measurement: {@code echo:  M301 P22.20 I1.08 D114.00} before and after a
 * {@code Temperature too high} refusal.
 *
 * <h3>(A) Interruptibility - a live autotune does not acknowledge anything</h3>
 *
 * <p>By step 7d the hotend had drifted down to 218 C, so {@code M303 E0 C10 S200} ran for real, and
 * this is what it did:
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
 *       running autotune blocks the command queue, and <b>nothing a host sends during one comes
 *       back while it runs</b>. (Run B refined the second half of that sentence: the commands are
 *       <em>queued</em>, not discarded - see below.)</li>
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
 * <h3>(B) Interruptibility again, on two runs that finished - the queue is blocked, not lost</h3>
 *
 * <p>Both C10 runs completed (95,740 ms and 95,121 ms) with the interjections scheduled off step 3's
 * measured C3 duration, so both landed well inside a live run. The tail of run 7a:
 *
 * <pre>
 * &gt;&gt; M303 E0 C10 S200
 * &gt;&gt; [ +14717ms] M105       (a) is anything answered mid-run?
 * &gt;&gt; [ +29432ms] M108       (b) does M108 abort the run?
 *                 (... cycles 1/10 to 10/10, uninterrupted, heater-state reports every 2 s ...)
 * &lt;&lt; [ +95739ms] PID Autotune finished! Put the last Kp, Ki and Kd constants from below into Configuration.h
 * &lt;&lt; [ +95740ms] ok P15 B3                                          [marlin] AdvancedOkRs
 * &lt;&lt; [ +95744ms] ok T:199.55 /0.00 B:25.00 /0.00 &#64;:22 B&#64;:0            [marlin] OkTemperatureRs
 * &lt;&lt; [ +95744ms] ok P15 B3                                          [marlin] AdvancedOkRs
 * </pre>
 *
 * <p>Four answers, and the first is the one a Cancel button turns on:
 *
 * <ul>
 *   <li><b>A command written into a live autotune is queued, executed afterwards and acknowledged
 *       afterwards.</b> Three {@code ok}s arrive within 5 ms of each other at the end: the
 *       autotune's own {@code ok P15 B3}, then {@code ok T:…} for the {@code M105} written 81 s
 *       earlier, then {@code ok P15 B3} for the {@code M108}. In order, nothing lost. So the host's
 *       send window is not starved of credit for ever - it is starved for the duration of the run,
 *       and then paid in full.</li>
 *   <li><b>{@code M108} does not abort an autotune.</b> Written at +29,432 ms into a C10 run, the run
 *       went on to 10/10 and finished normally at +95,739 ms. Marlin's loop checks
 *       {@code wait_for_heatup} and {@code M108} clears it; on this build that is not enough, and
 *       question 6's second half is now <b>answered: no</b>.</li>
 *   <li><b>{@code M104 S0} does not abort one either</b>, re-measured on run 7d: written at
 *       +29,427 ms, the run finished at +95,119 ms with its constants. Run A's {@code M104 S0} did
 *       not abort anything either - it preceded a death that run B did not reproduce.</li>
 *   <li><b>Writing into a live autotune did not kill the firmware this time.</b> Same command, same
 *       build, two runs: the session stayed up, {@code M105} afterwards answered in 6 ms, and the
 *       final {@code M104 S0}/{@code M140 S0} were acknowledged. Run A's silence is therefore
 *       <b>not</b> attributable to {@code M104 S0} and stays UNMEASURED.</li>
 * </ul>
 *
 * <p><b>(B, C) Duration against cycle count, question 5 - the starting temperature dominates it.</b>
 * On the same heater and the same {@code S200}: from 190 C, <b>C3 took 58,839 ms (B) and 53,591 ms
 * (C)</b> and <b>C10 took 95,740 ms and 95,121 ms (B)</b>; from a cold 25 C, <b>C3 took 103,717 ms
 * (C)</b>. Not proportional to {@code C} in any of it: the heat-up is 0-54 s depending on where the
 * hotend started, the first cycle costs another ~37-40 s (the 209.37 C overshoot has to decay back
 * past 200 C at the simulator's ~0.3 C/s) and every later cycle ~6 s, which is also what
 * {@code Tu: 6.08} says. C5 has never completed - see UNMEASURED.
 *
 * <p><b>(B) The constants converge, and the last cycle is the one to apply.</b> Over C10 the reported
 * {@code Kp} went 44.56, 40.03, 36.34, 33.28, 33.28, 33.28, 33.28, 33.28 - so a tab reading the
 * <em>last</em> {@code Kp:} line agrees with the {@code #define DEFAULT_KP} that follows it, as the
 * completion notice instructs. {@code Ku} fell 74.26 -&gt; 55.46 with {@code Tu} steady at 6.08.
 *
 * <p><b>The control for an ordinary command's latency</b>, which is what a blocked queue has to be
 * told apart from: {@code M105} answered {@code ok T:230.00 /230.00 B:75.00 /75.00 @:13 B@:0} in
 * 86 ms on connect (A), {@code ok T:175.67 /0.00 …} in 7 ms on connect (B),
 * {@code ok T:25.00 /0.00 B:25.00 /0.00 @:0 B@:0} in 6 ms on connect (C), and 11 ms mid-session. An
 * autotune answers in neither.
 *
 * <p><b>(B, C) {@link #coolTo} is exercised.</b> Across the two runs, five of its calls were no-ops
 * (175.56 C, 190.00 C twice, 25.00 C, 190.00 C - all already under the ceiling, and each said so) and
 * four really waited: 199.55 to 190.00 in 35,116 ms and 193.18 to 190.00 in 10,036 ms (B), and
 * 199.89 to 190.00 in 35,080 ms and again in 35,077 ms (C). That is ~0.28 C/s with both heaters off,
 * reproduced to within 3 ms over 35 s on a second restart, which is the number to size any later
 * cooling wait with.
 *
 * <h2>UNMEASURED</h2>
 *
 * <p>Run B closed the big ones - a completed autotune, the result lines, the apply path, the refusal
 * paths and whether {@code M108} aborts - and run C closed {@code U1}. What is left:
 *
 * <ul>
 *   <li><b>The C5 leg of question 5, and with it any claim that duration tracks the cycle count.</b>
 *       {@code M303 E0 C5 S200} has never completed: run B refused it as a {@code timeout} in 34 ms
 *       and run C's session died inside it at +7,103 ms. What <em>is</em> measured is C3 twice
 *       (103,717 ms cold, 53,591 ms from 190 C) and C10 twice (95,740 ms and 95,121 ms from 190 C),
 *       which already says the starting temperature dominates - but the clean C3/C5/C10 ladder at one
 *       starting temperature does not exist.</li>
 *   <li><b>Why the firmware goes silent, and run C made this sharper rather than closing it.</b> Run
 *       C died <b>inside an {@code M303} with no interjection written at all</b> - no {@code M105},
 *       no {@code M108}, no {@code M104 S0} - at +7,103 ms of a C5 run, three lines after the hotend
 *       first overshot the target ({@code T:201.11 … @:0}). So {@code M104 S0} is now <b>ruled out</b>
 *       as run A's cause rather than merely unproven, and what is left is that <b>MarlinSim dies
 *       non-deterministically inside a running autotune</b>: four {@code M303} runs completed (B's
 *       C3 and two C10s, C's two C3s) and two killed the session (A's C10, C's C5). No
 *       {@code Error:}, no {@code kill} text and no {@code //action:} precedes it either time. That
 *       is a property of the simulator and not of {@code M303}, and it is the reason this probe runs
 *       step 7 last and reports a partial capture rather than hanging.</li>
 *   <li><b>{@code M303 … D} (the {@code d} flag) and a {@code C1} single cycle.</b> Neither spelling
 *       has been on this wire.</li>
 *   <li><b>Whether {@code U1} also writes the EEPROM on a build where {@code M500} has not run.</b>
 *       Run C sent {@code M500} at step 9c, after step 4b, so the two are not separated. What is
 *       measured is that {@code U1} moves the live settings; that it does <em>not</em> write the
 *       EEPROM is inference from Marlin's source, not from this wire.</li>
 *   <li><b>Anything about a bed or chamber autotune beyond the refusal.</b> This build has neither
 *       heater's PID, so {@code M304}, a bed {@code bias:} line and a bed completion notice cannot be
 *       provoked here at all. A machine with {@code PIDTEMPBED} is needed.</li>
 *   <li><b>Whether the result lines look the same on real hardware.</b> Two of the captured facts are
 *       things a simulator could plausibly get wrong on its own: the glued
 *       {@code max: …//action:notification} line, and "from <em>below</em>" where Marlin's source
 *       says "from above". Both are measured here and neither is confirmed against a real printer.</li>
 *   <li><b>A build with no PID at all</b> ({@code PIDTEMP} off), which answers {@code M303} as an
 *       unknown command - the same capability-absent limitation {@link BedLevelingProbe} records for
 *       its leveling variants.</li>
 *   <li><b>What the simulator does with a second client - and the two runs disagree.</b> Run B found
 *       that the simulator did <em>not</em> reboot when run A's socket closed: it finished run A's
 *       abandoned autotune and delivered 15 buffered lines - the whole completion block, cycle
 *       notices, {@code #define}s and a stale {@code ok P15 B3} - into run B's connection, before run
 *       B had written anything. Run C, after an operator restart, saw the opposite: an empty banner
 *       drain, {@link #resync} synchronised on its first attempt, and {@code T:25.00} - a genuinely
 *       rebooted machine. So whether a new connection inherits the previous session depends on how
 *       the previous one ended, and neither mechanism is established. That is why {@link #resync}
 *       exists and why it runs unconditionally at step 0 rather than when a banner looks odd.</li>
 * </ul>
 */
public final class PidAutotuneProbe {

    private PidAutotuneProbe() {
    }

    /**
     * How many consecutive quiet read windows a patient drain tolerates once a step has spoken -
     * {@link #AUTOTUNE_READ_MS} each, so eight of them is four minutes of silence. Sized for the
     * heating phase of an autotune started from a cold machine, which says nothing at all for as long
     * as it takes to reach the target; {@link #AUTOTUNE_BUDGET_MS} is still the hard bound.
     */
    private static final int QUIET_WINDOWS = 8;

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

    /** How long the last {@link #timed} step took - the wall clock to the {@code ok}, or past the budget. */
    private static long lastTimedMs = -1;

    /**
     * How long step 3's C3 run took. Step 7 schedules its interjections off this rather than off a
     * guess: the first run of this probe scheduled them at +3s and +6s and the autotune it meant to
     * interrupt was over in 105 ms, so both landed on an idle machine and measured nothing.
     */
    private static long hotendRunMs = -1;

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
            var tuned = hotendAutotune(out, in, encoded);
            var after = storedPid(out, in, "STEP 4: stored PID AFTER the autotune (the other half)");
            compareStored(before, after);
            storeFlag(out, in, encoded, after);
            applyPath(out, in, encoded, tuned);
            refusals(out, in, encoded);
            bedAutotune(out, in, encoded);
            cycleCount(out, in);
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
        drain(in, 15_000, 3_000, 2, 2000, line -> false, true);
        System.out.println("  (" + suppressed + " temperature auto-report lines suppressed so far)");

        // The simulator reboots when a client disconnects, so a run that starts moments after the
        // previous one reads the tail of a boot. Everything below counts replies, so the run has to
        // begin at a known point in the stream rather than in the middle of a banner.
        resync(out, in, "start every later step from a known point in the reply stream");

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
        var store = enc(new PIDAutotune(0, 3, new BigDecimal("200"), true, false));

        System.out.printf("  PIDAutotune(0, 3, 200, null, false)      -> %s%n", hotend);
        System.out.printf("  PIDAutotune(-1, 3, 60, null, false)      -> %s%n", bed);
        System.out.printf("  PIDAutotune(-2, 3, 50, null, false)      -> %s%n", chamber);
        System.out.printf("  SetHotendPID(0, 22.20, 1.08, 114.00)     -> %s%n", setHotend);
        System.out.printf("  SetBedPID(10.00, 0.023, 305.4)           -> %s%n", setBed);
        System.out.printf("  PIDAutotune(0, 3, 200, true, false)      -> %s%n", store);
        System.out.println();
        System.out.println("  --- the open question: does a negative index survive the encoder? ---");
        System.out.println("  bed line contains 'E-1':     " + bed.contains("E-1"));
        System.out.println("  chamber line contains 'E-2': " + chamber.contains("E-2"));

        return List.of(hotend, bed, chamber, setHotend, setBed, store);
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

    /**
     * The one step the whole run exists for, which is why it is first after the controls: a
     * <em>completed</em> C3 autotune, and the Kp/Ki/Kd it reports, which step 9 then applies. Returns
     * null when the run reported no constants, and the apply path then falls back to literals.
     */
    private static String[] hotendAutotune(OutputStream out, BufferedReader in, List<String> encoded) {
        System.out.println();
        System.out.println("##### STEP 3: THE MAIN MEASUREMENT - a hotend autotune, timed #####");
        System.out.println("# Auto-report suppression is OFF from here: a heater-state line inside an");
        System.out.println("# autotune decodes to BareTemperatureRs and is exactly what is being measured.");
        System.out.println("# Three cycles, not ten: a run that finishes is worth more than a long one.");
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        suppressAutoReports = false;
        var replies = timed(out, in, "3. " + encoded.get(0) + " - a hotend autotune via PIDAutotune",
                encoded.get(0), AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        suppressAutoReports = true;
        hotendRunMs = lastTimedMs;

        var constants = constantsFrom(replies);
        System.out.println();
        System.out.println("  --- did this run report constants a host could apply? ---");
        System.out.println("  Kp/Ki/Kd read off the run: "
                + (constants == null ? "NONE - no Kp:/Ki:/Kd: and no #define DEFAULT_K* line arrived"
                : constants[0] + " / " + constants[1] + " / " + constants[2]));
        return constants;
    }

    /**
     * The last Kp/Ki/Kd a run reported, read off its own output and nothing else. Both shapes are
     * looked for because it is not known which this build writes: the per-cycle
     * {@code Kp: … Ki: … Kd: …} line, and {@code say_default_()}'s one-per-line
     * {@code #define DEFAULT_KP …}. The {@code #define} form wins when both are present - those are
     * the final constants rather than a cycle's working values.
     */
    private static String[] constantsFrom(List<String> lines) {
        String kp = null, ki = null, kd = null;
        String dkp = null, dki = null, dkd = null;
        for (var line : lines) {
            var p = numberAfter(line, "Kp:");
            var i = numberAfter(line, "Ki:");
            var d = numberAfter(line, "Kd:");
            if (p != null && i != null && d != null) {
                kp = p;
                ki = i;
                kd = d;
            }
            var defP = numberAfter(line, "DEFAULT_KP");
            var defI = numberAfter(line, "DEFAULT_KI");
            var defD = numberAfter(line, "DEFAULT_KD");
            if (defP != null) dkp = defP;
            if (defI != null) dki = defI;
            if (defD != null) dkd = defD;
        }
        if (dkp != null && dki != null && dkd != null) return new String[]{dkp, dki, dkd};
        if (kp != null) return new String[]{kp, ki, kd};
        return null;
    }

    /** The number following {@code token} on {@code line}, or null if the token or the number is absent. */
    private static String numberAfter(String line, String token) {
        var at = line.indexOf(token);
        if (at < 0) return null;
        var i = at + token.length();
        while (i < line.length() && line.charAt(i) == ' ') i++;
        var start = i;
        while (i < line.length() && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '.'
                || line.charAt(i) == '-' || line.charAt(i) == '+')) i++;
        return i > start ? line.substring(start, i) : null;
    }

    // ----- step 4b: the U flag, which is the only thing that could delete step 9 ---------------

    /**
     * {@code M303 E0 C3 S200 U1}, and {@code M503} after it - the one question the previous capture
     * named as its top open item. Marlin's {@code U1} means "use the result", so if the firmware
     * stores the constants itself then the Calibration tab needs no {@code M301} step at all and the
     * whole apply path below it is dead weight. If it does not, the tab must read the numbers out of
     * undecoded prose and send them back, which is a decoder and a round trip rather than a flag.
     *
     * <p>The control is step 4's dump, passed in: the same {@code M503} line before this autotune and
     * after it, with only the {@code U1} differing from step 3's command.
     */
    private static void storeFlag(OutputStream out, BufferedReader in, List<String> encoded,
                                  List<String> beforeU) {
        System.out.println();
        System.out.println("##### STEP 4b: M303 ... U1 - does the firmware store the result itself? #####");
        System.out.println("# The previous capture's top UNMEASURED item. Identical to step 3 but for the U");
        System.out.println("# word, so the M503 line either changed by itself or it did not.");
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        suppressAutoReports = false;
        var replies = timed(out, in, "4b-i. " + encoded.get(5) + " - autotune, asking the firmware to keep it",
                encoded.get(5), AUTOTUNE_BUDGET_MS, AUTOTUNE_READ_MS);
        suppressAutoReports = true;

        var reported = constantsFrom(replies);
        System.out.println();
        System.out.println("  Kp/Ki/Kd this U1 run reported: "
                + (reported == null ? "NONE" : reported[0] + " / " + reported[1] + " / " + reported[2]));

        var afterU = storedPid(out, in, "STEP 4b-ii: stored PID after an M303 ... U1");
        System.out.println();
        System.out.println("  --- did U1 make the firmware store the result? ---");
        for (var i = 0; i < Math.max(beforeU.size(), afterU.size()); i++) {
            System.out.printf("  before U1  %s%n", i < beforeU.size() ? beforeU.get(i) : "(absent)");
            System.out.printf("  after  U1  %s%n", i < afterU.size() ? afterU.get(i) : "(absent)");
        }
        System.out.println("  verdict: " + (beforeU.equals(afterU)
                ? "NO - U1 changed nothing in M503, so the host must apply the constants itself"
                : "YES - the dump changed, so U1 stores the result and no M301 step is needed"));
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
        System.out.println("# A C10 run, then an M105 (is the command queue blocked?) and an M108 (does");
        System.out.println("# clearing wait_for_heatup abort the loop?). Both are written without waiting");
        System.out.println("# for the autotune, so the reader runs on its own thread and every line below");
        System.out.println("# is stamped from the M303 write.");
        System.out.println("#");
        System.out.println("# Run last on purpose - see the note under step 8 for what it cost the first");
        System.out.println("# time it ran in the middle.");

        var wire = enc(new PIDAutotune(0, 10, new BigDecimal("200"), null, false));
        // Scheduled off step 3's C3 duration rather than off a guess: C10 cannot be shorter than C3,
        // so a quarter and a half of a C3 run both land inside the C10 one. The first run of this
        // probe used +3s/+6s against a run that ended in 105ms and measured an idle machine twice.
        var firstAt = interjectAt(hotendRunMs, 4, 3_000);
        var secondAt = interjectAt(hotendRunMs, 2, 6_000);
        System.out.printf("# Interjections at +%dms and +%dms, from step 3's observed %s%n",
                firstAt, secondAt, hotendRunMs >= 0 ? hotendRunMs + "ms C3 run" : "run (not measured)");

        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        var first = interleaved(out, in, "7a/7b/7c. " + wire + " interrupted by M105 then M108", wire,
                List.of(new Interjection(firstAt, "M105", "(a) is anything answered mid-run?"),
                        new Interjection(secondAt, "M108", "(b) does M108 abort the run?")),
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
        if (first.endedBefore(firstAt)) {
            System.out.println("  NOTE: the first run ended at +" + first.endMarkerAt() + "ms, before the");
            System.out.println("  interjection scheduled for +" + firstAt + "ms could be written, so 7b never");
            System.out.println("  landed inside a live autotune and is UNMEASURABLE in this run.");
        }
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        var second = interleaved(out, in, "7d. " + wire + " interrupted by M104 S0", wire,
                List.of(new Interjection(firstAt, "M105", "(d) is anything answered mid-run?"),
                        new Interjection(secondAt, "M104 S0", "(d) does a zero target abort the run?")),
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

    /** One fraction of an observed run length, floored at 250 ms so a write still has somewhere to land. */
    private static long interjectAt(long observedMs, int divisor, long fallbackMs) {
        if (observedMs < 0) return fallbackMs;
        return Math.max(250, observedMs / divisor);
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
        System.out.println("# ORDER: steps 3, 9 and 8 run BEFORE step 7, in that order - the measurement");
        System.out.println("# most wanted first, then the cheapest, then the one that can end the session.");
        System.out.println("# The first run of this probe wrote M104 S0 into a live autotune at step 7d,");
        System.out.println("# after which the firmware went silent for 30s and then closed the socket, and");
        System.out.println("# every one of steps 8, 9 and 10 reported only 'write failed'. One socket per");
        System.out.println("# run is the rule - the simulator reboots on disconnect - so there is no");
        System.out.println("# recovering from that. Step 7 is therefore last, where losing the session");
        System.out.println("# costs nothing.");
        System.out.println("#");
        System.out.println("# Within this step the two index refusals go first and S500 after them: an");
        System.out.println("# index this machine does not have cannot start a heater, while S500 against a");
        System.out.println("# cooled hotend might actually be attempted - and a 500 C attempt is the most");
        System.out.println("# likely thing here to trip thermal protection and take the session with it.");
        suppressAutoReports = false;

        timed(out, in, "8a. M303 E5 C3 S200 - a heater index this machine does not have",
                "M303 E5 C3 S200", 120_000, AUTOTUNE_READ_MS);
        timed(out, in, "8b. " + encoded.get(2) + " - the chamber, expected absent on this build"
                        + " (the exact refusal wording is what gets cited)",
                encoded.get(2), 120_000, AUTOTUNE_READ_MS);
        coolTo(out, in, COOL_CEILING_C, COOL_BUDGET_MS);
        timed(out, in, "8c. M303 E0 S500 - a target above any sane max: refused, clamped or attempted?"
                        + " (180s budget: if it is being attempted, that is already the answer)",
                "M303 E0 S500", 180_000, AUTOTUNE_READ_MS);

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

    private static void applyPath(OutputStream out, BufferedReader in, List<String> encoded, String[] tuned) {
        System.out.println();
        System.out.println("##### STEP 9: the apply path - M301, M500, M501 #####");
        System.out.println("# Second in the run, not last: it was the whole of what the previous capture");
        System.out.println("# missed, and it is cheap and quick next to another autotune.");

        var wire = hotendPid(tuned);
        if (tuned == null) {
            System.out.println("# The autotune reported no constants, so these are the literals from step 1");
            System.out.println("# and the step measures the apply path rather than the round trip.");
        } else {
            System.out.println("# P/I/D are the numbers step 3's autotune reported, so this is the real");
            System.out.println("# round trip: tune -> apply -> read back.");
        }

        send(out, in, "9a. " + wire + " - set the hotend constants", wire);
        storedPid(out, in, "STEP 9b: stored PID after M301 - did it land?");
        send(out, in, "9c. M500 - persist to EEPROM", "M500");
        send(out, in, "9d. M501 - load the EEPROM back, so a re-run starts from a known place", "M501");
        storedPid(out, in, "STEP 9e: stored PID after M501");
        send(out, in, "9f. " + encoded.get(4) + " - the bed constants, for the refusal wording only",
                encoded.get(4));
    }

    /** {@code M301} for the numbers an autotune reported, or step 1's literals when it reported none. */
    private static String hotendPid(String[] tuned) {
        if (tuned == null) {
            return enc(new SetHotendPID(0, new BigDecimal("22.20"), new BigDecimal("1.08"),
                    new BigDecimal("114.00"), null, null, null));
        }
        try {
            return enc(new SetHotendPID(0, new BigDecimal(tuned[0]), new BigDecimal(tuned[1]),
                    new BigDecimal(tuned[2]), null, null, null));
        } catch (NumberFormatException unparseable) {
            System.out.println("  !! the reported constants did not parse as numbers: " + unparseable);
            return enc(new SetHotendPID(0, new BigDecimal("22.20"), new BigDecimal("1.08"),
                    new BigDecimal("114.00"), null, null, null));
        }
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
        lastTimedMs = elapsed;
        var acked = !replies.isEmpty() && endsAnAnswer(replies.get(replies.size() - 1));
        System.out.printf("  ** %d line(s) in %d ms; ended with an ok: %s%n", replies.size(), elapsed, acked);
        if (!acked) {
            System.out.println("  !! NO ok inside " + budgetMs + "ms - the send window would still be waiting");
            resync(out, in, "this step never saw its own ok, so the stream is at an unknown point");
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
        acked(out, in, "M104 S0");
        acked(out, in, "M140 S0");
        var deadline = System.nanoTime() + budgetMs * 1_000_000L;
        var started = System.nanoTime();
        var polls = 0;
        while (!remoteClosed && System.nanoTime() < deadline) {
            stepStarted = System.nanoTime();
            quietly(out, "M105");
            // Until an `ok` that carries a T: field, which is M105's answer and nothing else's - a
            // plain `ok` here would be some other command's and would leave this poll reading the
            // stream one reply behind for the rest of the run.
            var replies = drain(in, 20_000, 5_000, 1, 40, PidAutotuneProbe::isTemperatureOk, false);
            var reading = pick(replies, "T:");
            var current = celsius(reading);
            polls++;
            System.out.printf("  .. [%+7dms] %s   %s%n", sinceMs(started), reading.trim(),
                    polls == 1 ? "(the reading this wait started from)" : "");
            if (current != null && current <= maxC) {
                System.out.printf("  -- below %d C after %d ms%s%n", maxC, sinceMs(started),
                        polls == 1 ? " - already cold, this wait was a NO-OP" : "");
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

    /**
     * Writes a housekeeping line and reads its acknowledgement, printing one compact line.
     *
     * <p>Reading the {@code ok} is the whole point and {@link #quietly} on its own is what this
     * replaced: two un-read acknowledgements left every later step reading the stream two replies
     * behind, so an autotune's output arrived under the next step's heading. Measured - the first run
     * of the reordered probe reported step 3's {@code M303} as "2 lines in 0 ms, ended with an ok"
     * (it had read the two stale {@code ok}s) and then printed the real autotune's
     * {@code PID Autotune start} under step 9a's {@code M301}.
     */
    private static void acked(OutputStream out, BufferedReader in, String wire) {
        if (remoteClosed) return;
        stepStarted = System.nanoTime();
        quietly(out, wire);
        var replies = drain(in, 20_000, 5_000, 1, 40, PidAutotuneProbe::endsAnAnswer, false);
        System.out.printf("  .. %-10s -> %s%n", wire,
                replies.isEmpty() ? "(no reply inside the window)" : replies.get(replies.size() - 1).trim());
    }

    /**
     * Reads forward until an {@code ok} carrying a {@code T:} field - M105's answer and nothing
     * else's - so that whatever a previous step left unread is swallowed here rather than mistaken
     * for the next step's answer.
     *
     * <p>Every step of this probe counts replies, so one unread acknowledgement anywhere misattributes
     * every line after it. This is the one operation that can put the stream back at a known point,
     * and it is cheap enough to run after any step that did not see its own {@code ok}.
     */
    private static boolean resync(OutputStream out, BufferedReader in, String why) {
        if (remoteClosed) return false;
        System.out.println();
        System.out.println("--- resync (" + why + ") ---");
        var wasSuppressing = suppressAutoReports;
        suppressAutoReports = false;
        try {
            for (var attempt = 1; attempt <= 3 && !remoteClosed; attempt++) {
                stepStarted = System.nanoTime();
                quietly(out, "M105");
                var replies = drain(in, 30_000, 5_000, 1, 400, PidAutotuneProbe::isTemperatureOk, true);
                if (!replies.isEmpty() && isTemperatureOk(replies.get(replies.size() - 1))) {
                    System.out.println("  -- synchronised on attempt " + attempt);
                    return true;
                }
                System.out.println("  !! attempt " + attempt + " saw no 'ok T:' - trying again");
            }
            System.out.println("  !! NOT synchronised: every line below may belong to an earlier command");
            return false;
        } finally {
            suppressAutoReports = wasSuppressing;
        }
    }

    /** An {@code ok} carrying a temperature, which on this wire only {@code M105} answers with. */
    private static boolean isTemperatureOk(String line) {
        return endsAnAnswer(line) && line.contains("T:");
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
        if (replies.isEmpty() || !endsAnAnswer(replies.get(replies.size() - 1))) {
            resync(out, in, "'" + wire + "' never saw its own ok");
        }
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
