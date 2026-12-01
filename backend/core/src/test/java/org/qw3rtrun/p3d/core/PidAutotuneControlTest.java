package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneCycle;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFailed;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFinished;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneResult;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneStarted;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What is known about autotuning a hotend, and the one question the apply path asks of it.
 *
 * <p>The fixtures are the lines {@code PidAutotuneProbe} captured off MarlinSim on 2026-11-30, as the
 * replies {@code :gcode} decodes them into: a three-cycle run's two glued cycles and its
 * {@code Ku:}/{@code Tu:} one, the {@code Kp: 33.28 Ki: 10.95 Kd: 25.29} it arrived at, and the
 * completion notice that says in so many words that the last one is the one to apply.
 *
 * <p>The claim worth stating about this suite is that <strong>it is about applicability, not about
 * storage</strong>: nothing here holds a cycle, because a cycle is working figures a page shows and
 * forgets, and {@link PidAutotuneControl#applicable()} is the whole reason the rest is held at all.
 */
class PidAutotuneControlTest {

    private final PidAutotuneControl control = new PidAutotuneControl();

    /** The C10 run's first reported constants, before it converged. */
    private static final PidTuneResult EARLY = result("44.56", "14.12", "35.14");

    /** What the C3 run reported, and what the simulator's EEPROM ended up holding. */
    private static final PidTuneResult FINAL = result("33.28", "10.95", "25.29");

    private static final PidTuneFinished FINISHED = new PidTuneFinished(
            "Put the last Kp, Ki and Kd constants from below into Configuration.h");

    private static PidTuneResult result(String kp, String ki, String kd) {
        return new PidTuneResult(new BigDecimal(kp), new BigDecimal(ki), new BigDecimal(kd));
    }

    /** ` bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3`, decoded. */
    private static PidTuneCycle glued() {
        return new PidTuneCycle(23, 23, new BigDecimal("199.69"), new BigDecimal("209.37"),
                null, null, 1, 3);
    }

    // ------------------------------------------------------------------ nothing has happened yet

    @Test
    void aMachineNobodyHasTunedHoldsNothingAndOffersNothing() {
        assertNull(control.running(), "no run");
        assertNull(control.applicable(), "and nothing to apply");
        assertEquals(List.of(), control.snapshot());
    }

    // ------------------------------------------------------------------------- a run in progress

    /**
     * A started run is in flight from the moment the {@code M303} goes out, not from the moment the
     * firmware says so - that is what the in-flight refusal is read for, and a window in which a
     * second {@code M303} could be accepted is a run that starts minutes later, unasked.
     */
    @Test
    void aRunIsInFlightAsSoonAsTheCommandIsSent() {
        control.started(0, 3);

        assertEquals(new PidAutotuneControl.Run(0, 3), control.running());
        assertNull(control.applicable(), "a run that has not finished has measured nothing final");
    }

    /**
     * A late page learns a run is under way, which is the whole reason a snapshot carries anything
     * about this at all: the alternative is a blank panel for the 59 s to 96 s the run lasts, with
     * nothing to say whether anybody started one.
     */
    @Test
    void aPageAttachingMidRunIsToldOneIsGoing() {
        control.started(0, 10);

        assertEquals(List.of(PidTuneStarted.INSTANCE), control.snapshot());
    }

    /**
     * A run nobody recorded is adopted from its own start line. An {@code M303} typed into the
     * Terminal tab (#135) reaches the wire without crossing {@code onCommand}, so this is the first
     * this control hears of it - and it holds the wire for minutes just the same, which is what the
     * in-flight refusal and {@code SdStatusPoll}'s skip both need to know.
     */
    @Test
    void aRunThisHostDidNotStartStillCountsAsOne() {
        control.on(PidTuneStarted.INSTANCE);

        assertNotNull(control.running(), "a typed M303 blocks the wire like any other");
        assertNull(control.running().heater(), "but nothing here knows which heater it asked for");
        assertNull(control.running().cycles());
    }

    /** A cycle is working figures for a progress readout; holding one would be a field with no reader. */
    @Test
    void aCycleChangesNothingThatIsHeld()
    {
        control.started(0, 3);
        control.on(glued());
        control.on(new PidTuneCycle(22, 22, new BigDecimal("199.55"), new BigDecimal("200.56"),
                new BigDecimal("55.46"), new BigDecimal("6.08"), null, null));

        assertEquals(new PidAutotuneControl.Run(0, 3), control.running());
        assertEquals(List.of(PidTuneStarted.INSTANCE), control.snapshot());
    }

    // ------------------------------------------------------------- converging, and only then final

    /**
     * The measured shape of a run: {@code PidTuneResult} arrives once per cycle from cycle 3 onward
     * and converges - a C10 run emitted eight, {@code Kp} falling 44.56, 40.03, 36.34, 33.28 and then
     * steady. So a result before the completion notice is a working value, and applying one would
     * write a loop the firmware had already improved on.
     */
    @Test
    void aResultBeforeTheRunFinishesIsNotApplicable() {
        control.started(0, 10);
        control.on(EARLY);

        assertNull(control.applicable(),
                "a converging estimate is not the constants the completion notice means");
    }

    /** The completion notice is what makes the latest result final, and the latest is the last one. */
    @Test
    void theFinishNoticeMakesTheLastResultApplicable() {
        control.started(0, 10);
        control.on(EARLY);
        control.on(FINAL);
        control.on(FINISHED);

        assertEquals(FINAL, control.applicable(), "the last one, as the notice itself instructs");
        assertNull(control.running(), "and the run is over");
    }

    /**
     * A page that opens after somebody else's run is handed the constants <em>and</em> the notice
     * that made them final - without the second the browser cannot tell a converging mid-run value
     * from one it may offer Apply for, which is exactly the distinction above.
     */
    @Test
    void aPageAttachingAfterARunIsHandedTheResultAndWhatMadeItFinal() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);

        assertEquals(List.of(FINAL, FINISHED), control.snapshot());
    }

    /** A run that finished without reporting constants is still a finished run with nothing to apply. */
    @Test
    void aRunThatMeasuredNothingOffersNothing() {
        control.started(0, 1);
        control.on(FINISHED);

        assertNull(control.applicable());
        assertEquals(List.of(FINISHED), control.snapshot());
    }

    // ------------------------------------------------------------------------------ applying once

    /**
     * The server-side half of the browser's disabled button: one measurement, one write. A stale tab
     * or a replayed {@code POST} must not write a thermal loop twice.
     */
    @Test
    void anAppliedResultIsNotApplicableASecondTime() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);
        assertNotNull(control.applicable());

        control.applied();

        assertNull(control.applicable(), "the same measurement must not be written twice");
    }

    /**
     * And it is still a fact about the machine afterwards, so a page that reloads is told what was
     * measured rather than an empty panel - the server, not the snapshot, is what refuses the second
     * write.
     */
    @Test
    void anAppliedResultIsStillWhatTheMachineReported() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);
        control.applied();

        assertEquals(List.of(FINAL, FINISHED), control.snapshot());
    }

    /**
     * A fresh run clears the previous measurement, before a byte of it has arrived. A result left
     * standing while a new run converges is one an operator could apply believing it came from the
     * run they are watching.
     */
    @Test
    void aNewRunSupersedesWhateverTheLastOneMeasured() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);

        control.started(0, 10);

        assertNull(control.applicable(), "the old constants are not this run's");
        assertEquals(List.of(PidTuneStarted.INSTANCE), control.snapshot());
    }

    // ------------------------------------------------------------------------------------ failure

    /**
     * Three refusal wordings were measured - {@code Temperature too high}, {@code Bad heater id} and
     * the lower-case {@code timeout} - and none of them is a tuned loop. A failed run leaves nothing
     * to apply and no run in flight, so the next one is accepted.
     */
    @Test
    void aFailedRunLeavesNothingToApplyAndNothingInFlight() {
        control.started(0, 5);
        control.on(EARLY);
        control.on(new PidTuneFailed("timeout"));

        assertNull(control.running(), "a refused run is over, so another may be asked for");
        assertNull(control.applicable());
        assertEquals(List.of(), control.snapshot(),
                "a refusal is something that happened, not a fact about the machine now");
    }

    /**
     * A failure measured with no start line at all - {@code M303 E5 C3 S200} answered
     * {@code Bad heater id} in 4 ms with no {@code PID Autotune start} and no {@code //action:} of
     * any kind. The in-flight flag has to clear on the failure itself and not on a start that never
     * comes, or one bad request would block every later run for the session.
     */
    @Test
    void aRefusalThatNeverEnteredTheRoutineStillEndsTheRun() {
        control.started(0, 3);

        control.on(new PidTuneFailed("Bad heater id"));

        assertNull(control.running());
    }

    /** A failure after an apply does not resurrect what was applied. */
    @Test
    void aFailureAfterAnApplyLeavesNothingBehind() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);
        control.applied();

        control.started(0, 3);
        control.on(new PidTuneFailed("Temperature too high"));

        assertNull(control.applicable());
        assertTrue(control.snapshot().isEmpty());
    }

    // ------------------------------------------------------------------------------- the session

    /**
     * A measurement belongs to the machine that produced it. A link that was down may come back to a
     * reflashed machine, or to a different one at the same address, and a thermal loop measured on
     * the previous one written to this one is the worst outcome this feature has available.
     */
    @Test
    void aNewSessionForgetsEverything() {
        control.started(0, 3);
        control.on(FINAL);
        control.on(FINISHED);

        control.sessionStarted();

        assertNull(control.running());
        assertNull(control.applicable());
        assertEquals(List.of(), control.snapshot());
    }

    /** Including a run that was still going: whatever it was doing died with the socket. */
    @Test
    void aNewSessionForgetsARunThatWasStillGoing() {
        control.started(0, 10);

        control.sessionStarted();

        assertNull(control.running(), "a run cannot survive the link it was running over");
    }
}
