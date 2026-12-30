package org.qw3rtrun.p3d.terminal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The silence watchdog (#228) on a {@code Sinks} wire and a virtual clock: it fires after the limit
 * once the link has proved it reports on its own, never while lines keep coming, and never on a link
 * that has not proved it - see {@link HostTerminal}'s javadoc for why that is the gate.
 */
class HostTerminalSilenceTest {

    private static final Duration LIMIT = Duration.ofSeconds(10);

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** An {@code M155 S1} tick, in the census's shape. */
    private static final String TICK = " T:25.00 /0.00 B:25.00 /0.00 @:0 B@:0";

    private final VirtualTimeScheduler clock = VirtualTimeScheduler.create();

    private final Sinks.Many<String> wire = Sinks.many().multicast().onBackpressureBuffer();

    private final AtomicInteger closes = new AtomicInteger();

    private final CountDownLatch closed = new CountDownLatch(1);

    /** What the outbound half ended with, and whether it had ended by the time the socket closed. */
    private final AtomicReference<Throwable> outboundError = new AtomicReference<>();

    private final AtomicReference<Throwable> outboundErrorAtClose = new AtomicReference<>();

    private HostTerminal terminal;

    @AfterEach
    void stopClock() {
        clock.dispose();
    }

    private HostTerminal started(Duration limit) {
        terminal = new HostTerminal(wire::asFlux, out -> Flux.from(out).then(), () -> {
            outboundErrorAtClose.set(outboundError.get());
            closes.incrementAndGet();
            closed.countDown();
        }, limit, clock);
        terminal.start(Flux.never()).subscribe(ignored -> {
        }, outboundError::set);
        return terminal;
    }

    private void receive(String line) {
        wire.tryEmitNext(line + "\n");
    }

    /** The {@code M115} answer's capability block, closed by its {@code ok}. */
    private void capabilities(boolean autoReportTemp) {
        receive("FIRMWARE_NAME:Marlin bugfix-2.1.x MACHINE_TYPE:MarlinSim EXTRUDER_COUNT:1");
        receive("Cap:AUTOREPORT_TEMP:" + (autoReportTemp ? 1 : 0));
        receive("Cap:EEPROM:1");
        receive("ok");
    }

    @Test
    void aSupervisedLinkThatFallsSilentIsClosedAfterTheLimit() throws InterruptedException {
        StepVerifier.withVirtualTime(() -> {
                    started(LIMIT);
                    capabilities(true);
                    receive(TICK);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .expectNoEvent(LIMIT.minusMillis(1))
                .thenAwait(Duration.ofMillis(1))
                .expectError(HostTerminal.LinkSilent.class)
                .verify(TIMEOUT);

        assertTrue(closed.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                "the socket must be closed too, or a session whose redial keeps failing holds it for ever");
        // Closing first completes reactor-netty's send, and PrinterReactor's zip of the two halves
        // then reads the drop as the peer hanging up - measured in :app before this ordering.
        assertInstanceOf(HostTerminal.LinkSilent.class, outboundErrorAtClose.get(),
                "the outbound must end with the same error, before the socket closes");
    }

    /** Every chunk restarts the clock, and the limit is counted from the last one. */
    @Test
    void aLinkThatKeepsTalkingIsNeverClosed() {
        StepVerifier.withVirtualTime(() -> {
                    started(LIMIT);
                    capabilities(true);
                    receive(TICK);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .expectNoEvent(Duration.ofSeconds(9)).then(() -> receive(TICK))
                .expectNoEvent(Duration.ofSeconds(9)).then(() -> receive("ok P15 B3"))
                // a partial line counts - the printer is talking, the line is merely not over
                .expectNoEvent(Duration.ofSeconds(9)).then(() -> wire.tryEmitNext(" T:25.0"))
                .expectNoEvent(Duration.ofSeconds(9)).then(() -> receive("0 /0.00 B:25.00 /0.00 @:0 B@:0"))
                .expectNoEvent(LIMIT.minusMillis(1))
                .thenAwait(Duration.ofMillis(1))
                .expectError(HostTerminal.LinkSilent.class)
                .verify(TIMEOUT);
    }

    /**
     * The quiet case: a firmware that says it can auto-report but has sent no report is not timed,
     * because silence there may just be an idle machine.
     */
    @Test
    void aLinkThatHasNotProvedItReportsIsNeverTimed() {
        StepVerifier.withVirtualTime(() -> {
                    started(LIMIT);
                    capabilities(true);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .expectNoEvent(Duration.ofHours(1))
                .thenCancel()
                .verify(TIMEOUT);
        assertEquals(0, closes.get());
    }

    /**
     * A bare temperature line without {@code Cap:AUTOREPORT_TEMP:1} is an {@code M109}'s progress,
     * not a heartbeat, and ends when the heating does.
     */
    @Test
    void aTemperatureLineFromAFirmwareWithoutAutoReportArmsNothing() {
        StepVerifier.withVirtualTime(() -> {
                    started(LIMIT);
                    capabilities(false);
                    receive(TICK);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .expectNoEvent(Duration.ofHours(1))
                .thenCancel()
                .verify(TIMEOUT);
        assertEquals(0, closes.get());
    }

    @Test
    void noLimitMeansNoWatchdog() {
        StepVerifier.withVirtualTime(() -> {
                    started(null);
                    capabilities(true);
                    receive(TICK);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .expectNoEvent(Duration.ofHours(1))
                .thenCancel()
                .verify(TIMEOUT);
        assertEquals(0, closes.get());
    }

    /** A session stopped on purpose takes its timer with it: one close, the stop's own. */
    @Test
    void aStoppedSessionIsNotClosedAgainByItsTimer() {
        StepVerifier.withVirtualTime(() -> {
                    started(LIMIT);
                    capabilities(true);
                    receive(TICK);
                    return terminal.messageFlux().ignoreElements();
                }, () -> clock, Long.MAX_VALUE)
                .expectSubscription()
                .then(() -> terminal.stop())
                .expectNoEvent(Duration.ofHours(1))
                .thenCancel()
                .verify(TIMEOUT);
        assertEquals(1, closes.get());
    }
}
