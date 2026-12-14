package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #201: <strong>which</strong> file a card is printing, which nothing in this farm had ever
 * asked. {@code PrintStatusIntegrationTest} is the sibling and covers <em>how far through</em> -
 * {@code M27}'s byte position - and the two are separate classes because they rest on two different
 * firmware answers that happen to share a command letter.
 *
 * <h2>The wire facts this feature is designed on, all measured</h2>
 * {@code :backend:terminal:probeSdCurrentFile} against
 * {@code FIRMWARE_NAME:Marlin bugfix-2.1.x MACHINE_TYPE:MarlinSim} on {@code localhost:8099},
 * 2026-12-10. Three modes; the second and third exist because the first drew a wrong conclusion
 * from one sample.
 *
 * <p><strong>1. {@code M27 C} is a different answer, not an extra field.</strong> One line, never a
 * byte position - so a host that wants both the name and the progress has to send two blocks:
 *
 * <pre>
 * &gt;&gt; N27 M27 C*64   &lt;&lt; Current file: CUR.GCO      &lt;&lt; ok N27 P15 B3
 * &gt;&gt; N28 M27*44     &lt;&lt; SD printing byte 0/269     &lt;&lt; ok N28 P15 B3
 * </pre>
 *
 * <p><strong>2. The name is the DOS 8.3 upper-case spelling</strong>, for a file written to the card
 * as {@code cur.gco} and opened by {@code M23 cur.gco} - whose own {@code File opened: cur.gco} echo
 * keeps the lower case. This build reports {@code Cap:LFN_WRITE:0} and {@code Cap:LONG_FILENAME:0},
 * and {@code M28 currentfile.gcode} is refused outright ({@code open failed, File:
 * currentfile.gcode.}), so a long name never reaches the card at all on this firmware. That is why
 * matching a printing filename against the server's store has to try {@code GcodeFile.shortName} and
 * not only {@code name} - see {@link #theNameOnTheWireIsTheShortNameTheServerRemembered()}.
 *
 * <p><strong>3. A file merely selected is named too</strong> - {@code M27 C} after an {@code M23}
 * with no {@code M24} behind it answers {@code Current file: CUR.GCO}, which agrees with plain
 * {@code M27} already answering {@code SD printing byte 0/<size>} there (SdPrintProbe).
 *
 * <p><strong>4. A paused print is still a printing print, and this is what the Monitor tab's new
 * hide-when-idle rule rests on.</strong> The {@code pause} mode paused a print mid-file and asked
 * five times over seven seconds:
 *
 * <pre>
 * &gt;&gt; N30 M25*39     &lt;&lt; //action:notification Print Paused / //action:pause
 * &gt;&gt; N31 M27*36     &lt;&lt; SD printing byte 164/269
 * &gt;&gt; N33 M27*38     &lt;&lt; SD printing byte 164/269      (x5, position frozen)
 * &gt;&gt; N32 M27 C*68   &lt;&lt; Current file: CUR.GCO         (named throughout)
 * &gt;&gt; N41 M24*32     &lt;&lt; //action:resume
 * &gt;&gt; N42 M27*32     &lt;&lt; SD printing byte 250/269      (moving again)
 * </pre>
 *
 * So hiding the island when no {@code SdPrinting} has arrived does <em>not</em> hide Resume on a
 * paused print: the poll re-establishes it within one period of any page being opened.
 * {@code MockPrinter.sdPaused} is the correction this measurement forced - the mock used to model a
 * pause as idle, which would have let the rule ship broken.
 *
 * <p><strong>5. {@code (no file)} once nothing is open</strong>, and it can arrive <em>before</em>
 * plain {@code M27} stops saying {@code SD printing}: at the very end of a print one capture read
 * {@code SD printing byte 250/269} and then {@code Current file: (no file)} one round trip later. A
 * browser must therefore tolerate a live {@code SdPrinting} with no name beside it, which is why the
 * island's file detail is rendered conditionally rather than as part of the bar.
 *
 * <h2>Where the boundary of this class is</h2>
 * The island's own rendering - the thumbnail, the slicer summary, the ETA, and the match from a card
 * filename to a stored {@code GcodeFile} - happens in the browser, so no test here can reach it. What
 * this class proves is that everything the browser needs is reachable and correct at the two
 * boundaries {@code FarmIntegrationTest} allows: the blocks that reached the machine, and the events
 * and JSON that came back. The match itself is a pure function with its own unit test
 * ({@code storage.test.ts}) and the island is a component test ({@code PrinterMonitor.test.ts});
 * naming that split here rather than leaving it implied, because "the feature is tested" has meant
 * three different things in this repository and twice it meant nothing was on the wire.
 */
class PrintingFileIntegrationTest extends FarmIntegrationTest {

    /**
     * The command exists at all. {@code M27 C} is a block of its own, so it is visible in
     * {@link MockPrinter#commands()} separately from the plain {@code M27} the poll already sends -
     * which is the only reason this claim has an observable.
     */
    @Test
    void theHostAsksWhichFileIsPrinting() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("asked which file", printer);
        connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"BENCHY.GCO\"}").expectStatus().isOk();

        await(() -> "M27 C to reach a machine that is printing. Received " + printer.commands(),
                () -> printer.sent("M27 C"));
    }

    /**
     * <strong>The control, and the one test that decides the cadence.</strong> An idle machine's
     * {@code M27 C} answers {@code Current file: (no file)} forever - measured - so asking it is a
     * block and an event per machine every three seconds to learn nothing. A poll that sent both
     * forms unconditionally would be a one-line change and would pass every other test in this
     * class.
     *
     * <p>Deliberately asserted against a machine that <em>is</em> polled: a bare {@code M27} must
     * still be arriving, or this would pass on a poll that had stopped altogether.
     */
    @Test
    void anIdleMachineIsNotAskedWhichFileIsPrinting() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("idle, not asked", printer);
        connectAndSettle(id, printer);

        await(() -> "at least three polled M27s, so the poll is demonstrably running. Received "
                        + printer.commands(),
                () -> printer.commands().stream().filter("M27"::equals).count() >= 3);

        assertFalse(printer.sent("M27 C"),
                "nothing is printing, so there is no file to name: " + printer.commands());
    }

    /**
     * The round trip, which is the claim the three dead features in this repository's history did not
     * have: the name the firmware gave reaches a browser's stream, under the type string the island
     * switches on.
     */
    @Test
    void theBrowserIsToldTheNameOfTheFileBeingPrinted() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("named on the stream", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"BENCHY.GCO\"}").expectStatus().isOk();

        var current = events.await("SdCurrentFile");
        assertEquals("BENCHY.GCO", current.get("file"),
                "the event has to carry the card's own spelling, which is what a browser matches on");
    }

    /**
     * The matching rule's server-side half: the name on the wire is the short name the server
     * generated for this file and wrote down, and it is <em>not</em> the name the file was uploaded
     * under. A browser comparing a printing filename against {@code GcodeFile.name} alone would
     * therefore never match a file this very farm put on the card - which is the whole reason
     * {@code storage.ts} compares both.
     *
     * <p>The card name is read back from the server rather than written into the test: how a long
     * name is shortened is {@code SdUploader}'s business and is covered where it lives, so pinning
     * the exact spelling here would be asserting about the wrong layer.
     */
    @Test
    void theNameOnTheWireIsTheShortNameTheServerRemembered() {
        var printer = machine(MockPrinter.marlin());
        var id = register("printing a file it was sent", printer);
        var events = connectAndSettle(id, printer);

        var stored = upload(GcodeFixture.unsliced("printing-file-short-name")
                .named("averylongbenchyname.gcode"));
        var fileId = idOf(stored);
        // The long name is asked for deliberately: this machine reports no Cap:LFN_WRITE, so
        // SdUploader substitutes a DOS-8.3 name and remembers it, which is the case under test.
        command(id, "/sd/upload", "{\"fileId\":\"" + fileId
                + "\",\"name\":\"averylongbenchyname.gcode\",\"binary\":false,\"trim\":false}")
                .expectStatus().isOk();
        await(() -> "the transfer to finish. The stream carried " + events.types(),
                () -> {
                    var progress = events.payloadOf("SdUploadProgressed");
                    return progress != null && "DONE".equals(progress.get("state"));
                });

        var cardName = (String) storedFiles().stream()
                .filter(file -> fileId.toString().equals(file.get("id")))
                .findFirst().orElseThrow().get("shortName");
        assertNotNull(cardName, "the upload had to generate a short name - this machine reports no"
                + " Cap:LFN_WRITE, so the long name cannot have reached the card");
        assertFalse(cardName.equalsIgnoreCase("averylongbenchyname.gcode"),
                "the point of this test is that the two names differ; they do not: " + cardName);

        command(id, "/sd/print", "{\"name\":\"" + cardName + "\"}").expectStatus().isOk();

        var current = events.await("SdCurrentFile");
        assertEquals(cardName, current.get("file"),
                "the printing filename on the stream must be the short name the server remembered,"
                        + " or nothing in the browser can join the two");
    }

    /**
     * Fact 4 above, as the thing the Monitor tab's hide-when-idle rule depends on: a paused print
     * keeps answering {@code SD printing byte} with a frozen position, and keeps being named.
     *
     * <p>Three readings after the pause and not one. One would prove only that the reading taken
     * before {@code M25} was still in the stream; three with the same position prove the firmware is
     * still answering and that the file is held rather than finished.
     */
    @Test
    void aPausedPrintIsStillReportedAsPrintingAndStillNamed() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("paused but still printing", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"BENCHY.GCO\"}").expectStatus().isOk();
        events.await("SdPrinting");
        events.await("SdCurrentFile");

        command(id, "/sd/pause").expectStatus().isOk();
        await("M25 to reach the machine", () -> printer.sent("M25"));
        var before = events.allOf("SdPrinting").size();

        await(() -> "three more SdPrinting readings after the pause. Saw "
                        + events.allOf("SdPrinting").size() + ", had " + before + " before it",
                () -> events.allOf("SdPrinting").size() >= before + 3);

        var held = events.allOf("SdPrinting").subList(before, events.allOf("SdPrinting").size());
        var first = number(held.getFirst().get("position"));
        for (var reading : held) {
            assertEquals(first, number(reading.get("position")),
                    "a paused print's position must not move: " + held);
        }
        assertTrue(first > 0, "the print had got somewhere before it was paused: " + held);

        var current = events.payloadOf("SdCurrentFile");
        assertEquals("BENCHY.GCO", current.get("file"),
                "a paused print is still reading a file, and the island still has to name it");
    }

    /**
     * A dashboard opened while a print is already running is told which file at once, rather than
     * waiting for the next poll to land - {@code SdCurrentFile} is an {@code SdStatusRs}, so
     * {@code FarmEvents.currentStateOf}'s filter already carries it and
     * {@code SdCardControl.snapshot()} already holds it. Asserted rather than read off those two,
     * because "it is already covered by the family" is how a reply ends up in no snapshot at all.
     */
    @Test
    void aDashboardOpenedMidPrintIsToldWhichFileImmediately() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("caught up on by name", printer);
        var perPrinter = connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"BENCHY.GCO\"}").expectStatus().isOk();
        perPrinter.await("SdCurrentFile");

        var dashboard = watchTheFarm();

        var current = dashboard.await(id, "SdCurrentFile");
        assertEquals("BENCHY.GCO", current.get("file"));
    }

    /**
     * And it stops asking once the print is over - the other half of
     * {@link #anIdleMachineIsNotAskedWhichFileIsPrinting()}, which proves the gate is read before a
     * print; this proves it is read again after.
     *
     * <h2>Exactly one pass after the abort still asks, and that is correct</h2>
     * <strong>The claim this test makes is "it stops", not "it stopped at once", and the difference
     * is a measured property of the design rather than a tolerance.</strong> Written the obvious way
     * it failed, with {@code [M27, M27 C, M27]} on the wire after the abort, and the reason is that
     * the gate is {@code PrinterState.isSdPrinting()} - the last thing a <em>reply</em> said. An
     * {@code M524} answers a bare {@code ok} and changes nothing the host knows, so the card's status
     * is still {@code SdPrinting} until the <em>next</em> plain {@code M27} comes back
     * {@code Not SD printing}. That pass therefore asks both forms, its {@code M27 C} is answered
     * {@code Current file: (no file)} (measured - see the class doc), and every pass after it asks
     * only how far through.
     *
     * <p>It is the exact mirror of the one-period lag at the start that {@code SdStatusPoll}'s javadoc
     * records, it costs one block whose answer the browser already has an arm for, and following a
     * reply rather than a command is the property that makes the gate right for a print started from
     * the printer's own screen. So this waits for the wire to settle into two consecutive
     * ask-only-the-progress passes instead of forbidding the trailing one.
     *
     * <p>Two earlier shapes of this test were wrong and both are worth naming, because each passed or
     * failed for a reason that had nothing to do with the feature:
     *
     * <ul>
     *   <li>{@link #quiet()} plus {@code assertTrue(sent("M27"))}. §3.2's bounded pause is the right
     *       tool for a claim that something did not happen, but that second assertion is a
     *       <em>positive</em> and 750 ms cannot contain one on a three-second period - it failed with
     *       an empty log;</li>
     *   <li>waiting on {@code events.saw("SdNotPrinting")} before clearing the log. <strong>That is
     *       satisfied instantly by the opening handshake's own {@code M27}</strong>, which answers
     *       {@code Not SD printing} at connect long before any print - so it proved nothing about the
     *       abort and let the log be cleared while the host still believed a print was running.
     *       {@code saw} is "has ever", and this stream has. <em>The sibling
     *       {@code PrintStatusIntegrationTest.stoppingAPrintSendsM524AndTheBrowserIsToldItStopped} has
     *       the same shape and is currently satisfied the same way</em> - a separate finding, not
     *       fixed here.</li>
     * </ul>
     */
    @Test
    void theHostStopsAskingOnceThePrintIsOver() {
        var printer = machine(MockPrinter.marlin()).withFile("BENCHY.GCO", 1000);
        var id = register("stopped, so no longer asked", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/sd/print", "{\"name\":\"BENCHY.GCO\"}").expectStatus().isOk();
        events.await("SdCurrentFile");

        command(id, "/sd/stop").expectStatus().isOk();
        await("M524 to reach the machine", () -> printer.sent("M524"));
        printer.forget();

        // The tail and not a count: a pass appends [M27] or [M27, M27 C], so two consecutive bare
        // ones are two whole passes that did not ask - which becomes true once the gate has closed
        // and stays true. Bounded by the scheduler rather than by a pause.
        await(() -> "the wire to settle into two consecutive passes that ask only how far through,"
                        + " which is the gate having closed. Received " + printer.commands(),
                () -> {
                    var seen = printer.commands();
                    return seen.size() >= 2
                            && seen.subList(seen.size() - 2, seen.size()).equals(ASKED_PROGRESS_ONLY);
                });

        assertFalse(events.allOf("SdCurrentFile").isEmpty(),
                "the name must have reached the browser while the print was running, or the"
                        + " settling above would be true of a feature that never worked");
    }

    /** Two passes' worth of a poll that is no longer asking which file - see the test above. */
    private static final List<String> ASKED_PROGRESS_ONLY = List.of("M27", "M27");
}
