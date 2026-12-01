package org.qw3rtrun.p3d.frontend.command;

import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.protocol.GRq;

import java.math.BigDecimal;
import java.util.List;

/**
 * Measure a hotend's thermal loop - {@code M303}, one command and nothing else. Issue #178.
 *
 * <p><strong>This is a measurement, not a change.</strong> A completed autotune stores nothing:
 * {@code M503}'s {@code echo:  M301 P22.20 I1.08 D114.00} was byte-identical before and after a
 * finished {@code M303 E0 C3 S200}, measured by {@code PidAutotuneProbe} against MarlinSim on
 * 2026-11-30. The constants it reports arrive on the stream and an operator applies them with
 * {@link ApplyPidConstants}, which is a separate request on purpose - a thermal loop written without
 * anybody looking at it is how a heater runs away.
 *
 * <p><strong>Marlin's {@code U} flag is never set, and that is the whole reason this record exists
 * rather than the generated command being bound directly.</strong> {@code U1} asks the firmware to
 * apply what it measures by itself, which would take the review out of the feature; there is no field
 * here that can produce it, so no request can. The aggregate refuses one that carries it anyway, for
 * a caller that is not this record.
 *
 * <p><strong>A null {@code cycles} must not become an {@code M303} with no {@code C} word by
 * accident.</strong> It is omitted deliberately, which Marlin reads as its own default of five - the
 * browser sends the figure explicitly and this is the behaviour for a body that does not. Nothing is
 * clamped or substituted: the cycle count and the target are the operator's, and a host that
 * second-guessed either would make the input a decoration.
 *
 * <p>Nothing here throws: the record binds straight from an HTTP body, so a bad value is a 400 from
 * the binder or a harmless omission, never a 500 out of a handler. Whether the heater index exists,
 * whether a run is already going and whether the machine is free are all the aggregate's to refuse -
 * see {@code PrinterState.handle(PIDAutotune)}.
 *
 * @param heater which hotend, Marlin's {@code E}; null means the first, as {@link SetHotendTarget}
 *               defaults it, so the aggregate's extruder-count check has a number to work with.
 *               <strong>A negative index is the bed ({@code E-1}) or the chamber ({@code E-2}) and
 *               is refused</strong> - both answer {@code PID Autotune failed! Bad heater id} on this
 *               build, and the bed is deferred as issue #180
 * @param target degrees Celsius, Marlin's {@code S}. The temperature the loop is tuned <em>at</em>,
 *               typically the one the machine will print at
 * @param cycles how many tuning cycles, Marlin's {@code C}; null leaves the word out and Marlin uses
 *               five. Not proportional to duration - measured, the first cycle costs ~40 s and every
 *               later one ~6 s on the simulator, so C3 took 58,839 ms and C10 took 95,740 ms
 */
public record StartPidAutotune(Integer heater, BigDecimal target, Integer cycles)
        implements PrinterCommand {

    @Override
    public List<GRq<?>> toMarlin() {
        return List.of(new PIDAutotune(heater == null ? 0 : heater, cycles, target, null, false));
    }
}
