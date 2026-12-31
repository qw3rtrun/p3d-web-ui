package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.files.Preheat;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.model.MachineSpec;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.g.marlin.command.LinearMoveG1;
import org.qw3rtrun.p3d.terminal.GSender;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertAccepted;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertRefused;

/**
 * What a stopped print leaves the machine in, and the preheat a card transfer leads with - both
 * decided by the aggregate since #236 and asserted as the bytes it wrote. The retract is
 * {@code G92 E0} then {@code G1 E-2}, never {@code M83}: measured by {@code CoolDownProbe} against
 * MarlinSim, it is 2 mm in either E mode and changes neither, where {@code M83} left E relative for
 * whatever ran next.
 */
class PrinterStateCoolDownTest {

    private static final List<String> ONE_TOOL =
            List.of("M107", "M104 S0.00 T0", "M140 S0.00", "G92 E0", "G1 E-2 F2400");

    private final UUID jobId = UUID.randomUUID();

    private final List<String> sent = new ArrayList<>();

    private static MachineProfile reporting(int extruders) {
        return new MachineProfile(Map.of("EXTRUDER_COUNT", String.valueOf(extruders)), Map.of(),
                LocalDateTime.now());
    }

    private PrinterState linked(PrinterState printer) {
        printer.onOnline(new GSender(sent::add));
        printer.onEvent(new BlockAcknowledged(1, 0));
        sent.clear();
        return printer;
    }

    @Test
    void aOneToolMachineIsCooledAndRetractedWithoutTouchingTheEMode() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(1)));

        assertAccepted(printer.handle(new CoolDown(jobId)));

        assertEquals(ONE_TOOL, sent);
    }

    /** {@code M104 S0} alone cools T0 only; a two-tool machine was left with tool 1 at print heat. */
    @Test
    void everyHotendTheFirmwareReportsIsCooled() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(2)));

        assertAccepted(printer.handle(new CoolDown(jobId)));

        assertEquals(List.of("M107", "M104 S0.00 T0", "M104 S0.00 T1", "M140 S0.00", "G92 E0",
                "G1 E-2 F2400"), sent);
    }

    /** Declared wins over reported, as for every tool-index decision - {@code MachineSpec.extruderCountOr}. */
    @Test
    void aDeclaredExtruderCountWinsOverTheFirmwares() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(1),
                new MachineSpec(null, 3, List.of(), Set.of(), Set.of())));

        assertAccepted(printer.handle(new CoolDown(jobId)));

        assertEquals(List.of("M107", "M104 S0.00 T0", "M104 S0.00 T1", "M104 S0.00 T2", "M140 S0.00",
                "G92 E0", "G1 E-2 F2400"), sent);
    }

    /**
     * The feeder's own end-of-print must never be refused by the gate that protects its print (#227):
     * the {@code G1} retract goes out while the same aggregate, in the same state, refuses a jog.
     */
    @Test
    void theCoolDownIsNotGatedByTheHostFeed() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(1)));
        printer.onHostFeed(new HostFeed.Begin(jobId, "benchy.gcode"));

        assertAccepted(printer.handle(new CoolDown(jobId)));
        assertEquals(ONE_TOOL, sent);

        sent.clear();
        assertRefused(Refusal.WRONG_STATE, printer.onCommand(new LinearMoveG1(
                null, null, null, null, null, null, null, null, null, new BigDecimal("-2"),
                new BigDecimal("2400"), null)));
        assertEquals(List.of(), sent, "the premise: a G1 from anybody else is refused mid-print");
    }

    @Test
    void aMachineWithNoLinkIsNotCooledAndSaysSo() {
        var printer = new PrinterState(UUID.randomUUID(), reporting(1));

        assertRefused(Refusal.WRONG_STATE, printer.handle(new CoolDown(jobId)));

        assertEquals(List.of(), sent);
    }

    @Test
    void theCoolDownNeverSwitchesEToRelative() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(2)));

        printer.handle(new CoolDown(jobId));

        assertFalse(sent.stream().anyMatch(line -> line.startsWith("M83") || line.startsWith("M82")
                || line.startsWith("G91") || line.startsWith("G90")), "no mode change: " + sent);
    }

    // ------------------------------------------------------------------ the card preheat

    /**
     * The preheat's blocks go to the sender it is handed - the transfer's own source - and never to
     * the aggregate's, because only the exclusive source orders them ahead of the {@code M28}.
     */
    @Test
    void aCardPreheatIsWrittenIntoTheTransferAndNotTheSession() {
        var printer = linked(new PrinterState(UUID.randomUUID(), reporting(2)));
        var into = new ArrayList<String>();

        assertAccepted(printer.handle(new CardPreheat(new Preheat(new BigDecimal("240"),
                new BigDecimal("75"))), new GSender(into::add)));

        assertEquals(List.of("M104 S240.00 T0", "M140 S75.00"), into);
        assertEquals(List.of(), sent, "nothing may go to the session's own queue");
    }

    /** No link check: the transfer's own offer answers a dead session, and an unlinked one is not asked. */
    @Test
    void aCardPreheatNeedsNoLinkOfItsOwn() {
        var printer = new PrinterState(UUID.randomUUID());
        var into = new ArrayList<String>();

        assertAccepted(printer.handle(new CardPreheat(new Preheat(new BigDecimal("240"),
                new BigDecimal("75"))), new GSender(into::add)));

        assertEquals(List.of("M104 S240.00 T0", "M140 S75.00"), into);
    }
}
