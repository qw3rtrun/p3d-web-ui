package org.qw3rtrun.p3d.core;

import org.qw3rtrun.p3d.g.marlin.event.PidTuneCycle;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFailed;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneFinished;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneResult;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneRs;
import org.qw3rtrun.p3d.g.marlin.event.PidTuneStarted;

import java.util.ArrayList;
import java.util.List;

/**
 * What is known about autotuning this machine's hotend: whether a run is going, and the constants the
 * last finished one measured. Issue #178. Same shape as {@link EEPROMSettingsControl},
 * {@link SdCardControl} and {@link EndstopsControl}: {@code on} folds a reply in, {@link #snapshot()}
 * hands it back as the replies that would have announced it.
 *
 * <h2>Why a measurement is held at all, and why applying it is a separate action</h2>
 * <strong>A completed autotune stores nothing.</strong> Measured by {@code PidAutotuneProbe} against
 * MarlinSim {@code Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)} on 2026-11-30: {@code M503}'s
 * {@code echo:  M301 P22.20 I1.08 D114.00} was byte-identical before and after a finished
 * {@code M303 E0 C3 S200}. The firmware reports constants and an operator decides whether to write
 * them, which is the {@code M301}+{@code M500} this control gates - so the result has to live
 * somewhere between the run and the apply, and that somewhere is here. Marlin's own {@code U1}
 * auto-apply flag is never sent; {@code PrinterState.handle(PIDAutotune)} refuses one that carries it.
 *
 * <h2>A result is only final once the run finished, and only applicable once</h2>
 * {@link PidTuneResult} arrives <strong>once per cycle from cycle 3 onward and converges</strong> -
 * a measured {@code C10} run emitted eight of them, {@code Kp} falling 44.56, 40.03, 36.34, 33.28 and
 * then steady - so the latest is the current best estimate and not an alternative. Only
 * {@link PidTuneFinished} makes one final, which is why {@link #applicable()} reads the finish notice
 * and not the result. And {@link #applied()} records that it has been written, because the server is
 * the authority on what an operator may do: the browser disables its Apply button, and a stale or
 * fabricated second {@code POST} must not write a thermal loop twice from one measurement.
 *
 * <h2>Concurrency</h2>
 * One immutable {@link State} behind one volatile reference ({@link EEPROMSettingsControl}'s
 * pattern): the aggregate's own thread is the only writer (every {@code on}, {@link #started} and
 * {@link #applied()} runs on {@code PrinterState}'s {@code p3d-printer-<uuid>} thread), any thread may
 * read ({@link #snapshot()} runs on whatever subscribes to {@code PrinterReactor.updates()}, and
 * {@link #running()} answers {@code PrinterReactor.autotuning()} from the caller's thread), and the
 * volatile write of a fully-built {@code State} is the happens-before edge - a reader sees the whole
 * of the old state or the whole of the new one, never a half-replaced result.
 */
public class PidAutotuneControl {

    /**
     * An autotune this machine is in the middle of.
     *
     * <p>Both components are nullable because a run need not have been asked for through this
     * aggregate: a {@code M303} typed into the Terminal tab (#135) reaches the wire without crossing
     * {@code onCommand}, and its {@link PidTuneStarted} is the first this control hears of it. Such a
     * run still blocks the wire for minutes and still refuses a second one, which is the whole of
     * what this record is read for.
     *
     * @param heater the {@code E} index the run was started for, or null when this host did not start it
     * @param cycles the {@code C} count asked for, or null for Marlin's own default of five
     */
    public record Run(Integer heater, Integer cycles) {

        /** A run this host did not start - see the record's own javadoc. */
        static Run unattributed() {
            return new Run(null, null);
        }
    }

    /**
     * Everything this control holds, replaced wholesale on every change.
     *
     * @param run      the run in flight, or null when none is
     * @param result   the latest constants reported, final only when {@code finished} is set
     * @param finished the completion notice that made {@code result} final, or null
     * @param applied  whether {@code result} has already been written with an {@code M301}
     */
    record State(Run run, PidTuneResult result, PidTuneFinished finished, boolean applied) {

        static final State NOTHING = new State(null, null, null, false);
    }

    private volatile State state = State.NOTHING;

    State state() {
        return state;
    }

    /**
     * An {@code M303} is going out - called from the aggregate's own handler, immediately before the
     * command is sent, so nothing else can slip in between the record and the write.
     *
     * <p>Clears whatever the last run measured: a new measurement supersedes the old one, and a
     * result left standing while a fresh run converges is one an operator could apply believing it
     * came from the run they are watching.
     */
    void started(Integer heater, Integer cycles) {
        state = new State(new Run(heater, cycles), null, null, false);
    }

    /** The run in flight, or null when this machine is not autotuning. */
    public Run running() {
        return state.run();
    }

    /**
     * Folds one reply of the family in - one entry point, so {@code PrinterState} has one arm and a
     * member added to {@link PidTuneRs} in {@code :gcode} arrives here already routed.
     *
     * <p>{@link PidTuneCycle} is held nowhere: it is working figures for a progress readout, and
     * every member is republished to subscribers by {@code PrinterState.on(PidTuneRs)} whether or not
     * it changes anything here.
     */
    public void on(PidTuneRs<?> reply) {
        var s = state;
        switch (reply) {
            // A run nobody recorded is adopted rather than ignored - see Run's javadoc. An already
            // recorded one keeps its heater and cycle count.
            case PidTuneStarted ignored -> state = new State(
                    s.run() == null ? Run.unattributed() : s.run(), null, null, false);
            case PidTuneResult measured -> state = new State(s.run(), measured, null, false);
            // The run is over and its last result is the one to apply - the completion notice itself
            // says so ("Put the last Kp, Ki and Kd constants from below into Configuration.h").
            case PidTuneFinished notice -> state = new State(null, s.result(), notice, false);
            // A run that did not converge measured nothing applicable, whatever it reported on the
            // way: Temperature too high, Bad heater id and the lower-case timeout were all measured,
            // and none of them is a tuned loop.
            case PidTuneFailed ignored -> state = State.NOTHING;
            default -> {
                // PidTuneCycle, and whatever joins the family next. The interface is not sealed.
            }
        }
    }

    /**
     * The constants an {@code M301} may now write, or null when there are none: a run that has not
     * finished, one that failed, or one whose result has already been applied.
     */
    public PidTuneResult applicable() {
        var s = state;
        return s.finished() != null && !s.applied() ? s.result() : null;
    }

    /** The applicable result has been written - so a repeat of the same {@code POST} is refused. */
    void applied() {
        var s = state;
        state = new State(s.run(), s.result(), s.finished(), true);
    }

    /**
     * A new session: a measurement belongs to the machine that produced it, and a link that was down
     * may return to a reflashed machine or to a different one at the same address (see
     * {@link SdCardControl#sessionStarted()}). A run in flight is forgotten for the same reason -
     * whatever it was doing died with the socket. Announced to whoever is watching by
     * {@code PrinterState.onOnline}, as a {@code SessionStarted}.
     */
    public void sessionStarted() {
        state = State.NOTHING;
    }

    /**
     * The autotune as the replies that announced it: {@link PidTuneStarted} while a run is going,
     * otherwise the last result and the notice that made it final - so a page opened mid-run learns
     * that one is under way, and a second browser tab learns the constants without re-running a
     * measurement that takes minutes.
     *
     * <p>A failure carries nothing here on purpose. {@link PidTuneFailed} is something that
     * <em>happened</em> rather than a fact about the machine now, and what it leaves behind is "no run
     * and nothing to apply" - which this method says by being empty.
     */
    public List<Object> snapshot() {
        var s = state;
        var replies = new ArrayList<Object>(2);
        if (s.run() != null) {
            replies.add(PidTuneStarted.INSTANCE);
            return replies;
        }
        if (s.result() != null) {
            replies.add(s.result());
        }
        if (s.finished() != null) {
            replies.add(s.finished());
        }
        return replies;
    }
}
