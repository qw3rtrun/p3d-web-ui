package org.qw3rtrun.p3d.frontend;

import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;

/**
 * Every SSE endpoint's keep-alive (#241): a {@code :heartbeat} comment every
 * {@code p3d.sse.heartbeat} (15 s by default) while the stream is otherwise quiet. A stream that
 * writes only on events never writes to a dead client on an offline printer, so its subscription is
 * held for ever and a proxy closes the idle connection; a write is the only way WebFlux finds a
 * client gone, and it then cancels the body, which cancels the events here.
 *
 * <p>An event is a bare data frame - {@code data:{json}} and nothing else, byte-identical to an
 * unwrapped {@code Flux<T>} - and a comment is invisible to {@code EventSource}, so no page knows
 * this exists. The beat ends with the events, completion or error, so a finished stream (farm
 * shutdown #87, a released machine, a subscriber {@code CatchUp} ended for falling behind) closes
 * the response rather than beating on. A beat arriving with no demand is dropped: a write is already
 * pending, which is all the beat is for.
 */
@Component
public class SseHeartbeat {

    private final Duration every;
    private final Scheduler timer;

    @Autowired
    public SseHeartbeat(@Value("${p3d.sse.heartbeat:15s}") Duration every) {
        this(every, Schedulers.parallel());
    }

    SseHeartbeat(Duration every, Scheduler timer) {
        this.every = every;
        this.timer = timer;
    }

    public <T> Flux<ServerSentEvent<T>> beat(Publisher<T> events) {
        return Flux.from(events)
                .map(event -> ServerSentEvent.builder(event).build())
                .publish(data -> Flux.merge(data, Flux.interval(every, every, timer)
                        .onBackpressureDrop()
                        .map(tick -> ServerSentEvent.<T>builder().comment("heartbeat").build())
                        // the error itself reaches merge through data; this only stops the beat
                        .takeUntilOther(data.then().onErrorResume(failure -> Mono.empty()))));
    }
}
