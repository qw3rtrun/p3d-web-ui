package org.qw3rtrun.p3d.frontend.command;

import org.qw3rtrun.p3d.g.marlin.command.SaveSettings;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendPID;
import org.qw3rtrun.p3d.g.protocol.GRq;

import java.math.BigDecimal;
import java.util.List;

/**
 * Write the constants an autotune measured and make them stick - {@code M301} then {@code M500}, as
 * one list. Issue #178.
 *
 * <p><strong>Both commands or neither, and in that order.</strong> They are one record for the reason
 * {@link MoveToBedCorner} records: {@code PrinterControl.send} takes a {@code List<GRq<?>>} and the
 * runtime applies the whole list as one task, so nothing - another tab's Store Settings, a scheduler's
 * command - can land between the write and the save. Without the {@code M500} the constants are lost
 * at the next power cycle, which is the quietest possible failure available here: the machine prints
 * correctly until it is switched off, and then prints differently with nothing in any log to say why.
 * Measured end to end on 2026-11-30: {@code M301 E0 P33.28 I10.95 D25.29} answered a bare {@code ok}
 * with the new values live immediately ({@code M503} reported them), and {@code M500} answered
 * {@code //action:notification Settings Stored}.
 *
 * <p><strong>Hotend 0, permanently.</strong> There is no selector because there is nothing to select:
 * this build has no bed PID at all - {@code M304} answers {@code echo:Unknown command:} and
 * {@code M303 E-1} answers {@code PID Autotune failed! Bad heater id} - and that row is deferred as
 * issue #180. The firmware's own report drops the {@code E} word on the way back
 * ({@code echo:  M301 P33.28 I10.95 D25.29}), which is what a settings tab reads.
 *
 * <p><strong>A partial set is sent as nothing at all.</strong> {@code PidTuneResult} carries all three
 * gains on one line because the firmware writes all three at once, so there is no half-measurement to
 * apply - and an {@code M301} with a word missing is not "leave that gain alone", it is a request this
 * farm has never measured the behaviour of. Rather than throw (the record binds straight from an HTTP
 * body, so a bad value must be a 400 from the binder or a harmless omission, never a 500 out of a
 * handler) an incomplete body becomes an empty list and reaches no machine.
 *
 * <p>Whether there is a measurement to apply at all is the aggregate's to refuse - the browser
 * disables its Apply button once a run has finished and again once it has been used, but the server is
 * the authority on what an operator may do. See {@code PrinterState.handle(SetHotendPID)}, which
 * refuses the {@code M500} behind a refused {@code M301} along with it.
 *
 * @param kp the proportional gain, Marlin's {@code P}
 * @param ki the integral gain, Marlin's {@code I}
 * @param kd the derivative gain, Marlin's {@code D}
 */
public record ApplyPidConstants(BigDecimal kp, BigDecimal ki, BigDecimal kd)
        implements PrinterCommand {

    @Override
    public List<GRq<?>> toMarlin() {
        if (kp == null || ki == null || kd == null) {
            return List.of();
        }
        return List.of(
                new SetHotendPID(HOTEND, kp, ki, kd, null, null, null),
                new SaveSettings());
    }

    /** The only hotend this farm tunes - see the class javadoc. */
    private static final int HOTEND = 0;
}
