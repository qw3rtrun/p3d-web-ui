package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.api.msg.ConnectionStateChanged;
import org.qw3rtrun.p3d.api.msg.SessionStarted;
import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.marlin.command.SaveSettings;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendPID;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneCycle;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFailed;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFinished;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneResult;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneRs;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneStarted;
import org.qw3rtrun.p3d.g.marlin.event.SdPrinting;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.g.protocol.SimpleBusyRs;
import org.qw3rtrun.p3d.terminal.GSender;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertAccepted;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertRefused;

/**
 * What the Calibration tab's PID autotune row puts on the wire, and what {@code M303}'s answers
 * reach. Issue #178.
 *
 * <p><strong>Both halves are asserted as the observable, never as a call</strong> - the bytes the
 * aggregate wrote, and the event a subscriber got. That is the lesson of the three features this
 * layer shipped dead: each was complete at both ends, each returned 200, and each was tested only on
 * the side that did not drop the message. {@code PrinterCommandTranslationTest} in
 * {@code :frontend:web-ui} proves the other half (a body becomes the right {@link GRq} list) and
 * neither module can test the join, since {@code :frontend:web-ui} does not depend on
 * {@code :backend:core} by design.
 *
 * <p>Every refusal here rests on a measurement by {@code PidAutotuneProbe} against MarlinSim
 * {@code Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)} on 2026-11-30, and each test names the one it
 * rests on. The fixtures are that capture's own lines as {@code :gcode} decodes them.
 */
class PrinterStatePidAutotuneTest {

    private final List<String> sent = new ArrayList<>();
    private final List<Object> emitted = new ArrayList<>();

    // what the aggregate answered for each command wire() handed it, in order (#226).
    private final List<ControlOutcome> decided = new ArrayList<>();

    /** A method reference, not a lambda - {@link GSender} has two single-argument constructors. */
    private void capture(String gcode) {
        sent.add(gcode);
    }

    /**
     * A machine that has acknowledged a block, so {@code busyWith()} answers null.
     *
     * <p>The acknowledgement is not scenery: a freshly-{@code ONLINE} machine is one whose firmware
     * has taken nothing this session, which {@code busyWith()} reports and
     * {@link #anAutotuneIsRefusedOnAMachineThatHasNotAcknowledgedAnything()} covers on its own.
     */
    private PrinterState idle() {
        return idle(MachineProfile.unknown());
    }

    private PrinterState idle(MachineProfile profile) {
        PrinterState printer = new PrinterState(UUID.randomUUID(), profile);
        printer.setEmitter(emitted::add);
        printer.onOnline(new GSender(this::capture));
        printer.onEvent(new BlockAcknowledged(1, 0));
        sent.clear();
        emitted.clear();
        return printer;
    }

    /** What the aggregate wrote, given the commands {@code PrinterControl.send} handed it. */
    private List<String> wire(PrinterState printer, GRq<?>... commands) {
        sent.clear();
        decided.clear();
        for (var command : commands) {
            decided.add(printer.onCommand(command));
        }
        return List.copyOf(sent);
    }

    /** What reached a subscriber, which for a browser means the per-printer SSE stream. */
    private List<Object> published() {
        return emitted.stream()
                .filter(e -> !(e instanceof ConnectionStateChanged) && !(e instanceof SessionStarted))
                .toList();
    }

    /** A machine with two hotends, so a second tool index is a legal one. */
    private static MachineProfile dualExtruder() {
        return new MachineProfile(Map.of("EXTRUDER_COUNT", "2"), Map.of(), LocalDateTime.now());
    }

    private static final PidTuneResult FINAL = new PidTuneResult(
            new BigDecimal("33.28"), new BigDecimal("10.95"), new BigDecimal("25.29"));

    private static final PidTuneFinished FINISHED = new PidTuneFinished(
            "Put the last Kp, Ki and Kd constants from below into Configuration.h");

    /** {@code M301 E0 P33.28 I10.95 D25.29} as the apply path builds it. */
    private static SetHotendPID apply() {
        return new SetHotendPID(0, FINAL.getKp(), FINAL.getKi(), FINAL.getKd(), null, null, null);
    }

    /** Runs a complete three-cycle autotune on {@code printer}, exactly as the capture did. */
    private void runToCompletion(PrinterState printer) {
        printer.onCommand(new PIDAutotune(0, 3, new BigDecimal("200"), null, false));
        printer.onEvent(PidTuneStarted.INSTANCE);
        printer.onEvent(new PidTuneCycle(23, 23, new BigDecimal("199.69"), new BigDecimal("209.37"),
                null, null, 1, 3));
        printer.onEvent(new PidTuneCycle(22, 22, new BigDecimal("199.55"), new BigDecimal("200.56"),
                new BigDecimal("55.46"), new BigDecimal("6.08"), null, null));
        printer.onEvent(FINAL);
        printer.onEvent(FINISHED);
    }

    // --------------------------------------------------------------------- starting a run

    /**
     * One command, and the exact bytes of the capture. The target travels as the operator asked for
     * it: a host that clamped or substituted either figure would make the browser's inputs a
     * decoration.
     */
    @Test
    void anAutotuneIsSentAsOneM303() {
        assertEquals(List.of("M303 E0 C3 S200"),
                wire(idle(), new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
        assertAccepted(decided.getFirst());
    }

    /** No {@code C} word is Marlin's own default of five, and must not become {@code C0}. */
    @Test
    void anAutotuneWithNoCycleCountLeavesTheCWordOut() {
        var lines = wire(idle(), new PIDAutotune(0, null, new BigDecimal("210"), null, false));

        assertEquals(List.of("M303 E0 S210"), lines);
        assertFalse(lines.getFirst().contains("C"), () -> "a cycle count nobody asked for: " + lines);
    }

    /** A second hotend is a legal index on a machine that reported two, and nothing substitutes it. */
    @Test
    void aSecondHotendIsTunedOnAMachineThatHasOne() {
        assertEquals(List.of("M303 E1 C5 S240"),
                wire(idle(dualExtruder()),
                        new PIDAutotune(1, 5, new BigDecimal("240"), null, false)));
    }

    // --------------------------------------------------------------------------- refusals

    /**
     * Measured: {@code M303 E-1} (Marlin's bed), {@code E-2} (its chamber) and {@code E5} all answer
     * {@code PID Autotune failed! Bad heater id}, identically and in 4-7 ms. The host refuses the
     * index itself rather than spending a round trip to be told something {@code EXTRUDER_COUNT}
     * already says - and on a machine that <em>does</em> have {@code PIDTEMPBED}, an {@code E-1}
     * would start a bed autotune nothing here has measured. The bed is issue #180.
     */
    @Test
    void aHeaterTheMachineDoesNotHaveIsRefused() {
        var printer = idle();

        assertEquals(List.of(), wire(printer,
                        new PIDAutotune(-1, 3, new BigDecimal("60"), null, false)),
                "E-1 is the bed: PID Autotune failed! Bad heater id, measured");
        assertRefused(Refusal.MALFORMED, decided.getFirst());
        assertEquals(List.of(), wire(printer,
                        new PIDAutotune(-2, 3, new BigDecimal("50"), null, false)),
                "E-2 is the chamber, same wording");
        assertRefused(Refusal.MALFORMED, decided.getFirst());
        assertEquals(List.of(), wire(printer,
                        new PIDAutotune(5, 3, new BigDecimal("200"), null, false)),
                "and a sixth hotend on a single-extruder machine");
        assertRefused(Refusal.MALFORMED, decided.getFirst());
        assertNull(printer.busyWith(), "none of that left the machine marked busy");
    }

    /** A refused index must not record a run either, or the next good request would be refused too. */
    @Test
    void aRefusedHeaterIndexDoesNotStartARun() {
        var printer = idle();
        wire(printer, new PIDAutotune(-1, 3, new BigDecimal("60"), null, false));

        assertFalse(printer.isAutotuning(), "nothing was sent, so nothing is running");
        assertEquals(List.of("M303 E0 C3 S200"),
                wire(printer, new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
    }

    /**
     * Measured: a run cannot be interrupted. {@code M108} and {@code M104 S0} were each written into
     * a live {@code C10} run and neither aborted it - both were queued and acknowledged within 5 ms
     * of the run's own {@code ok}, 66 s and 81 s later. So a second {@code M303} would not replace
     * the first; it would start minutes later, unasked, on a machine nobody is watching.
     */
    @Test
    void aSecondRunIsRefusedWhileOneIsStillGoing() {
        var printer = idle();
        wire(printer, new PIDAutotune(0, 3, new BigDecimal("200"), null, false));

        assertEquals(List.of(), wire(printer,
                        new PIDAutotune(0, 10, new BigDecimal("200"), null, false)),
                "the first run is still outstanding");
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
        assertTrue(printer.isAutotuning());
    }

    /** And accepted again once the run has ended, so one run does not close the feature for the session. */
    @Test
    void aRunIsAcceptedOnceTheLastOneHasFinished() {
        var printer = idle();
        runToCompletion(printer);

        assertEquals(List.of("M303 E0 C10 S200"),
                wire(printer, new PIDAutotune(0, 10, new BigDecimal("200"), null, false)));
    }

    /** Including after a refusal - {@code timeout}, {@code Temperature too high}, all three measured. */
    @Test
    void aRunIsAcceptedOnceTheLastOneHasFailed() {
        var printer = idle();
        wire(printer, new PIDAutotune(0, 5, new BigDecimal("200"), null, false));
        printer.onEvent(new PidTuneFailed("timeout"));

        assertEquals(List.of("M303 E0 C3 S200"),
                wire(printer, new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
    }

    /**
     * {@code busyWith()}, the same question a card write asks and deliberately not a second one: a
     * run holds the send window for its whole duration - 58,839 ms for three cycles and 95,740 ms for
     * ten on the simulator, minutes per cycle on hardware - so starting one on a machine that is
     * printing would stall the print for exactly that long.
     */
    @Test
    void anAutotuneIsRefusedOnAMachineThatIsPrintingFromItsCard() {
        var printer = idle();
        printer.onEvent(new SdPrinting(1_200_000L, 2_847_561L));

        assertEquals(List.of(), wire(printer,
                new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
        assertFalse(printer.isAutotuning());
    }

    /** The same gate, through the firmware's own {@code busy:} notice. */
    @Test
    void anAutotuneIsRefusedOnAMachineWhoseFirmwareSaysItIsBusy() {
        var printer = idle();
        printer.onEvent(new SimpleBusyRs("processing"));

        assertEquals(List.of(), wire(printer,
                new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /**
     * {@code ONLINE} is a socket; {@code IDLE} is a firmware that took something this host sent. A
     * run started into a session whose outbound half has never been proved would hold the wire for
     * minutes without ever reaching the machine - the same reason an exclusive card transfer is
     * refused there.
     */
    @Test
    void anAutotuneIsRefusedOnAMachineThatHasNotAcknowledgedAnything() {
        PrinterState printer = new PrinterState(UUID.randomUUID());
        printer.setEmitter(emitted::add);
        printer.onOnline(new GSender(this::capture));

        assertEquals(List.of(), wire(printer,
                new PIDAutotune(0, 3, new BigDecimal("200"), null, false)));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /**
     * {@code U1} is Marlin's "apply what you measure" flag and must never leave this farm: the review
     * <em>is</em> the feature, because a thermal loop written without anybody looking at it is how a
     * heater runs away. Refused rather than silently cleared, so a caller that asked for it learns -
     * and refused for either spelling of the flag, since the encoder writes {@code U1} for true and
     * {@code U0} for false and only one of them means anything.
     */
    @Test
    void anAutotuneCarryingTheAutoApplyFlagIsRefused() {
        var printer = idle();

        var lines = wire(printer, new PIDAutotune(0, 3, new BigDecimal("200"), true, false));

        assertEquals(List.of(), lines, "U1 must not reach a machine under any circumstances");
        assertRefused(Refusal.MALFORMED, decided.getFirst());
        assertFalse(printer.isAutotuning(), "and the refusal records no run");
    }

    /** An explicit {@code U0} is the flag asked for and declined, which is the same request. */
    @Test
    void anAutotuneCarryingAnExplicitlyFalseFlagIsSentWithoutIt() {
        assertEquals(List.of("M303 E0 C3 S200 U0"),
                wire(idle(), new PIDAutotune(0, 3, new BigDecimal("200"), false, false)),
                "U0 is 'do not apply', which is this farm's own position - it goes out as asked");
    }

    // ------------------------------------------------------------------- every reply arrives

    /**
     * The whole family reaches a subscriber, in order and unchanged. This is the test that would have
     * caught all three of this layer's dead features, and the one that matters most for a reply this
     * slow: a run says nothing for its first 40 s and then reports for another 19, so a swallowed
     * reply is a page watching a blank panel for a minute with no way to tell that from a machine
     * that never started.
     */
    @Test
    void everyMemberOfTheFamilyReachesASubscriber() {
        var printer = idle();
        var cycle = new PidTuneCycle(23, 23, new BigDecimal("199.69"), new BigDecimal("209.37"),
                null, null, 1, 3);
        var failure = new PidTuneFailed("timeout");

        printer.onEvent(PidTuneStarted.INSTANCE);
        printer.onEvent(cycle);
        printer.onEvent(FINAL);
        printer.onEvent(FINISHED);
        printer.onEvent(failure);

        assertEquals(List.of(PidTuneStarted.INSTANCE, cycle, FINAL, FINISHED, failure), published(),
                "the start, the cycles, the constants and however it ended - all five, in order");
    }

    /**
     * Every converging result reaches the browser, not only the last. A measured {@code C10} run
     * emitted eight, {@code Kp} falling 44.56, 40.03, 36.34, 33.28 and then steady; a page showing
     * the latest is showing the run converging, which is the only progress readout this feature has.
     */
    @Test
    void everyConvergingResultIsRepublished() {
        var printer = idle();
        var first = new PidTuneResult(new BigDecimal("44.56"), new BigDecimal("14.12"),
                new BigDecimal("35.14"));

        printer.onEvent(first);
        printer.onEvent(FINAL);

        assertEquals(List.of(first, FINAL), published());
    }

    /** A reply the aggregate folds in is still a reply; nothing here answers one on the wire. */
    @Test
    void anAutotuneReplyPutsNothingOnTheWire() {
        var printer = idle();
        runToCompletion(printer);

        assertEquals(List.of("M303 E0 C3 S200"), sent,
                "the run, and nothing the host sent behind it - no M301, no M503, no preheat");
    }

    // ------------------------------------------------------------------------ the apply path

    /**
     * Measured fact 1 of the feature: a completed autotune stores nothing. {@code M503}'s
     * {@code echo:  M301 P22.20 I1.08 D114.00} was byte-identical before and after a finished run, so
     * the write is the operator's own action and the aggregate's job is to let it through exactly
     * once.
     */
    @Test
    void theConstantsAreWrittenAndSavedOnceARunHasFinished() {
        var printer = idle();
        runToCompletion(printer);

        assertEquals(List.of("M301 E0 P33.28 I10.95 D25.29", "M500"),
                wire(printer, apply(), new SaveSettings()),
                "the write then the save - without the M500 the constants die at the next power cycle");
        assertAccepted(decided.get(0));
        assertAccepted(decided.get(1));
    }

    /**
     * The server-side half of the browser's disabled Apply button. Nothing has run on this machine,
     * so there is nothing to write - and <strong>the {@code M500} behind the refused {@code M301}
     * goes with it</strong>, which is the part that needs saying: an {@code M500} alone stores
     * whatever happens to be live, which is not what anybody asked for.
     */
    @Test
    void applyingWithNoMeasurementSendsNothingAtAll() {
        assertEquals(List.of(), wire(idle(), apply(), new SaveSettings()),
                "no run has finished here, so neither half of the apply may go out");
        assertRefused(Refusal.WRONG_STATE, decided.get(0));
        assertRefused(Refusal.WRONG_STATE, decided.get(1));
    }

    /** A run that has not finished reports converging working values, which are not applicable. */
    @Test
    void applyingMidRunSendsNothing() {
        var printer = idle();
        printer.onCommand(new PIDAutotune(0, 10, new BigDecimal("200"), null, false));
        printer.onEvent(FINAL);

        assertEquals(List.of(), wire(printer, apply(), new SaveSettings()),
                "the run is still converging - 33.28 may yet be superseded");
    }

    /** And a failed one measured nothing at all, whatever it reported on the way. */
    @Test
    void applyingAfterAFailedRunSendsNothing() {
        var printer = idle();
        printer.onCommand(new PIDAutotune(0, 5, new BigDecimal("200"), null, false));
        printer.onEvent(FINAL);
        printer.onEvent(new PidTuneFailed("timeout"));

        assertEquals(List.of(), wire(printer, apply(), new SaveSettings()));
    }

    /** One measurement, one write: a stale tab or a replayed POST must not write a loop twice. */
    @Test
    void applyingTwiceFromOneMeasurementIsRefusedTheSecondTime() {
        var printer = idle();
        runToCompletion(printer);
        wire(printer, apply(), new SaveSettings());

        assertEquals(List.of(), wire(printer, apply(), new SaveSettings()),
                "the same constants must not be written again from the same run");
    }

    /**
     * The orphan-save carry is exactly one command wide. A refused {@code M301} suppresses the
     * {@code M500} immediately behind it in the same list, and nothing further - an unrelated Store
     * Settings posted afterwards is still sent, or {@code /store-settings} would be silently dead for
     * the rest of the session after one bad apply.
     */
    @Test
    void aRefusedApplyDoesNotSwallowALaterStoreSettings() {
        var printer = idle();
        wire(printer, apply(), new SaveSettings());

        assertEquals(List.of("M500"), wire(printer, new SaveSettings()),
                "a Store Settings of its own has nothing to do with the refused apply");
    }

    /** Nor does it swallow a command that is not an {@code M500} at all. */
    @Test
    void aRefusedApplyLeavesTheNextUnrelatedCommandAlone() {
        var printer = idle();

        assertEquals(List.of("M105", "M500"),
                wire(printer, apply(), new org.qw3rtrun.p3d.g.marlin.command
                        .ReportHotendTemperature(), new SaveSettings()),
                "the carry is consumed by whatever comes next, and only an M500 is refused by it");
    }

    // ------------------------------------------------------------------------- the snapshot

    /**
     * A page opened mid-run is told one is going. Without this a second browser tab, or a reload
     * during the 59-96 s a run takes, shows an idle panel for a machine whose wire is blocked - and
     * would offer a Start button whose request the server then refuses.
     */
    @Test
    void aSnapshotTakenMidRunSaysOneIsRunning() {
        var printer = idle();
        printer.onCommand(new PIDAutotune(0, 10, new BigDecimal("200"), null, false));

        assertTrue(printer.snapshot().contains(PidTuneStarted.INSTANCE),
                () -> "a late subscriber has to learn a run is under way: " + printer.snapshot());
    }

    /** And one taken afterwards is handed the constants and the notice that made them final. */
    @Test
    void aSnapshotTakenAfterARunCarriesItsConstants() {
        var printer = idle();
        runToCompletion(printer);

        var facts = printer.snapshot();
        assertTrue(facts.contains(FINAL), () -> "the constants: " + facts);
        assertTrue(facts.contains(FINISHED), () -> "and what made them applicable: " + facts);
        assertTrue(facts.indexOf(FINAL) < facts.indexOf(FINISHED),
                () -> "in the order a live stream carries them: " + facts);
    }

    /**
     * Nothing that merely <em>happened</em> is in the snapshot, and a refusal is the clearest case:
     * handing a late subscriber a {@code PidTuneFailed} would read as a run that had just failed.
     */
    @Test
    void aSnapshotCarriesNothingAboutARunThatFailed() {
        var printer = idle();
        printer.onCommand(new PIDAutotune(0, 5, new BigDecimal("200"), null, false));
        printer.onEvent(new PidTuneFailed("Temperature too high"));

        assertTrue(printer.snapshot().stream().noneMatch(PidTuneRs.class::isInstance),
                () -> "a failure is not a fact about the machine now: " + printer.snapshot());
    }

    /**
     * A new session forgets the measurement, and the {@code SessionStarted} {@code onOnline} emits is
     * what tells a subscriber that was already attached - the same contract every other control in
     * {@link PrinterState#snapshot()} holds (#94). A loop measured on the machine that was at this
     * address before a reflash, written to the one that is there now, is the worst outcome this
     * feature has available.
     */
    @Test
    void aReconnectForgetsWhatThePreviousSessionMeasured() {
        var printer = idle();
        runToCompletion(printer);

        printer.onOffline("connection reset");
        printer.onOnline(new GSender(this::capture));

        assertTrue(printer.snapshot().stream().noneMatch(PidTuneRs.class::isInstance),
                () -> "the previous session's measurement: " + printer.snapshot());
        printer.onEvent(new BlockAcknowledged(1, 0));
        assertEquals(List.of(), wire(printer, apply(), new SaveSettings()),
                "and it is not applicable to the machine that answered this session");
    }
}
