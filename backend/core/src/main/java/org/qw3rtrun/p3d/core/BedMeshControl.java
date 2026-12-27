package org.qw3rtrun.p3d.core;

import org.qw3rtrun.p3d.g.marlin.event.BedMeshReport;

import java.util.List;

/**
 * The last leveling mesh this machine printed - a {@code G29}'s, or an {@code M420 V1}'s read of the
 * one in memory. {@link EndstopsControl}'s shape and its reasons: {@link #on} keeps it,
 * {@link #snapshot()} hands it to a page opened after the pass, and a report <strong>replaces the
 * held one wholesale</strong>, since the firmware always prints the whole grid.
 *
 * <p>Kept while a new pass runs, not cleared when a {@code G29} goes out: until the new grid
 * arrives the old one is still what the firmware holds, and a pass that fails leaves it there.
 * Forgotten on a new session - a power cycle loses a mesh that was never stored, and what comes back
 * at the same address may hold a different one.
 *
 * <p>One immutable value behind one volatile reference, as {@link EndstopsControl}: written on the
 * aggregate's thread, read from any.
 */
public class BedMeshControl {

    private volatile BedMeshReport mesh;

    public void on(BedMeshReport report) {
        mesh = report;
    }

    public void sessionStarted() {
        mesh = null;
    }

    /** The last mesh as the reply that announced it, or nothing when none has been printed. */
    public List<Object> snapshot() {
        var held = mesh;
        return held == null ? List.of() : List.of(held);
    }
}
