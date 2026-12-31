package org.qw3rtrun.p3d.core;

import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.util.concurrent.Queues;

import java.util.function.Supplier;

/**
 * A snapshot of where things are, then everything that happens next - with nothing in between lost.
 *
 * <p>The live stream is subscribed <em>before</em> the snapshot is taken, which is the whole point:
 * the obvious {@code Flux.concat(snapshot, live)} subscribes live only once the snapshot completes,
 * so an event emitted between the two is in neither - a stale connection state on an idle printer,
 * possibly forever. Subscribing first instead buffers what arrives meanwhile and delivers it after,
 * at the cost of a much smaller failure: a value the snapshot already covers can arrive once more,
 * or an older value flash before the newer one. Nothing is ever missing, and the last thing a
 * subscriber sees is current.
 *
 * <p>The buffer is bounded and ends the stream (#241): a subscriber that falls {@code backlog}
 * messages behind is completed at once - its unread backlog discarded, its feed disposed - rather
 * than shorted one message and left stale. Every caller opens with a snapshot, so completion is the
 * resync: a browser's {@code EventSource} reconnects to a 200 that ended and is re-seeded, and a
 * {@code resync} event would only have queued behind the backlog of a client that stopped reading.
 * Feeding the buffer from the live stream is single-producer by the Reactive Streams rules (a
 * publisher never signals one subscriber from two threads at once), so {@code tryEmitNext} on the
 * unicast sink cannot collide with itself; {@code takeUntilOther} serialises the overflow signal
 * with the main stream, and its {@code onComplete} needs no demand.
 */
@Slf4j
final class CatchUp {

    private CatchUp() {
    }

    /**
     * @param what     what this stream is, for the overflow warning
     * @param snapshot built per subscriber, after the live stream is already being listened to
     * @param live     the stream every subscriber shares; it should not replay anything itself
     * @param backlog  how many live messages one subscriber may fall behind before its stream is ended;
     *                 {@code Queues.get} floors it at 8 and rounds it up to a power of two
     */
    static <T> Flux<T> snapshotThenLive(String what, Supplier<? extends Publisher<T>> snapshot,
                                        Flux<T> live, int backlog) {
        return Flux.defer(() -> {
            Sinks.Many<T> buffer = Sinks.many().unicast().onBackpressureBuffer(Queues.<T>get(backlog).get());
            Sinks.Empty<Void> behind = Sinks.empty();
            Disposable.Swap feed = Disposables.swap();
            feed.update(live.subscribe(
                    message -> {
                        if (buffer.tryEmitNext(message) == Sinks.EmitResult.FAIL_OVERFLOW
                                && behind.tryEmitEmpty().isSuccess()) {
                            log.warn("{}: a subscriber fell {} messages behind, so its stream is ended"
                                    + " - it reconnects to a fresh snapshot", what, backlog);
                            feed.dispose();
                        }
                    },
                    buffer::tryEmitError,
                    buffer::tryEmitComplete));
            return Flux.concat(snapshot.get(), buffer.asFlux())
                    .takeUntilOther(behind.asMono())
                    .doFinally(signal -> feed.dispose());
        });
    }
}
