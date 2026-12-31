package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A snapshot, then the live stream, and nothing that happened in between is lost.
 */
class CatchUpTest {

    private final Sinks.Many<String> live = Sinks.many().multicast().directBestEffort();

    // the case the obvious Flux.concat(snapshot, live) gets wrong: the event fires while the
    // snapshot builds, before concat would have subscribed live; here it is listening already.
    @Test
    void anEventDuringTheSnapshotArrivesAfterIt() {
        var stream = CatchUp.snapshotThenLive("test", () -> {
            live.tryEmitNext("during");
            return Flux.just("snapshot");
        }, live.asFlux(), 16);

        StepVerifier.create(stream.take(2))
                .expectNext("snapshot", "during")
                .verifyComplete();
    }

    @Test
    void liveEventsFollowTheSnapshot() {
        var stream = CatchUp.snapshotThenLive("test", () -> Flux.just("a", "b"), live.asFlux(), 16);

        StepVerifier.create(stream.take(3))
                .expectNext("a", "b")
                .then(() -> live.tryEmitNext("c"))
                .expectNext("c")
                .verifyComplete();
    }

    /** The end of the live stream is the end of the subscriber's - a deleted printer's browser is let go. */
    @Test
    void theLiveStreamEndingEndsIt() {
        var stream = CatchUp.snapshotThenLive("test", () -> Flux.just("a"), live.asFlux(), 16);

        StepVerifier.create(stream)
                .expectNext("a")
                .then(live::tryEmitComplete)
                .verifyComplete();
    }

    /** A subscriber that leaves takes its feed with it, so the shared sink does not keep it. */
    @Test
    void leavingStopsListening() {
        var stream = CatchUp.snapshotThenLive("test", () -> Flux.just("a"), live.asFlux(), 16);

        StepVerifier.create(stream.take(1)).expectNext("a").verifyComplete();

        assertEquals(0, live.currentSubscriberCount());
    }

    // nothing is requested past the snapshot, so a backlog of 8 overflows on the ninth live message
    // (8, not 4: Queues.get floors a bound at 8 and rounds it up to a power of two). The subscriber is ended at once - none of the five is delivered, even once demand
    // returns - so its browser reconnects to a fresh snapshot; and its feed is let go.
    @Test
    void aSubscriberThatFallsBehindIsEndedRatherThanShorted() {
        var stream = CatchUp.snapshotThenLive("test", () -> Flux.just("a"), live.asFlux(), 8);

        StepVerifier.create(stream, 1)
                .expectNext("a")
                .then(() -> {
                    for (int i = 0; i < 9; i++) {
                        live.tryEmitNext("live-" + i);
                    }
                })
                .thenRequest(Long.MAX_VALUE)
                .expectComplete()
                .verify(Duration.ofSeconds(5));

        assertEquals(0, live.currentSubscriberCount());
    }

    @Test
    void aSubscriberThatKeepsUpIsNeverEnded() {
        var stream = CatchUp.snapshotThenLive("test", Flux::<String>empty, live.asFlux(), 4);

        StepVerifier.create(stream)
                .then(() -> {
                    for (int i = 0; i < 20; i++) {
                        assertEquals(Sinks.EmitResult.OK, live.tryEmitNext("live-" + i));
                    }
                })
                .expectNextCount(20)
                .expectNoEvent(Duration.ofMillis(50))
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        assertEquals(0, live.currentSubscriberCount());
    }
}
