package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.control.ControlOutcome.Refusal;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.ConnectCmd;
import org.qw3rtrun.p3d.terminal.HostTerminal;
import org.qw3rtrun.p3d.terminal.TerminalManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #234: a block handed to a session that has already ended is refused with an error its caller
 * sees, never carried into the next session and never reported as taken. Before this, the window
 * between a dropped link and the redial's {@code onConnected} - the whole backoff - left the dead
 * session's {@code PublisherQueue} in place; it had been terminated by the socket's cancel, and a
 * terminated queue answers {@code addPublisher} with {@code Mono.empty()}, so a job fed in that window
 * completed with nothing sent and {@code JobFeeder} reported it {@code COMPLETED}.
 *
 * <p>The fake terminal's outbound cancels its subscription when the link closes, which is what
 * reactor-netty does to a real one - the cancel is what terminates the queue, and a fake that kept
 * draining a closed link (as {@code PrinterReactorRetryTest}'s does) could not show this.
 */
class PrinterReactorSessionTest {

    private final UUID id = UUID.randomUUID();
    private final VirtualTimeScheduler backoff = VirtualTimeScheduler.create();
    private final List<String> wire = new CopyOnWriteArrayList<>();
    private final Sinks.Empty<Void> firstLink = Sinks.empty();
    private final Sinks.Empty<Void> secondLink = Sinks.empty();

    private PrinterReactor reactor;

    private static final class ScriptedDial extends TerminalManager {
        private final AtomicInteger dialled = new AtomicInteger();
        private final List<Mono<HostTerminal>> answers;

        ScriptedDial(List<Mono<HostTerminal>> answers) {
            super(new ConnectionDetails("localhost", 1));
            this.answers = answers;
        }

        @Override
        public Mono<HostTerminal> connect() {
            return Mono.defer(() -> answers.get(Math.min(dialled.getAndIncrement(), answers.size() - 1)));
        }
    }

    /** Answers every block it is written with a bare {@code ok}, so the send window keeps opening. */
    private HostTerminal terminalClosedBy(Sinks.Empty<Void> closed) {
        var replies = Sinks.many().unicast().<String>onBackpressureBuffer();
        return new HostTerminal(replies::asFlux, published -> Flux.from(published)
                .takeUntilOther(closed.asMono())
                .doOnNext(bytes -> {
                    wire.add(new String(bytes, StandardCharsets.US_ASCII));
                    replies.tryEmitNext("ok\n");
                })
                .then());
    }

    /** Connected, then dropped: the redial is waiting on a backoff nobody has advanced. */
    private PrinterReactor droppedMidBackoff() {
        var dial = new ScriptedDial(List.of(
                Mono.fromSupplier(() -> terminalClosedBy(firstLink)),
                Mono.fromSupplier(() -> terminalClosedBy(secondLink))));
        reactor = new PrinterReactor(dial, new PrinterState(id), event -> {
        }, new ConnectionPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(5)),
                Schedulers.immediate(), backoff);
        reactor.handleConnectCmd(new ConnectCmd(true));
        assertTrue(reactor.connection().block().state().isLinked());
        firstLink.tryEmitEmpty();
        assertEquals(1, dial.dialled.get(), "the redial must still be waiting on its backoff");
        return reactor;
    }

    @AfterEach
    void letGo() {
        if (reactor != null) {
            reactor.stop();
        }
        backoff.dispose();
    }

    @Test
    void aFeedHandedToASessionThatHasEndedIsRefusedRatherThanReportedFinished() {
        var printer = droppedMidBackoff();

        StepVerifier.create(printer.feed(Flux.just("G28", "G1 X10")))
                .expectErrorSatisfies(error -> {
                    assertInstanceOf(PrinterReactor.SessionEnded.class, error);
                    assertTrue(error.getMessage().contains(id.toString()), error.getMessage());
                })
                .verify(Duration.ofSeconds(5));
        assertFalse(wire.stream().anyMatch(line -> line.contains("G28")), "nothing reached a wire: " + wire);
    }

    @Test
    void aFeedRefusedByADeadSessionIsNotCarriedIntoTheNextOne() {
        var printer = droppedMidBackoff();
        printer.feed(Flux.just("G28")).onErrorResume(ignored -> Mono.empty()).subscribe();

        backoff.advanceTimeBy(Duration.ofMinutes(1));
        assertTrue(printer.connection().block().state().isLinked());

        assertFalse(wire.stream().anyMatch(line -> line.contains("G28")),
                "a block for a dead session reached the next one: " + wire);
    }

    /** A cool-down for a dropped session is refused by the aggregate and never reaches the next wire. */
    @Test
    void aCoolDownForASessionThatHasEndedIsRefusedAndNotCarriedForward() {
        var printer = droppedMidBackoff();

        StepVerifier.create(printer.handle(new CoolDown(UUID.randomUUID())))
                .assertNext(outcome -> OutcomeAssertions.assertRefused(Refusal.WRONG_STATE, outcome))
                .verifyComplete();

        backoff.advanceTimeBy(Duration.ofMinutes(1));
        assertTrue(printer.connection().block().state().isLinked());
        assertFalse(wire.stream().anyMatch(line -> line.contains("M107") || line.contains("M104")
                        || line.contains("M140") || line.contains("G92") || line.contains("G1 E")),
                "a cool-down for a dead session reached the next one: " + wire);
    }

    @Test
    void aCardUploadIntoASessionThatHasEndedIsRefused() {
        var printer = droppedMidBackoff();

        StepVerifier.create(printer.uploadToCard(Flux.just("M28 A.GCO", "G28", "M29")))
                .expectError(PrinterReactor.SessionEnded.class)
                .verify(Duration.ofSeconds(5));
    }

    @Test
    void aLineTypedAtASessionThatHasEndedIsAnsweredAsNotSent() {
        var printer = droppedMidBackoff();

        assertFalse(printer.sendRaw("M105"), "the console was told a line went out that never could");
    }

    @Test
    void theNextSessionTakesAFeedAsUsual() {
        var printer = droppedMidBackoff();
        backoff.advanceTimeBy(Duration.ofMinutes(1));
        assertTrue(printer.connection().block().state().isLinked());

        var refused = new AtomicInteger();
        printer.feed(Flux.just("G28")).subscribe(ignored -> {
        }, error -> refused.incrementAndGet());

        assertEquals(0, refused.get());
        assertTrue(wire.stream().anyMatch(line -> line.contains("G28")), "the feed reached the new wire: " + wire);
    }
}
