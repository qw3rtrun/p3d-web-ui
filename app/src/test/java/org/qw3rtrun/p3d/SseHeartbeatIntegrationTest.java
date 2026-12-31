package org.qw3rtrun.p3d;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.Disposable;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Issue #241: every long-lived stream writes something while nothing happens, so a client that has
 * gone is found out on the next write and its subscription let go.
 *
 * <p>The three streams - {@code /api-farm/stream}, {@code /api-printer/{id}/stream} and
 * {@code /api-printer/{id}/terminal/stream} - wrote only on events, and the quiet case is the
 * ordinary one: a registered machine nobody dialled says nothing at all after its opening snapshot.
 * The heartbeat is an SSE <em>comment</em> ({@code :heartbeat}), which {@code EventSource} ignores,
 * so no page needs to know about it; the test profile runs it at 1 s ({@code p3d.sse.heartbeat})
 * where production uses 15 s.
 *
 * <p>The frames are read as {@code ServerSentEvent<String>} rather than through {@link Events},
 * which decodes only {@code data} - the comment is exactly the part {@link Events} cannot see, and
 * that it cannot is also why the heartbeat costs the rest of this suite nothing.
 *
 * <p><strong>Letting a client go is observed in the log</strong>, on
 * {@link UnknownPrinterIntegrationTest}'s precedent: nothing over HTTP says whether the server still
 * holds a subscription, and {@code FarmEvents} logs {@code a farm-wide subscriber detached (cancel)}
 * when one is cancelled. On localhost that test is green without the heartbeat too - closing the
 * client sends a FIN, which reactor-netty reads as the connection gone. The case the heartbeat exists
 * for, a peer that vanished without one, cannot be staged portably here; the heartbeat's own
 * virtual-time tests in {@code :frontend:web-ui} are its proof, and this test pins that cancellation
 * reaches the farm's subscription at all.
 *
 * <p>The slow-subscriber half of #241 - a farm subscriber that falls more than its backlog behind is
 * completed rather than silently short of events - is {@code CatchUpTest}'s and
 * {@code FarmEventsTest}'s subject in {@code :backend:core}: falling 1024 events behind over a real
 * socket needs the TCP buffers on both sides full first, which is minutes of a test doing nothing.
 */
@ExtendWith(OutputCaptureExtension.class)
class SseHeartbeatIntegrationTest extends FarmIntegrationTest {

    /** Several intervals at the test profile's 1 s, so a loaded build agent is not a red. */
    private static final Duration A_FEW_BEATS = Duration.ofSeconds(5);

    private static final String DETACHED = "a farm-wide subscriber detached (cancel)";

    @Test
    void theFarmStreamBeatsWhileNothingHappens() {
        try (var frames = frames("/api-farm/stream")) {
            frames.awaitHeartbeat();
        }
    }

    @Test
    void aMachineNobodyDialledBeatsOnItsOwnStreamAfterTheSnapshot() {
        var printer = machine(MockPrinter.marlin());
        var id = register("quiet, never dialled", printer);

        try (var frames = frames("/api-printer/" + id + "/stream")) {
            await(() -> "the opening snapshot, then a heartbeat (saw " + frames.seen + ")",
                    A_FEW_BEATS, () -> frames.dataBeforeFirstHeartbeat() > 0);
        }
        assertEquals(0, printer.sessions(), "watching a machine must never dial it");
    }

    @Test
    void aMachineNobodyDialledBeatsOnItsTerminalStream() {
        var printer = machine(MockPrinter.marlin());
        var id = register("quiet console", printer);

        try (var frames = frames("/api-printer/" + id + "/terminal/stream")) {
            frames.awaitHeartbeat();
        }
        assertEquals(0, printer.sessions(), "watching a console must never dial it");
    }

    @Test
    void aDashboardThatGoesAwayIsLetGoWithinOneInterval(CapturedOutput output) {
        var before = occurrences(output.getAll(), DETACHED);
        var frames = frames("/api-farm/stream");
        frames.awaitHeartbeat();

        frames.close();

        await(() -> "the farm to let the closed dashboard go: \"" + DETACHED + "\" logged "
                        + (occurrences(output.getAll(), DETACHED) - before) + " more time(s)",
                Duration.ofSeconds(2), () -> occurrences(output.getAll(), DETACHED) > before);
    }

    private static int occurrences(String text, String line) {
        int count = 0;
        for (int at = text.indexOf(line); at >= 0; at = text.indexOf(line, at + line.length())) {
            count++;
        }
        return count;
    }

    private Frames frames(String uri) {
        return new Frames(uri);
    }

    /** Every frame of one stream as it arrived, comments included - what {@link Events} discards. */
    private final class Frames implements AutoCloseable {

        private final List<ServerSentEvent<String>> seen = new CopyOnWriteArrayList<>();
        private final Disposable subscription;

        private Frames(String uri) {
            var body = farm.get().uri(uri)
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .exchange()
                    .expectStatus().isOk()
                    .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {
                    })
                    .getResponseBody();
            this.subscription = body.subscribe(seen::add, failure -> {
                // a stream ending when its machine is released is not this test's failure.
            });
        }

        void awaitHeartbeat() {
            await(() -> "an SSE comment frame (saw " + seen + ")", A_FEW_BEATS,
                    () -> seen.stream().anyMatch(Frames::isHeartbeat));
        }

        /** How many data frames came before the first heartbeat, or -1 while there is none. */
        int dataBeforeFirstHeartbeat() {
            int data = 0;
            for (var frame : seen) {
                if (isHeartbeat(frame)) {
                    return data;
                }
                if (frame.data() != null) {
                    data++;
                }
            }
            return -1;
        }

        private static boolean isHeartbeat(ServerSentEvent<String> frame) {
            return frame.comment() != null && frame.data() == null;
        }

        @Override
        public void close() {
            subscription.dispose();
        }
    }
}
