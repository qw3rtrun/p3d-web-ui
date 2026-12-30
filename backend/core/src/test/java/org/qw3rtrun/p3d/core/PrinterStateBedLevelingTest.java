package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.g.marlin.command.BedLeveling;
import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.marlin.event.BedMeshReport;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertAccepted;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertRefused;

/**
 * What the Calibration tab's Bed Leveling row puts on the wire - a bare {@code G29} on a machine
 * that reported a probe and is free, and nothing otherwise. Asserted as the bytes the aggregate
 * wrote, as {@link PrinterStatePidAutotuneTest} does and for its reason.
 *
 * <p>The capability fixture is Marlin's source, not a capture: no machine in this repository has a
 * probe ({@code BedLevelingProbe} found MarlinSim answers {@code G29} with
 * {@code echo:Unknown command}).
 */
class PrinterStateBedLevelingTest {

    private final List<String> sent = new ArrayList<>();

    // what the aggregate answered for each command wire() handed it, in order (#226).
    private final List<ControlOutcome> decided = new ArrayList<>();

    private void capture(String gcode) {
        sent.add(gcode);
    }

    /** A BLTouch on a probing build, as {@code M115} would report it. */
    private static MachineProfile probed() {
        return new MachineProfile(Map.of(), Map.of("Z_PROBE", true, "AUTOLEVEL", true),
                LocalDateTime.now());
    }

    /** A machine that has acknowledged a block, so {@code busyWith()} answers null. */
    private PrinterState idle(MachineProfile profile) {
        PrinterState printer = new PrinterState(UUID.randomUUID(), profile);
        printer.onOnline(new GSender(this::capture));
        printer.onEvent(new BlockAcknowledged(1, 0));
        sent.clear();
        return printer;
    }

    private List<String> wire(PrinterState printer, GRq<?>... commands) {
        sent.clear();
        decided.clear();
        for (var command : commands) {
            decided.add(printer.onCommand(command));
        }
        return List.copyOf(sent);
    }

    @Test
    void aProbedIdleMachineIsSentABareG29() {
        assertEquals(List.of("G29"), wire(idle(probed()), new BedLeveling()));
        assertAccepted(decided.getFirst());
    }

    /** The common machine: no probe. The page hides the row; this is the gate behind it. */
    @Test
    void aMachineWithoutAProbeIsRefused() {
        var noProbe = new MachineProfile(Map.of(), Map.of("Z_PROBE", false, "AUTOLEVEL", false),
                LocalDateTime.now());

        assertEquals(List.of(), wire(idle(noProbe), new BedLeveling()));
        var refused = assertRefused(Refusal.WRONG_STATE, decided.getFirst());
        assertTrue(refused.reason().contains("Z_PROBE"), "the reason names the capability: " + refused);
    }

    /** A probe with no automatic leveling built has no unattended pass to run. */
    @Test
    void aProbeWithoutAutoLevelingIsRefused() {
        var probeOnly = new MachineProfile(Map.of(), Map.of("Z_PROBE", true, "AUTOLEVEL", false),
                LocalDateTime.now());

        assertEquals(List.of(), wire(idle(probeOnly), new BedLeveling()));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /** Never reported is not "has a probe" - a stale tab or another caller, not the page. */
    @Test
    void aMachineThatNeverReportedIsRefused() {
        assertEquals(List.of(), wire(idle(MachineProfile.unknown()), new BedLeveling()));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /** A pass drags the probe across the bed, which is a crash into a print in progress. */
    @Test
    void aPassIsRefusedDuringACardPrint() {
        var printer = idle(probed());
        printer.onEvent(new SdPrinting(1_200_000L, 2_847_561L));

        assertEquals(List.of(), wire(printer, new BedLeveling()));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /** What refuses a second pass once the first is running: its own keepalives. */
    @Test
    void aPassIsRefusedOnAMachineWhoseFirmwareSaysItIsBusy() {
        var printer = idle(probed());
        printer.onEvent(new SimpleBusyRs("processing"));

        assertEquals(List.of(), wire(printer, new BedLeveling()));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    /** A running autotune holds the queue; a G29 behind it would start minutes later, unasked. */
    @Test
    void aPassIsRefusedWhileAnAutotuneRuns() {
        var printer = idle(probed());
        printer.onCommand(new PIDAutotune(0, 3, new BigDecimal("200"), null, false));

        assertEquals(List.of(), wire(printer, new BedLeveling()));
        assertRefused(Refusal.WRONG_STATE, decided.getFirst());
    }

    // ------------------------------------------------------------------ the mesh

    private static final BedMeshReport MESH = new BedMeshReport(List.of(
            List.of(new BigDecimal("0.050"), new BigDecimal("-0.025")),
            List.of(new BigDecimal("0.010"), new BigDecimal("-0.003"))));

    /** Republished for a page already open, and kept for one opened after the pass. */
    @Test
    void aMeshIsPublishedAndKeptForALateSubscriber() {
        var emitted = new ArrayList<Object>();
        var printer = idle(probed());
        printer.setEmitter(emitted::add);

        printer.onEvent(MESH);

        assertTrue(emitted.contains(MESH));
        assertTrue(printer.snapshot().contains(MESH));
    }

    /** A newer grid replaces the held one wholesale; the firmware always prints all of it. */
    @Test
    void aNewerMeshReplacesTheHeldOne() {
        var printer = idle(probed());
        var newer = new BedMeshReport(List.of(List.of(new BigDecimal("0.100"))));

        printer.onEvent(MESH);
        printer.onEvent(newer);

        assertFalse(printer.snapshot().contains(MESH));
        assertTrue(printer.snapshot().contains(newer));
    }

    /** A power cycle loses an unsaved mesh, and the machine at the address may be another one. */
    @Test
    void aNewSessionForgetsTheMesh() {
        var printer = idle(probed());
        printer.onEvent(MESH);

        printer.onOnline(new GSender(this::capture));

        assertFalse(printer.snapshot().contains(MESH));
    }
}
