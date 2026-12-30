package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PID autotune - issue #178: the Calibration tab's second row, driven over HTTP.
 *
 * <p>{@code M303} measures a hotend's thermal loop and <strong>reports</strong> constants; it writes
 * nothing. An operator reviews the Kp/Ki/Kd it found and applies them as a separate, explicit action,
 * which is an {@code M301} and an {@code M500}. Marlin's own {@code U1} auto-apply flag is
 * deliberately never sent: the review is the feature, because a bad thermal loop is how a heater runs
 * away - the reasoning {@code SettingsTab.vue} recorded when it showed {@code M301} read-only and
 * deferred this.
 *
 * <p><strong>Hotend only, permanently.</strong> The bed is deferred as issue #180 with its captures:
 * {@code M303 E-1} answers {@code PID Autotune failed! Bad heater id}, {@code M304} answers
 * {@code echo:Unknown command:}, and {@code M503}'s dump has no bed PID section at all. Chamber PID
 * ({@code M309}) was never in scope and {@code E-2} draws the same refusal.
 *
 * <p>Like {@link BedCornerLevelingIntegrationTest} and {@link MotionControlIntegrationTest}, every
 * test here asserts an <strong>exact list</strong> on {@link MockPrinter#commands()} rather than a
 * prefix. The bugs this feature is exposed to are about what is missing or extra - an {@code M500}
 * that never followed its {@code M301}, an {@code M301} sent without an operator asking - and a
 * prefix check sees neither.
 *
 * <p>The two configurations §5 of #43 asks for are {@code marlin()} and {@code legacyOk()}: the
 * latter's bare {@code ok} never widens the send window past one block, which is where a long reply
 * burst is most likely to be truncated.
 *
 * <h2>What was measured</h2>
 *
 * <p>By {@code PidAutotuneProbe} against MarlinSim {@code Marlin bugfix-2.1.x (Nov 18 2026
 * 11:55:10)} on {@code localhost:8099}, 2026-11-30. That probe's class javadoc holds the full runs;
 * these are the four facts the tests below rest on.
 *
 * <p><strong>1. A completed autotune reports constants and stores nothing.</strong> {@code M503}'s
 * {@code echo:  M301 P22.20 I1.08 D114.00} was byte-identical before and after a finished
 * {@code M303 E0 C3 S200}. That is the control for the whole review-then-apply design, and it is
 * {@link #anAutotuneReportsConstantsAndStoresNothing()}.
 *
 * <p><strong>2. The cycle line for cycles 1 and 2 has an {@code //action:notification} glued to it
 * with no newline:</strong>
 *
 * <pre>
 *  bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3
 *  bias: 22 d: 22 min: 199.63 max: 200.56//action:notification PID Cycles 2/3
 *  bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08
 *  Classic PID
 *  Kp: 33.28 Ki: 10.95 Kd: 25.29
 * </pre>
 *
 * <p>One line, not two - so a decoder reading {@code max} to end-of-line gets
 * {@code 209.37//action:notification}. {@link MockPrinter} reproduces the glue exactly, and
 * {@link #theGluedCycleLineReachesTheBrowserWithItsMaximumIntact()} is the only test in the farm
 * that proves it survives the whole stack rather than just the decoder's own unit test.
 *
 * <p><strong>3. A run cannot be interrupted.</strong> {@code M108} and {@code M104 S0} were each
 * written into a live run and neither aborted it; both were queued and answered after it ended. The
 * browser therefore offers no Cancel, and the host must not accept a second run while one is going -
 * {@link #aSecondRunIsRefusedWhileOneIsStillGoing()}.
 *
 * <p><strong>4. {@code Bad heater id} is what a heater this machine does not have answers</strong> -
 * measured identically for {@code E-1}, {@code E-2} and {@code E5}. The host refuses such an index
 * itself rather than spending a round trip to be told, which is
 * {@link #aHeaterTheMachineDoesNotHaveNeverReachesTheWire()}.
 */
class PidAutotuneIntegrationTest extends FarmIntegrationTest {

    /** Three cycles at 200 C - the run the probe captured end to end. */
    private static final String RUN_3 = "{\"heater\":0,\"target\":200,\"cycles\":3}";

    private static final String M303_3 = "M303 E0 C3 S200";

    /** The constants that run reported, and what Apply therefore sends. */
    private static final String APPLY =
            "{\"kp\":33.28,\"ki\":10.95,\"kd\":25.29}";

    private static final List<String> APPLY_WIRE =
            List.of("M301 E0 P33.28 I10.95 D25.29", "M500");

    /** MarlinSim's factory hotend PID, which a measurement must not quietly replace. */
    private static final String FACTORY_PID = "M301 P22.20 I1.08 D114.00";

    // ----------------------------------------------------------------- starting a run

    /**
     * One POST is one {@code M303}, and nothing else.
     *
     * <p>The exact list is the assertion because the failure this guards is an extra command: an
     * implementation that helpfully preheated first, or that sent its own {@code M503} behind the
     * run, would drive a heater nobody asked it to.
     */
    @Test
    void startingARunPutsOneM303OnTheWire() {
        var printer = machine(MockPrinter.marlin());
        var id = register("autotune", printer);
        connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();

        awaitCommand(printer, M303_3);
        assertEquals(List.of(M303_3), withoutSdStatusPoll(printer),
                "a run is one M303 - nothing may preheat, poll or read settings alongside it");
    }

    /**
     * The cycle count and the target are the operator's, not the host's.
     *
     * <p>Marlin's own default is 5 cycles and the browser exposes it rather than hardcoding it, so a
     * request asking for something else has to arrive on the wire as asked. A host that clamped or
     * substituted either would make the input a decoration.
     */
    @Test
    void theOperatorsCycleCountAndTargetAreWhatIsSent() {
        var printer = machine(MockPrinter.marlin());
        var id = register("operator figures", printer);
        connectAndSettle(id, printer);

        command(id, "/pid/autotune", "{\"heater\":0,\"target\":240,\"cycles\":8}")
                .expectStatus().isOk();

        awaitCommand(printer, "M303 E0 C8 S240");
        assertEquals(List.of("M303 E0 C8 S240"), withoutSdStatusPoll(printer),
                "8 cycles at 240 C is what was asked for, so it is what the machine must receive");
    }

    // ----------------------------------------------------------------- the reply family

    /**
     * The whole measured reply family reaches the browser, in order, under the names it switches on.
     *
     * <p>This is the test that would have caught all three features this repository shipped dead:
     * each was complete at both ends with a reply nothing carried. The order matters as much as the
     * presence - a {@code PidTuneFinished} ahead of its {@code PidTuneResult} would enable Apply with
     * nothing to apply.
     */
    @Test
    void theWholeReplyFamilyReachesTheBrowserInOrder() {
        var printer = machine(MockPrinter.marlin());
        var id = register("replies", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();

        events.await("PidTuneFinished");

        var family = events.types().stream()
                .filter(type -> type.startsWith("PidTune"))
                .toList();
        assertEquals(
                List.of("PidTuneStarted", "PidTuneCycle", "PidTuneCycle", "PidTuneCycle",
                        "PidTuneResult", "PidTuneFinished"),
                family,
                "a three-cycle run is one start, three cycles, the constants and the completion"
                        + " notice - in that order. Saw: " + events.types());
    }

    /**
     * The constants arrive complete on one event, and they are the ones the machine reported.
     *
     * <p>{@code PidTuneResult} carries all three numbers because the firmware writes all three on one
     * line, so there is no partial result to represent and Apply can never fire on half a
     * measurement. The {@code #define DEFAULT_KP} lines behind it are deliberately not decoded -
     * they repeat these same numbers, measured identical in both probe runs.
     */
    @Test
    void theResultCarriesTheConstantsTheMachineReported() {
        var printer = machine(MockPrinter.marlin());
        var id = register("constants", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();

        var result = events.await("PidTuneResult");
        assertEquals(MockPrinter.AUTOTUNE_KP, String.valueOf(result.get("kp")), "Kp");
        assertEquals(MockPrinter.AUTOTUNE_KI, String.valueOf(result.get("ki")), "Ki");
        assertEquals(MockPrinter.AUTOTUNE_KD, String.valueOf(result.get("kd")), "Kd");
    }

    /**
     * The glued line, end to end - measured fact 2 in this class's doc.
     *
     * <p>{@code max: 209.37//action:notification PID Cycles 1/3} is one line on the wire. A decoder
     * that read the number to end-of-line would put {@code 209.37//action:notification} on the
     * stream, or drop the cycle entirely; either way the browser's progress count is wrong. The two
     * glued cycles carry different maxima on purpose, so a host that dropped one of them cannot pass.
     */
    @Test
    void theGluedCycleLineReachesTheBrowserWithItsMaximumIntact() {
        var printer = machine(MockPrinter.marlin());
        var id = register("glued", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        events.await("PidTuneFinished");

        var cycles = events.allOf("PidTuneCycle");
        assertEquals(3, cycles.size(), "three cycles were asked for and three were reported");

        assertEquals("209.37", String.valueOf(cycles.get(0).get("max")),
                "the first cycle's maximum is glued to a notification and must survive it whole");
        assertEquals("200.56", String.valueOf(cycles.get(1).get("max")),
                "and the second's, which differs - so neither is the other misread");

        for (var cycle : cycles) {
            assertFalse(String.valueOf(cycle.get("max")).contains("action"),
                    "the glued notification leaked into a number: " + cycle);
        }

        // The cycle counter is only present on the glued form; the later cycles carry Ku/Tu instead,
        // which is why the browser counts events rather than trusting these.
        assertEquals("1", String.valueOf(cycles.get(0).get("cycle")), "cycle 1 of the glued tail");
        assertEquals("3", String.valueOf(cycles.get(0).get("of")), "of 3, from the same tail");
        // The third cycle is the unglued form: Ku and Tu present, no counter to read.
        assertNotNull(cycles.get(2).get("ku"),
                "from the third cycle on the firmware adds Ku and Tu - measured on the C10 run");
        assertNull(cycles.get(2).get("cycle"),
                "the unglued form carries no counter, which is why the browser counts events");
    }

    // ----------------------------------------------------------------- the control: no auto-apply

    /**
     * Measured fact 1: a finished run leaves the machine's stored constants exactly as they were.
     *
     * <p>The whole review-then-apply design rests on this. If an implementation ever set
     * {@code M303}'s {@code U1} flag, or sent an {@code M301} of its own behind the run, this is what
     * would catch it - and it is asserted on the machine's own live memory rather than on the command
     * log, so a command spelled differently would not slip past.
     */
    @Test
    void anAutotuneReportsConstantsAndStoresNothing() {
        var printer = machine(MockPrinter.marlin());
        var id = register("no auto apply", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        events.await("PidTuneFinished");

        assertEquals(FACTORY_PID, printer.setting("M301"),
                "a measurement is not a change: the stored PID must be untouched until an operator"
                        + " applies it");
        assertEquals(List.of(M303_3), withoutSdStatusPoll(printer),
                "and no M301 may follow a run on its own");
    }

    // ----------------------------------------------------------------- applying

    /**
     * Apply is an {@code M301} and an {@code M500}, in that order and adjacent.
     *
     * <p>They are one request for the reason {@code MoveToBedCorner} records: the runtime applies a
     * list as one task, so nothing can land between them. Without the {@code M500} the constants are
     * lost on the next power cycle - which is the quietest possible failure, since the machine prints
     * correctly until it is switched off.
     *
     * <p><strong>A run has to come first, and that is not ceremony.</strong> The first version of
     * this test applied with no measurement behind it and failed - the server refused, exactly as
     * {@link #applyingWithoutAMeasurementSendsNothing()} requires it to, and the two tests
     * contradicted each other. The gate is the point: a thermal loop may only be written from a
     * measurement this session actually took.
     */
    @Test
    void applyingWritesTheConstantsAndSavesThem() {
        var printer = machine(MockPrinter.marlin());
        var id = register("apply", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        events.await("PidTuneFinished");
        printer.forget();

        command(id, "/pid/apply", APPLY).expectStatus().isOk();

        awaitCommand(printer, "M500");
        assertEquals(APPLY_WIRE, withoutSdStatusPoll(printer),
                "the constants then the save, adjacent - an M500 that never ran loses them at the"
                        + " next power cycle");

        assertEquals("M301 P33.28 I10.95 D25.29", printer.setting("M301"),
                "live memory holds what was applied - note the firmware's report drops the E word");
        assertEquals("M301 P33.28 I10.95 D25.29", printer.stored("M301"),
                "and the M500 put the same line in the EEPROM, which is what survives a power cycle");
    }

    /**
     * A run and then an apply is the whole conversation a tuning session has with a machine.
     *
     * <p>Asserted as one exact list because this is the feature's happy path end to end, and because
     * it is where an extra read-back or a second save would show up.
     */
    @Test
    void aRunThenAnApplyIsTheWholeConversation() {
        var printer = machine(MockPrinter.marlin());
        var id = register("whole session", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        events.await("PidTuneFinished");
        command(id, "/pid/apply", APPLY).expectStatus().isOk();
        awaitCommand(printer, "M500");

        var expected = new java.util.ArrayList<String>();
        expected.add(M303_3);
        expected.addAll(APPLY_WIRE);
        assertEquals(expected, withoutSdStatusPoll(printer),
                "measure, then write, then save - and nothing else");
    }

    // ----------------------------------------------------------------- refusals

    /**
     * Measured fact 4: an index this machine does not have is refused by the host, not by the wire.
     *
     * <p>{@code E-1} is Marlin's bed and {@code E-2} its chamber, and on this firmware both answer
     * {@code PID Autotune failed! Bad heater id} (issue #180). Sending one anyway would spend a round
     * trip to be told something the host already knows from {@code EXTRUDER_COUNT}, and on a machine
     * that <em>does</em> have a bed PID it would start a bed autotune this feature has never measured.
     * So nothing leaves.
     */
    @Test
    void aHeaterTheMachineDoesNotHaveNeverReachesTheWire() {
        var printer = machine(MockPrinter.marlin());
        var id = register("bad heater", printer);
        connectAndSettle(id, printer);

        command(id, "/pid/autotune", "{\"heater\":-1,\"target\":60,\"cycles\":3}")
                .expectStatus().isBadRequest();
        command(id, "/pid/autotune", "{\"heater\":5,\"target\":200,\"cycles\":3}")
                .expectStatus().isBadRequest();

        // Bounded, because the claim is a negative.
        quiet();
        assertTrue(withoutSdStatusPoll(printer).isEmpty(),
                "this machine reports EXTRUDER_COUNT:1, so neither the bed nor a sixth hotend is a"
                        + " heater it can tune: " + printer.commands());
    }

    /**
     * A refusal from the firmware reaches the browser with its reason verbatim.
     *
     * <p>{@code timeout} is lowercase where {@code Temperature too high} and {@code Bad heater id}
     * are capitalised - all three measured. That is why the reason is carried as a string and not an
     * enum, and asserting the lowercase one is what proves it: an implementation that normalised the
     * text, or mapped it through a fixed set, would fail here and nowhere else.
     */
    @Test
    void aRefusalReachesTheBrowserWithItsReasonVerbatim() {
        var printer = machine(MockPrinter.marlin()).refuseAutotune("timeout");
        var id = register("refused", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();

        var failure = events.await("PidTuneFailed");
        assertEquals("timeout", failure.get("reason"),
                "the firmware's own wording, lowercase included - not a normalised or mapped one");
        assertFalse(events.saw("PidTuneResult"),
                "a refused run measured nothing, so there must be nothing for Apply to offer");
        assertEquals(FACTORY_PID, printer.setting("M301"),
                "and a refused run certainly changes nothing");
    }

    /**
     * Measured fact 3: a second run is refused while one is still going.
     *
     * <p>A run cannot be interrupted, and a second {@code M303} queued behind the first would start
     * the moment it ended - minutes later, unasked, on a machine nobody is watching. The mock holds
     * its reply so the first run is genuinely still outstanding, which is the only state this can be
     * tested in.
     */
    @Test
    void aSecondRunIsRefusedWhileOneIsStillGoing() {
        var printer = machine(MockPrinter.marlin()).holdRepliesFrom("M303");
        var id = register("one at a time", printer);
        connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        awaitCommand(printer, M303_3);

        command(id, "/pid/autotune", RUN_3).expectStatus().isEqualTo(409);

        quiet();
        assertEquals(List.of(M303_3), withoutSdStatusPoll(printer),
                "the first run is still outstanding, so the second must not have been sent: "
                        + printer.commands());

        printer.answerFreely();
    }

    /**
     * Applying with no result to apply sends nothing.
     *
     * <p>The browser disables Apply until a run has finished and again once it has been used, but the
     * server is the authority on what a user may do - a stale or fabricated POST must not write a
     * thermal loop. Nothing in this test ever ran an autotune.
     */
    @Test
    void applyingWithoutAMeasurementSendsNothing() {
        var printer = machine(MockPrinter.marlin());
        var id = register("no result", printer);
        connectAndSettle(id, printer);

        command(id, "/pid/apply", APPLY).expectStatus().isEqualTo(409);

        quiet();
        assertTrue(withoutSdStatusPoll(printer).isEmpty(),
                "no autotune has run on this machine, so there are no constants to write: "
                        + printer.commands());
        assertEquals(FACTORY_PID, printer.setting("M301"), "and the stored PID is untouched");
    }

    /**
     * Worth stating for this feature specifically: a leaked {@code M303} drives a heater for minutes
     * on a machine the farm has no link to, and a leaked {@code M301} rewrites a thermal loop. The
     * refusal is {@code PrinterState.onCommand}'s connection gate; what is observable is that no
     * socket was opened at all.
     */
    @Test
    void anUnconnectedMachineIsNotAutotuned() {
        var printer = machine(MockPrinter.marlin());
        var id = register("not dialled", printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isEqualTo(409);
        command(id, "/pid/apply", APPLY).expectStatus().isEqualTo(409);

        quiet();
        assertEquals(0, printer.sessions(),
                "asking for an autotune must not be what connects a machine");
        assertTrue(printer.commands().isEmpty(),
                "nothing may reach a machine the farm has no link to: " + printer.commands());
    }

    // ----------------------------------------------------------------- the second configuration

    /**
     * Over {@code legacyOk()}: a firmware with no buffer counts holds the host to one outstanding
     * block, and the reply burst is long - a start, three cycles, the constants and two notices.
     * This is where a truncated burst is most plausible, which is what §5 asks a second configuration
     * for.
     */
    @Test
    void theReplyBurstSurvivesAFirmwareWithNoBufferCounts() {
        var printer = machine(MockPrinter.legacyOk());
        var id = register("legacy autotune", printer);
        var events = connectAndSettle(id, printer);

        command(id, "/pid/autotune", RUN_3).expectStatus().isOk();
        events.await("PidTuneFinished");

        assertEquals(3, events.allOf("PidTuneCycle").size(),
                "one outstanding block at a time must not cost a cycle: " + events.types());
        assertNotNull(events.payloadOf("PidTuneResult"), "nor the constants");
        assertEquals(List.of(M303_3), withoutSdStatusPoll(printer));
    }

    // ----------------------------------------------------------------- the tab's gate

    /**
     * The Calibration tab no longer needs a declared bed, because this row does not use one.
     *
     * <p>#175 gated the whole {@code #more} pane on {@code printer.spec.bedVolume() != null}, which
     * was right when its only row computed bed corners. PID autotune has nothing to do with a bed, so
     * the gate moved into the Level Bed Corners row - which already had the branch for it. The
     * opposite assertion in {@link BedCornerLevelingIntegrationTest} changed in the same commit, and
     * it changed because the tab's scope changed, not because it was wrong.
     */
    @Test
    void theCalibrationIslandMountsWithoutADeclaredBed() {
        var withoutBed = machine(MockPrinter.marlin());
        var undeclared = register("no bed", withoutBed);

        assertTrue(page(undeclared).contains("data-p3d=\"calibration-tab\""),
                "a machine with no declared bed can still have its hotend PID tuned, so the tab"
                        + " must mount - the bed-size gate belongs to the corner row alone");
    }

    // ----------------------------------------------------------------- helpers

    /** The monitor page as a browser receives it, for the one assertion that is about rendering. */
    private String page(java.util.UUID id) {
        var body = farm.get().uri("/printers/{id}", id).exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        assertNotNull(body, "the monitor page rendered nothing for " + id);
        return body;
    }

    /**
     * Waits for one command to arrive, so the exact-list assertion behind it is not racing the
     * write - {@link BedCornerLevelingIntegrationTest}'s helper and its reasoning.
     */
    private static void awaitCommand(MockPrinter printer, String expected) {
        await(() -> "the machine to receive " + expected + ". It received " + printer.commands(),
                () -> printer.sent(expected));
    }
}
