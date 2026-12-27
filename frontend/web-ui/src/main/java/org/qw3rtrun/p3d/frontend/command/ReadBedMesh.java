package org.qw3rtrun.p3d.frontend.command;

import org.qw3rtrun.p3d.g.marlin.command.BedLevelingState;
import org.qw3rtrun.p3d.g.protocol.GRq;

import java.util.List;

/**
 * Ask the firmware to print the leveling mesh it holds - {@code M420 V1}, and only the {@code V}
 * word: {@code S} turns leveling on or off, {@code Z} changes the fade height and {@code L} loads a
 * stored slot over the live one, none of which a read may do.
 *
 * <p>The grid arrives on the stream as a {@code BedMeshReport}, folded from its rows by
 * {@code :backend:terminal}, not from this call. On a bilinear or mesh-bed-leveling build only; a
 * UBL build answers in a shape that is not read, and a build with no leveling answers
 * {@code echo:Unknown command} (MarlinSim, measured by {@code BedLevelingProbe}).
 */
public record ReadBedMesh() implements PrinterCommand {

    @Override
    public List<GRq<?>> toMarlin() {
        return List.of(new BedLevelingState(null, null, true, null, null, null));
    }
}
