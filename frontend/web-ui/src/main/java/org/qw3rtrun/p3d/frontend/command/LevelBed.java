package org.qw3rtrun.p3d.frontend.command;

import org.qw3rtrun.p3d.g.marlin.command.BedLeveling;
import org.qw3rtrun.p3d.g.protocol.GRq;

import java.util.List;

/**
 * Probe the bed and build a leveling mesh - a bare {@code G29}, one command and nothing else.
 *
 * <p><strong>Bare on purpose.</strong> Every {@code G29} word means something different in each of
 * Marlin's five mutually exclusive leveling builds ({@code P} is a phase in UBL and a grid size in
 * bilinear; {@code S} is a mode in mesh leveling), and no {@code Cap:} line says which one a machine
 * has - {@code BedLevelingProbe} looked. A bare {@code G29} is the one form that means "run the
 * configured pass" on every probing build, so the grid, the margins and the probe points are the
 * firmware's own {@code Configuration.h}.
 *
 * <p><strong>No {@code G28} in front of it.</strong> Marlin's probing {@code G29} refuses an
 * unhomed machine itself ({@code homing_needed_error()}), and the Calibration row homes as its own
 * step, as Level Bed Corners does. Bundling a home here would send it even when the aggregate then
 * refuses the {@code G29} - during a card print, for one - because the refusal is per command.
 *
 * <p><strong>Nothing is stored.</strong> The mesh lives in RAM until {@code M500}, which the row
 * offers as a separate action through {@link StoreSettings}. Whether a print then <em>uses</em> it is
 * not this command's either: {@code G28} turns leveling off on a build without
 * {@code RESTORE_LEVELING_AFTER_G28}, so it is the slicer's start G-code ({@code M420 S1} after its
 * {@code G28}) that applies a stored mesh. UNMEASURED - no machine here has a probe.
 *
 * <p>Whether this machine has a probe, and whether it is free, are the aggregate's to refuse - see
 * {@code PrinterState.handle(BedLeveling)}.
 */
public record LevelBed() implements PrinterCommand {

    @Override
    public List<GRq<?>> toMarlin() {
        return List.of(new BedLeveling());
    }
}
