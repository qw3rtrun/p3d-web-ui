package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.MachineProfile;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.g.marlin.command.AbsolutePositioning;
import org.qw3rtrun.p3d.g.marlin.command.AutoHome;
import org.qw3rtrun.p3d.g.marlin.command.BedLeveling;
import org.qw3rtrun.p3d.g.marlin.command.FanOff;
import org.qw3rtrun.p3d.g.marlin.command.GetCurrentPosition;
import org.qw3rtrun.p3d.g.marlin.command.LinearMoveG1;
import org.qw3rtrun.p3d.g.marlin.command.PIDAutotune;
import org.qw3rtrun.p3d.g.marlin.command.RelativePositioning;
import org.qw3rtrun.p3d.g.marlin.command.ReportSDPrintStatus;
import org.qw3rtrun.p3d.g.marlin.command.SetBedTemperature;
import org.qw3rtrun.p3d.g.marlin.command.SetFanSpeed;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendTemperature;
import org.qw3rtrun.p3d.g.marlin.command.StartOrResumeSDPrint;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.terminal.GSender;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertAccepted;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertRefused;

/**
 * What a machine takes while this host is streaming a job to it (#227) - asserted as the bytes the
 * aggregate wrote and the outcome it answered. The feed's own blocks never come through here (they
 * are {@code PrinterReactor.feed}'s, at {@code BACKGROUND}), so everything refused below is a
 * command from somebody else landing in the middle of a print.
 */
class PrinterStateHostFeedTest {

    private final UUID jobId = UUID.randomUUID();

    private final List<String> sent = new ArrayList<>();

    private final PrinterState printer = new PrinterState(UUID.randomUUID(),
            new MachineProfile(Map.of(), Map.of("Z_PROBE", true, "AUTOLEVEL", true), LocalDateTime.now()));

    {
        printer.onOnline(new GSender(sent::add));
        printer.onEvent(new BlockAcknowledged(1, 0));
    }

    private void feeding() {
        printer.onHostFeed(new HostFeed.Begin(jobId, "benchy.gcode"));
    }

    private ControlOutcome send(GRq<?> command) {
        sent.clear();
        return printer.onCommand(command);
    }

    private void assertRefusedMidPrint(GRq<?> command) {
        var refused = assertRefused(Refusal.WRONG_STATE, send(command));
        assertTrue(refused.reason().contains(jobId.toString()),
                "the reason names the job holding the machine: " + refused.reason());
        assertEquals(List.of(), sent, command + " must not reach the wire mid-print");
    }

    private static PIDAutotune autotune() {
        return new PIDAutotune(0, 3, new BigDecimal("200"), null, false);
    }

    private static LinearMoveG1 jogX() {
        return new LinearMoveG1(new BigDecimal("10"), null, null, null, null, null, null, null, null,
                null, null, null);
    }

    @Test
    void aLiveFeedIsWhatTheMachineIsBusyWith() {
        assertNull(printer.busyWith(), "the premise: an idle machine");
        feeding();

        var busy = printer.busyWith();
        assertTrue(busy != null && busy.contains(jobId.toString()) && busy.contains("benchy.gcode"),
                "busyWith names the job and its file: " + busy);
    }

    @Test
    void aLevelingPassAndAnAutotuneAreRefusedMidPrint() {
        feeding();
        assertRefusedMidPrint(new BedLeveling());
        assertRefusedMidPrint(autotune());
    }

    /** Homing drags the nozzle across the part; a jog moves the head out from under the print. */
    @Test
    void homingAndJoggingAreRefusedMidPrint() {
        feeding();
        assertRefusedMidPrint(new AutoHome());
        assertRefusedMidPrint(jogX());
        // modal: either one interjected changes how every later block of the print is read
        assertRefusedMidPrint(new RelativePositioning());
        assertRefusedMidPrint(new AbsolutePositioning());
    }

    /** A card print started under a host print is two motion streams interleaved on one machine. */
    @Test
    void aCardPrintCannotBeStartedMidPrint() {
        feeding();
        assertRefusedMidPrint(new StartOrResumeSDPrint());
    }

    /** What an operator legitimately does to a print in progress: tune the heat and the fan, look. */
    @Test
    void temperatureFanAndReadsStillGoThroughMidPrint() {
        feeding();
        assertAccepted(send(new SetHotendTemperature(null, new BigDecimal("215"), null, null, null)));
        assertEquals(List.of("M104 S215.00 T0"), sent);
        assertAccepted(send(new SetBedTemperature(null, new BigDecimal("65"))));
        assertEquals(List.of("M140 S65.00"), sent);
        assertAccepted(send(new SetFanSpeed(null, 128, null, null)));
        assertAccepted(send(new FanOff(null)));
        assertAccepted(send(new GetCurrentPosition(false, false, false)));
        assertAccepted(send(new ReportSDPrintStatus()));
    }

    @Test
    void everythingIsAllowedAgainOnceTheFeedEnds() {
        feeding();
        printer.onHostFeed(new HostFeed.End(jobId));

        assertNull(printer.busyWith());
        assertAccepted(send(new BedLeveling()));
        assertEquals(List.of("G29"), sent);
        assertAccepted(send(new AutoHome()));
        assertEquals(List.of("G28"), sent);
    }

    /** An end for a job that is not the one feeding - a stale one, from before a resume - clears nothing. */
    @Test
    void anEndForAnotherJobLeavesTheFeedInPlace() {
        feeding();
        printer.onHostFeed(new HostFeed.End(UUID.randomUUID()));

        assertTrue(printer.busyWith() != null, "the job that is feeding still holds the machine");
    }

    @Test
    void anEndIsIdempotent() {
        feeding();
        printer.onHostFeed(new HostFeed.End(jobId));
        printer.onHostFeed(new HostFeed.End(jobId));

        assertNull(printer.busyWith());
    }

    /** A feed is the host's fact, not the session's: a reconnect does not end it - the feeder does. */
    @Test
    void theFeedIsNotForgottenByANewSession() {
        feeding();
        printer.onOnline(new GSender(sent::add));
        printer.onEvent(new BlockAcknowledged(1, 0));

        assertTrue(printer.busyWith() != null);
    }
}
