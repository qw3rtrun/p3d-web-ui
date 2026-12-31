package org.qw3rtrun.p3d.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.jobs.Job;
import org.qw3rtrun.p3d.api.jobs.JobFeedCompleted;
import org.qw3rtrun.p3d.api.jobs.JobFeedFailed;
import org.qw3rtrun.p3d.api.jobs.JobOutcome;
import org.qw3rtrun.p3d.api.jobs.JobProgress;
import org.qw3rtrun.p3d.api.jobs.JobRequirements;
import org.qw3rtrun.p3d.api.jobs.JobService;
import org.qw3rtrun.p3d.api.jobs.JobState;
import org.qw3rtrun.p3d.api.jobs.JobStateChanged;
import org.qw3rtrun.p3d.api.model.ConnectionDetails;
import org.qw3rtrun.p3d.api.msg.BlocksAbandoned;
import org.qw3rtrun.p3d.api.msg.EventMessage;
import org.qw3rtrun.p3d.terminal.GSender;
import org.qw3rtrun.p3d.terminal.TerminalManager;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A feed's two watchers survive their {@code updates()} stream being ended under them (#241).
 * {@link CatchUp} completes a subscriber that falls its backlog behind, and a watcher is not a
 * browser that reconnects - so without a resubscription it stops guarding the job in silence.
 *
 * <p>The reactor, its aggregate, its outbox and {@link CatchUp} are the production objects; the
 * aggregate's thread is a real single-thread executor the test can <em>hold</em>, which is the one
 * condition under which a watcher falls behind: everything emitted while it is held queues for the
 * watcher, and past {@code 256 + 256} (CatchUp's backlog plus {@code publishOn}'s prefetch) the
 * stream is ended and whatever was emitted in the meantime is gone. That gap is where each test
 * puts the event the watcher must not miss.
 */
class JobFeederStreamGapTest {

    /** Comfortably past CatchUp's 256 plus publishOn's 256, so each watcher's stream overflows. */
    private static final int FLOOD = 1200;

    private final UUID jobId = UUID.randomUUID();
    private final UUID fileId = UUID.randomUUID();
    private final UUID machineId = UUID.randomUUID();

    private final List<Object> published = new CopyOnWriteArrayList<>();
    private final ExecutorService pool = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "p3d-printer-" + machineId));
    private final Scheduler executor = Schedulers.fromExecutorService(pool);
    private final PrinterState printer = new PrinterState(machineId);

    /** Subscribers of {@code updates()} attached right now, and how many subscriptions there ever were. */
    private final AtomicInteger watching = new AtomicInteger();
    private final AtomicInteger subscriptions = new AtomicInteger();

    private final PrinterReactor reactor = new PrinterReactor(
            new TerminalManager(new ConnectionDetails("localhost", 8099)), printer,
            event -> {
            },
            ConnectionPolicy.standard(), executor, Schedulers.immediate(), Schedulers.immediate()) {

        @Override
        public Mono<Void> feed(Publisher<String> blocks) {
            return Flux.from(blocks).then();
        }

        @Override
        public Flux<EventMessage> updates() {
            return super.updates()
                    .doOnSubscribe(subscription -> {
                        subscriptions.incrementAndGet();
                        watching.incrementAndGet();
                    })
                    .doFinally(signal -> watching.decrementAndGet());
        }
    };

    private final PrinterReactorManager reactors =
            new PrinterReactorManager(new PrinterDirectory(), uuid -> printer, event -> {
            }) {
                @Override
                public PrinterReactor runtimeOf(UUID uuid) {
                    return machineId.equals(uuid) ? reactor : null;
                }
            };

    private final Sinks.Many<ByteBuffer> file = Sinks.many().unicast().onBackpressureBuffer();

    private final JobFeeder feeder = new JobFeeder(reactors, new OneFile(), new NoQueue(), published::add);

    @BeforeEach
    void aJobIsFeedingOnALinkedMachine() {
        onTheAggregatesThread(() -> printer.onOnline(new GSender(block -> {
        })));
        feeder.onJobStarted(new JobStateChanged(jobId, fileId, JobState.ASSIGNED, JobState.RUNNING,
                machineId, null, LocalDateTime.now()));
        file.tryEmitNext(ByteBuffer.wrap("G21\nG90\n".getBytes(StandardCharsets.UTF_8)));
        drain();
        assertEquals(2, watching.get(), "the premise: both watchers are attached");
    }

    @AfterEach
    void releaseTheThread() {
        pool.shutdownNow();
    }

    // ------------------------------------------------------------------ the link

    @Test
    void aLinkThatDroppedAndCameBackWhileTheWatcherWasBehindStillFailsTheJob() {
        var release = holdTheAggregatesThread();
        flood();
        printer.onOffline("the socket closed");
        printer.onOnline(new GSender(block -> {
        }));
        release.countDown();

        // the resubscription's snapshot says IDLE - only the session count tells the two apart
        var failed = awaitFailure();
        assertTrue(failed.reason().contains("came back"), failed.reason());
    }

    @Test
    void aLinkStillDownWhenTheWatcherResubscribesFailsTheJob() {
        var release = holdTheAggregatesThread();
        flood();
        printer.onOffline("the socket closed");
        release.countDown();

        var failed = awaitFailure();
        assertTrue(failed.reason().contains("connection"), failed.reason());
    }

    @Test
    void aLinkThatDropsAfterAGapStillFailsTheJob() {
        overflowWithNothingInTheGap();

        onTheAggregatesThread(() -> printer.onOffline("the socket closed"));

        var failed = awaitFailure();
        assertTrue(failed.reason().contains("connection"), failed.reason());
    }

    // ------------------------------------------------------------------ abandoned blocks

    @Test
    void blocksAbandonedWhileTheWatcherWasBehindStillFailTheJob() {
        var release = holdTheAggregatesThread();
        flood();
        printer.onEvent(new BlocksAbandoned(15, 3));
        release.countDown();

        var failed = awaitFailure();
        assertTrue(failed.reason().contains("abandoned"), failed.reason());
    }

    @Test
    void blocksAbandonedAfterAGapStillFailTheJob() {
        overflowWithNothingInTheGap();

        onTheAggregatesThread(() -> printer.onEvent(new BlocksAbandoned(15, 3)));

        var failed = awaitFailure();
        assertTrue(failed.reason().contains("abandoned"), failed.reason());
    }

    // ------------------------------------------------------------------ the controls

    // without this, "fail on a gap" would be satisfied by failing every job that fell behind
    @Test
    void aGapThatHidNothingResubscribesAndLetsTheJobComplete() {
        overflowWithNothingInTheGap();

        assertEquals(List.of(), failures(), "nothing was lost in the gap: " + published);
        file.tryEmitComplete();
        await().atMost(Duration.ofSeconds(5)).until(() -> !completions().isEmpty());
        await().atMost(Duration.ofSeconds(5)).until(() -> watching.get() == 0);
    }

    @Test
    void aFeedThatStopsIsNotWatchedAgain() {
        var release = holdTheAggregatesThread();
        flood();
        feeder.onJobStopped(new JobStateChanged(jobId, fileId, JobState.RUNNING, JobState.PAUSED,
                machineId, null, LocalDateTime.now()));
        int before = subscriptions.get();
        release.countDown();
        drain();
        drain();

        assertEquals(0, watching.get(), "a stopped feed holds no watcher");
        assertEquals(before, subscriptions.get(), "and nothing resubscribed after the stop");
        assertEquals(List.of(), failures());
    }

    @Test
    void aStoppedReactorIsNotResubscribedTo() {
        reactor.stop();

        await().atMost(Duration.ofSeconds(5)).until(() -> watching.get() == 0);
        int settled = subscriptions.get();
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .until(() -> subscriptions.get() == settled);
        assertEquals(2, settled, "each watcher subscribed once and was not resubscribed to a stopped reactor");
    }

    // the guard against a stream that keeps ending: bounded, and the bound fails the job rather
    // than leaving it unwatched
    @Test
    void aWatcherThatKeepsFallingBehindFailsTheJobRatherThanGivingUpInSilence() {
        for (int gap = 0; gap < JobFeeder.MAX_GAPS; gap++) {
            overflowWithNothingInTheGap();
        }
        assertEquals(List.of(), failures(), "up to the bound, a gap that hid nothing costs nothing");

        var release = holdTheAggregatesThread();
        flood();
        release.countDown();

        var failed = awaitFailure();
        assertTrue(failed.reason().contains("can no longer vouch"), failed.reason());
    }

    // ------------------------------------------------------------------ the machinery

    /** Overflows both watchers with nothing worth seeing in the gap, and waits until both are back. */
    private void overflowWithNothingInTheGap() {
        int before = subscriptions.get();
        var release = holdTheAggregatesThread();
        flood();
        release.countDown();
        await().atMost(Duration.ofSeconds(5))
                .until(() -> subscriptions.get() == before + 2 && watching.get() == 2);
        drain();
    }

    /** What a busy machine says while its thread is held: replies the aggregate just passes on. */
    private void flood() {
        for (int i = 0; i < FLOOD; i++) {
            printer.onEvent("echo " + i);
        }
    }

    private CountDownLatch holdTheAggregatesThread() {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        executor.schedule(() -> {
            held.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        return release;
    }

    private void onTheAggregatesThread(Runnable task) {
        var done = new CountDownLatch(1);
        executor.schedule(() -> {
            try {
                task.run();
            } finally {
                done.countDown();
            }
        });
        try {
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private void drain() {
        onTheAggregatesThread(() -> {
        });
    }

    private JobFeedFailed awaitFailure() {
        await().atMost(Duration.ofSeconds(5)).until(() -> !failures().isEmpty());
        drain();
        assertEquals(1, failures().size(), "one failure, however many watchers saw it: " + failures());
        assertEquals(List.of(), completions());
        return failures().getFirst();
    }

    private List<JobFeedFailed> failures() {
        return published.stream().filter(JobFeedFailed.class::isInstance).map(JobFeedFailed.class::cast).toList();
    }

    private List<JobFeedCompleted> completions() {
        return published.stream().filter(JobFeedCompleted.class::isInstance).map(JobFeedCompleted.class::cast).toList();
    }

    // ------------------------------------------------------------------ the collaborators

    private final class OneFile implements GcodeFileService {

        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<GcodeFile> fetch(UUID id) {
            return fileId.equals(id)
                    ? Optional.of(new GcodeFile(fileId, "gap.gcode", null, "hash", 8, 2,
                    LocalDateTime.now(), null, false))
                    : Optional.empty();
        }

        @Override
        public Stream<GcodeFile> fetchAll() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Publisher<ByteBuffer> read(UUID id) {
            return file.asFlux();
        }

        @Override
        public FileOutcome delete(UUID id) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class NoQueue implements JobService {

        private UnsupportedOperationException notAsked() {
            return new UnsupportedOperationException("JobFeeder does not call this");
        }

        @Override
        public JobOutcome queue(UUID fileId, JobRequirements requires) {
            throw notAsked();
        }

        @Override
        public JobOutcome assign(UUID jobId, UUID machineId) {
            throw notAsked();
        }

        @Override
        public JobOutcome unassign(UUID jobId, String reason) {
            throw notAsked();
        }

        @Override
        public JobOutcome start(UUID jobId) {
            throw notAsked();
        }

        @Override
        public JobOutcome pause(UUID jobId) {
            throw notAsked();
        }

        @Override
        public JobOutcome resume(UUID jobId) {
            throw notAsked();
        }

        @Override
        public JobOutcome complete(UUID jobId, JobProgress finalReading) {
            throw notAsked();
        }

        @Override
        public JobOutcome fail(UUID jobId, String reason, JobProgress finalReading) {
            throw notAsked();
        }

        @Override
        public JobOutcome cancel(UUID jobId, String reason) {
            throw notAsked();
        }

        @Override
        public JobOutcome blocked(UUID jobId, String why) {
            throw notAsked();
        }

        @Override
        public List<Job> queued() {
            throw notAsked();
        }

        @Override
        public Optional<Job> fetch(UUID jobId) {
            throw notAsked();
        }

        @Override
        public List<Job> fetchAll() {
            throw notAsked();
        }

        @Override
        public List<Job> forMachine(UUID machineId) {
            throw notAsked();
        }
    }
}
