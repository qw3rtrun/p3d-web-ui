package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.test.publisher.PublisherProbe;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Issue #241: every SSE endpoint writes a {@code :heartbeat} comment while nothing happens, so a
 * client that has gone is found out on the next write, and the beat ends with the stream it wraps.
 */
class SseHeartbeatTest {

    private static final Duration EVERY = Duration.ofSeconds(15);

    private static SseHeartbeat heartbeat() {
        return new SseHeartbeat(EVERY, VirtualTimeScheduler.get());
    }

    private static boolean isBeat(ServerSentEvent<?> frame) {
        return "heartbeat".equals(frame.comment()) && frame.data() == null
                && frame.event() == null && frame.id() == null;
    }

    @Test
    void anIdleStreamBeatsEveryInterval() {
        StepVerifier.withVirtualTime(() -> heartbeat().beat(Flux.<String>never()))
                .expectSubscription()
                .expectNoEvent(EVERY.minusMillis(1))
                .thenAwait(Duration.ofMillis(1))
                .assertNext(frame -> assertEquals(true, isBeat(frame), "not a bare comment: " + frame))
                .expectNoEvent(EVERY.minusMillis(1))
                .thenAwait(Duration.ofMillis(1))
                .assertNext(frame -> assertEquals(true, isBeat(frame)))
                .thenCancel()
                .verify(Duration.ofSeconds(5));
    }

    // the data frame on the wire must stay byte-identical to an unwrapped Flux<T>: data and nothing else.
    @Test
    void eventsPassThroughAsBareDataFrames() {
        StepVerifier.withVirtualTime(() -> heartbeat().beat(Flux.just("a", "b")))
                .assertNext(frame -> assertBareData("a", frame))
                .assertNext(frame -> assertBareData("b", frame))
                .verifyComplete();
    }

    private static void assertBareData(String expected, ServerSentEvent<String> frame) {
        assertEquals(expected, frame.data());
        assertNull(frame.comment());
        assertNull(frame.event());
        assertNull(frame.id());
        assertNull(frame.retry());
    }

    // a finished stream (farm shutdown #87, a released machine, a subscriber that fell behind)
    // closes the response rather than beating for ever.
    @Test
    void theBeatEndsWithTheEvents() {
        StepVerifier.withVirtualTime(() -> heartbeat().beat(Mono.<String>never().timeout(Duration.ofSeconds(20),
                        Mono.empty(), VirtualTimeScheduler.get())))
                .expectSubscription()
                .thenAwait(EVERY)
                .assertNext(frame -> assertEquals(true, isBeat(frame)))
                .thenAwait(Duration.ofSeconds(5))
                .expectComplete()
                .verify(Duration.ofSeconds(5));
    }

    @Test
    void anErrorEndsTheBeatToo() {
        StepVerifier.withVirtualTime(() -> heartbeat().beat(Mono.<String>error(new IllegalStateException("gone"))
                        .delaySubscription(Duration.ofSeconds(20), VirtualTimeScheduler.get())))
                .expectSubscription()
                .thenAwait(EVERY)
                .assertNext(frame -> assertEquals(true, isBeat(frame)))
                .thenAwait(Duration.ofSeconds(5))
                .expectErrorMessage("gone")
                .verify(Duration.ofSeconds(5));
    }

    // WebFlux cancels the body publisher when a write fails - the only way a vanished client is
    // ever noticed - and that has to reach the subscription the server is holding.
    @Test
    void aClientThatGoesAwayCancelsTheUpstreamWithinOneInterval() {
        PublisherProbe<String> probe = PublisherProbe.of(Flux.never());

        StepVerifier.withVirtualTime(() -> heartbeat().beat(probe.flux()))
                .expectSubscription()
                .thenAwait(EVERY)
                .assertNext(frame -> assertEquals(true, isBeat(frame)))
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        probe.assertWasCancelled();
    }
}
