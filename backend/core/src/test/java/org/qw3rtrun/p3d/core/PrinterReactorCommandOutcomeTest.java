package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.BlockAcknowledged;
import org.qw3rtrun.p3d.g.marlin.MarlinG;
import org.qw3rtrun.p3d.g.marlin.command.AbsolutePositioning;
import org.qw3rtrun.p3d.g.marlin.command.RelativePositioning;
import org.qw3rtrun.p3d.g.marlin.command.ReportHotendTemperature;
import org.qw3rtrun.p3d.g.marlin.command.SaveSettings;
import org.qw3rtrun.p3d.g.marlin.command.SetHotendPID;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.qw3rtrun.p3d.terminal.GSender;
import org.qw3rtrun.p3d.terminal.TerminalManager;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertAccepted;
import static org.qw3rtrun.p3d.core.OutcomeAssertions.assertRefused;

/**
 * What one request's list of commands answers (#226): the first refusal in it, otherwise accepted -
 * and every command in the list is still applied, in order, whatever came before it. The second half
 * is what keeps a jog's trailing {@code G90} going out and an apply's {@code M500} seeing the refused
 * {@code M301} in front of it.
 */
class PrinterReactorCommandOutcomeTest {

    private final UUID id = UUID.randomUUID();
    private final List<String> sent = new ArrayList<>();
    private final PrinterState printer = new PrinterState(id);
    private final PrinterReactor reactor = new PrinterReactor(
            new TerminalManager(new ConnectionDetails("localhost", 1)), printer, event -> {
    }, ConnectionPolicy.standard(), Schedulers.immediate(), Schedulers.parallel());

    private void capture(String gcode) {
        sent.add(gcode);
    }

    @AfterEach
    void letGo() {
        reactor.stop();
    }

    private void linked() {
        printer.onOnline(new GSender(this::capture));
        printer.onEvent(new BlockAcknowledged(1, 0));
        sent.clear();
    }

    private static SetHotendPID constants() {
        return new SetHotendPID(0, new BigDecimal("22.2"), new BigDecimal("1.08"),
                new BigDecimal("114"), null, null, null);
    }

    @Test
    void aListWithARefusalInTheMiddleAnswersThatRefusalAndStillAppliesWhatFollows() {
        linked();
        List<GRq<?>> batch = List.of(new ReportHotendTemperature(),
                MarlinG.INSTANCE.m104(new BigDecimal("200"), 5),   // MALFORMED: one hotend
                constants(),                                       // WRONG_STATE: nothing measured
                new SaveSettings(),                                // WRONG_STATE: the orphaned M500
                new ReportHotendTemperature());

        StepVerifier.create(reactor.handle(batch))
                .assertNext(outcome -> assertRefused(Refusal.MALFORMED, outcome))
                .expectComplete()
                .verify(Duration.ofSeconds(5));

        assertEquals(List.of("M105", "M105"), sent,
                "every command after the refusal was still applied, and the refused ones were not sent");
    }

    @Test
    void anApplyWithNothingMeasuredAnswersWrongStateAndWritesNeitherHalf() {
        linked();

        StepVerifier.create(reactor.handle(List.of(constants(), new SaveSettings())))
                .assertNext(outcome -> assertRefused(Refusal.WRONG_STATE, outcome))
                .verifyComplete();

        assertEquals(List.of(), sent);
    }

    @Test
    void aListToAMachineWithNoLinkIsWrongState() {
        StepVerifier.create(reactor.handle(List.of(new ReportHotendTemperature())))
                .assertNext(outcome -> assertRefused(Refusal.WRONG_STATE, outcome))
                .verifyComplete();
    }

    @Test
    void aListNothingRefusedIsAccepted() {
        linked();

        StepVerifier.create(reactor.handle(List.of(new RelativePositioning(), new AbsolutePositioning())))
                .assertNext(outcome -> {
                    assertAccepted(outcome);
                    assertEquals(id, ((ControlOutcome.Accepted) outcome).machineId());
                })
                .verifyComplete();

        assertEquals(List.of("G91", "G90"), sent);
    }
}
