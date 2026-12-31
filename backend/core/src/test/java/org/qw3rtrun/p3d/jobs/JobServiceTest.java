package org.qw3rtrun.p3d.jobs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.FileReferences;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.api.jobs.Job;
import org.qw3rtrun.p3d.api.jobs.JobFeedCompleted;
import org.qw3rtrun.p3d.api.jobs.JobFeedFailed;
import org.qw3rtrun.p3d.api.jobs.JobOutcome;
import org.qw3rtrun.p3d.api.jobs.JobProgress;
import org.qw3rtrun.p3d.api.jobs.JobProgressed;
import org.qw3rtrun.p3d.api.jobs.JobRequirements;
import org.qw3rtrun.p3d.api.jobs.JobService;
import org.qw3rtrun.p3d.api.jobs.JobState;
import org.qw3rtrun.p3d.api.jobs.JobStateChanged;
import org.qw3rtrun.p3d.api.msg.MDeletedEvent;
import org.qw3rtrun.p3d.jobs.service.JobRepository;
import org.qw3rtrun.p3d.jobs.service.JobServiceImpl;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.modulith.events.CompletedEventPublications;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The queue, against the <strong>real Liquibase schema</strong>.
 *
 * <p>The file store is stubbed rather than booted: this module depends on
 * {@code GcodeFileService}, an interface in {@code api}, and the point of that is being able to
 * stand the queue up without the module behind it. What is <em>not</em> stubbed is the database -
 * an entity and a changeset disagreeing is the failure worth catching here.
 */
@SpringBootTest
class JobServiceTest {

    @SpringBootApplication
    static class TestApp {
    }

    /** A file store with a couple of files in it and no bytes anywhere. */
    static class StubFiles implements GcodeFileService {
        final ConcurrentHashMap<UUID, GcodeFile> held = new ConcurrentHashMap<>();

        GcodeFile add(String name) {
            var file = new GcodeFile(UUID.randomUUID(), name, null, UUID.randomUUID().toString(),
                    1024, 42, LocalDateTime.now(), SliceInfo.unknown(), false);
            held.put(file.id(), file);
            return file;
        }

        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            throw new UnsupportedOperationException("the queue never stores a file");
        }

        @Override
        public Optional<GcodeFile> fetch(UUID id) {
            return Optional.ofNullable(held.get(id));
        }

        @Override
        public Stream<GcodeFile> fetchAll() {
            return held.values().stream();
        }

        @Override
        public Publisher<ByteBuffer> read(UUID id) {
            throw new UnsupportedOperationException("the queue never reads a file");
        }

        @Override
        public FileOutcome delete(UUID id) {
            held.remove(id);
            return FileOutcome.deleted(id);
        }

        /** Run as the hold is let go - where the real store's delete would get its turn. */
        volatile Consumer<UUID> onRelease;

        @Override
        public <T> Optional<T> withFile(UUID id, java.util.function.Function<GcodeFile, T> use) {
            var answer = fetch(id).map(use);
            var hook = onRelease;
            if (hook != null) {
                hook.accept(id);
            }
            return answer;
        }
    }

    /**
     * Catches what the queue announces. A plain listener, so it sees events synchronously and on
     * whichever thread did the work - which also makes it the probe for <em>where</em> that work
     * ran, since {@link JobStateChanged} is published from inside the transaction that moved the
     * job.
     */
    static class Announcements {
        final List<JobStateChanged> heard = new ArrayList<>();
        final List<JobStateChanged> fromAThreadThatCannotBlock = new CopyOnWriteArrayList<>();

        /**
         * A seam for the contention tests: an announcement is published from inside the
         * transaction that moved the job and before it commits, so this is the one point at which
         * a test can get another writer in between a transition's read and its write.
         */
        volatile Consumer<JobStateChanged> alsoDo;

        @EventListener
        void on(JobStateChanged event) {
            heard.add(event);
            if (Schedulers.isInNonBlockingThread()) {
                fromAThreadThatCannotBlock.add(event);
            }
            var hook = alsoDo;
            if (hook != null) {
                hook.accept(event);
            }
        }
    }

    @TestConfiguration
    static class Config {
        @Bean
        StubFiles stubFiles() {
            return new StubFiles();
        }

        @Bean
        Announcements announcements() {
            return new Announcements();
        }
    }

    @Autowired
    private JobService jobs;

    @Autowired
    private JobServiceImpl roster;

    @Autowired
    private StubFiles files;

    @Autowired
    private Announcements announcements;

    @Autowired
    private ApplicationEventPublisher publisher;

    @Autowired
    private TransactionTemplate transactions;

    /** Needed to hold a transaction open at the exact point {@code blocked} and {@code onProgress} hold one - see the concurrent-write section at the foot of this class. */
    @Autowired
    private JobRepository repo;

    @Autowired
    private CompletedEventPublications completed;

    @Autowired
    private FileReferences references;

    @AfterEach
    void disarmTheHook() {
        announcements.alsoDo = null;
        files.onRelease = null;
    }

    /** #240: every job that has not finished holds its file, named in the reason; a finished one holds nothing. */
    @Test
    void aFileIsHeldByEveryJobThatHasNotFinishedWithIt() {
        var job = queued("held.gcode");
        var hold = references.holdOn(job.fileId()).orElseThrow();
        assertEquals(job.id(), hold.holder());
        assertTrue(hold.reason().contains(job.id().toString()) && hold.reason().contains("QUEUED"),
                hold.reason());

        done(jobs.assign(job.id(), UUID.randomUUID()));
        assertTrue(references.holdOn(job.fileId()).isPresent(), "ASSIGNED holds it");
        done(jobs.start(job.id()));
        assertTrue(references.holdOn(job.fileId()).isPresent(), "RUNNING holds it");
        done(jobs.pause(job.id()));
        assertTrue(references.holdOn(job.fileId()).isPresent(), "PAUSED holds it");

        done(jobs.cancel(job.id(), "test"));
        assertTrue(references.holdOn(job.fileId()).isEmpty(), "a finished job holds nothing");
    }

    /**
     * The job is committed before the store lets go of the file, so a delete waiting on that hold
     * sees it. Read through a new transaction: an annotation's transaction would still be open here,
     * and joining it would see the uncommitted row.
     */
    @Test
    void aQueuedJobIsCommittedBeforeTheFileIsLetGo() {
        var file = files.add("committed.gcode");
        var seen = new java.util.concurrent.atomic.AtomicBoolean();
        var separately = new TransactionTemplate(transactions.getTransactionManager());
        separately.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        files.onRelease = id -> seen.set(Boolean.TRUE.equals(
                separately.execute(tx -> references.holdOn(id).isPresent())));

        // the two-argument verb: the one-argument default calls it on the target, past the proxy, so
        // it could not tell a template's transaction from an annotation's
        done(jobs.queue(file.id(), JobRequirements.any()));

        assertTrue(seen.get(), "the job was not committed while the file was still held");
    }

    private Job queued(String name) {
        var file = files.add(name);
        var outcome = jobs.queue(file.id());
        return assertInstanceOf(JobOutcome.Done.class, outcome).job();
    }

    private static Job done(JobOutcome outcome) {
        return assertInstanceOf(JobOutcome.Done.class, outcome).job();
    }

    private static JobOutcome.Refused refused(JobOutcome outcome) {
        return assertInstanceOf(JobOutcome.Refused.class, outcome);
    }

    @Test
    void aQueuedJobCarriesTheFileItWillPrint() {
        var job = queued("benchy.gcode");

        assertNotNull(job.id());
        assertEquals(JobState.QUEUED, job.state());
        assertEquals("benchy.gcode", job.fileName());
        assertNull(job.machineId(), "nothing has been chosen yet");
        assertNull(job.startedAt());
        assertNull(job.finishedAt());
    }

    /** A job pointing at no file is refused at the queue rather than at the printer. */
    @Test
    void queueingAFileThatDoesNotExistIsRefused() {
        var refusal = refused(jobs.queue(UUID.randomUUID()));

        assertTrue(refusal.reason().contains("no file"), refusal.reason());
    }

    @Test
    void theHappyPathRunsAllTheWayThrough() {
        var machine = UUID.randomUUID();
        var job = queued("happy.gcode");

        assertEquals(JobState.ASSIGNED, done(jobs.assign(job.id(), machine)).state());
        var running = done(jobs.start(job.id()));
        assertEquals(JobState.RUNNING, running.state());
        assertNotNull(running.startedAt());

        var finished = done(jobs.complete(job.id()));
        assertEquals(JobState.COMPLETED, finished.state());
        assertNotNull(finished.finishedAt());
        assertEquals(machine, finished.machineId());
    }

    // an illegal move is a value, not an exception or a constraint violation from the database -
    // plan item C2's first done-when (the usual cause is a user clicking Pause as the last line is
    // acknowledged).
    @Test
    void anIllegalTransitionIsRefusedWithWhereTheJobActuallyIs() {
        var job = queued("illegal.gcode");

        var refusal = refused(jobs.pause(job.id()));

        assertEquals(job.id(), refusal.jobId());
        assertEquals(JobState.QUEUED, refusal.state(), "where it really is");
        assertEquals(JobState.PAUSED, refusal.attempted());
        assertTrue(refusal.reason().contains("QUEUED"), refusal.reason());

        assertEquals(JobState.QUEUED, jobs.fetch(job.id()).orElseThrow().state(),
                "and the refusal changed nothing");
    }

    @Test
    void anUnknownJobIsRefusedRatherThanThrowing() {
        var id = UUID.randomUUID();

        var refusal = refused(jobs.start(id));

        assertEquals(id, refusal.jobId());
        assertNull(refusal.state(), "there is no state, because there is no job");
    }

    /** Nothing leaves a terminal state, so a finished job absorbs every further request. */
    @Test
    void aFinishedJobRefusesEverything() {
        var job = queued("finished.gcode");
        jobs.assign(job.id(), UUID.randomUUID());
        jobs.start(job.id());
        jobs.complete(job.id());

        refused(jobs.pause(job.id()));
        refused(jobs.cancel(job.id(), "too late"));
        refused(jobs.fail(job.id(), "too late"));
        refused(jobs.start(job.id()));

        assertEquals(JobState.COMPLETED, jobs.fetch(job.id()).orElseThrow().state());
    }

    /** A pause and resume does not make the job look as though it started twice. */
    @Test
    void resumingDoesNotMoveTheStartTime() {
        var job = queued("paused.gcode");
        jobs.assign(job.id(), UUID.randomUUID());
        var started = done(jobs.start(job.id()));

        var persistedStart = jobs.fetch(job.id()).orElseThrow().startedAt();

        jobs.pause(job.id());
        jobs.resume(job.id());

        var afterResume = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.RUNNING, afterResume.state());
        assertEquals(persistedStart, afterResume.startedAt());
        assertNotNull(started.startedAt());
    }

    @Test
    void cancellingKeepsTheReasonOnTheJob() {
        var job = queued("doomed.gcode");

        var cancelled = done(jobs.cancel(job.id(), "the operator changed their mind"));

        assertEquals(JobState.CANCELLED, cancelled.state());
        assertEquals("the operator changed their mind", cancelled.reason());
        assertNotNull(cancelled.finishedAt());
    }

    /** Back in the queue means back to nobody's machine. */
    @Test
    void unassigningClearsTheMachine() {
        var job = queued("returned.gcode");
        jobs.assign(job.id(), UUID.randomUUID());

        var back = done(jobs.unassign(job.id(), "the machine was busy after all"));

        assertEquals(JobState.QUEUED, back.state());
        assertNull(back.machineId(), "a queued job that still claimed a machine would be assigned twice");
    }

    /** Every transition announces itself, and the announcement says what it did to the machine. */
    @Test
    void everyTransitionIsAnnounced() {
        var machine = UUID.randomUUID();
        announcements.heard.clear();

        var job = queued("announced.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        jobs.complete(job.id());

        var mine = announcements.heard.stream().filter(e -> job.id().equals(e.jobId())).toList();
        assertEquals(List.of(JobState.QUEUED, JobState.ASSIGNED, JobState.RUNNING, JobState.COMPLETED),
                mine.stream().map(JobStateChanged::to).toList());
        assertTrue(mine.getFirst().isNew(), "the first one is the job appearing, not moving");
        assertTrue(mine.getLast().releasedAMachine(), "and the last one hands the printer back");
        assertTrue(mine.getLast().finished());
    }

    /** A refused move announces nothing, because nothing happened. */
    @Test
    void aRefusedTransitionAnnouncesNothing() {
        var job = queued("quiet.gcode");
        announcements.heard.clear();

        jobs.pause(job.id());

        assertEquals(List.of(), announcements.heard);
    }

    // a deleted machine releases what it was holding: an assigned job can go to another printer with
    // nothing lost, but a running one fails, since a second machine starting from line one would
    // print over a partly-consumed file.
    @Test
    void aDeletedMachineReleasesItsAssignedJobAndFailsItsRunningOne() {
        var machine = UUID.randomUUID();
        var waiting = queued("waiting.gcode");
        var printing = queued("printing.gcode");
        jobs.assign(waiting.id(), machine);
        jobs.assign(printing.id(), machine);
        jobs.start(printing.id());

        // published inside a transaction: @ApplicationModuleListener is @TransactionalEventListener
        // and drops an event published outside one, which is the whole point - durable only with a
        // commit to tie it to.
        transactions.executeWithoutResult(status ->
                publisher.publishEvent(new MDeletedEvent(machine, LocalDateTime.now())));

        // awaited, since the same annotation makes it @Async - the delete returns before the queue
        // reacts, keeping one module's transaction out of another's.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var wasWaiting = jobs.fetch(waiting.id()).orElseThrow();
            assertEquals(JobState.QUEUED, wasWaiting.state());
            assertNull(wasWaiting.machineId());

            var wasPrinting = jobs.fetch(printing.id()).orElseThrow();
            assertEquals(JobState.FAILED, wasPrinting.state());
            assertTrue(wasPrinting.reason().contains("removed"), wasPrinting.reason());
        });
    }

    /**
     * The event publication registry is doing its job - C2's second done-when. A durable listener
     * means Modulith writes a row inside the publishing transaction and marks it complete when the
     * listener returns, which is what makes delivery at-least-once across a commit. Asserted on
     * {@code CompletedEventPublications} rather than by counting rows, since what matters is that
     * the publication was completed - an incomplete one is exactly what gets replayed next start.
     */
    @Test
    void aDurableEventIsRegisteredAndCompleted() {
        var machine = UUID.randomUUID();
        var job = queued("registered.gcode");
        jobs.assign(job.id(), machine);

        transactions.executeWithoutResult(status ->
                publisher.publishEvent(new MDeletedEvent(machine, LocalDateTime.now())));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals(JobState.QUEUED, jobs.fetch(job.id()).orElseThrow().state(),
                    "the listener ran");
            assertTrue(completed.findAll().stream()
                            .anyMatch(p -> p.getEvent() instanceof MDeletedEvent deleted
                                    && machine.equals(deleted.getMachineId())),
                    "the registry recorded this publication and marked it complete");
        });
    }

    // plan item C4's second done-when: a job half printed when the process died should say so
    // rather than starting from nothing.
    @Test
    void progressIsCheckpointedAndReadBack() {
        var machine = UUID.randomUUID();
        var job = queued("progress.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());

        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(4200, 3, 150_000, 1_000_000, 12,
                        LocalDateTime.now().minusMinutes(2), LocalDateTime.now())));

        var read = jobs.fetch(job.id()).orElseThrow().progress();
        assertEquals(4200, read.blocksSent());
        assertEquals(4197, read.blocksAccepted(), "three were still in the send window");
        assertEquals(150_000, read.bytesSent());
        assertEquals(12, read.layer());
        assertEquals(0.15, read.fraction(), 0.0001);
    }

    // the timer and a stop race by construction, so readings can arrive out of order; the rule
    // against progress going backwards is a comparison rather than a state check, since the exact
    // reading at a pause arrives after the job has left RUNNING.
    @Test
    void aStaleCheckpointLosesToTheOneAlreadyRecorded() {
        var machine = UUID.randomUUID();
        var job = queued("late-progress.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(100, 0, 1000, 10_000, 1,
                        LocalDateTime.now(), LocalDateTime.now())));
        jobs.cancel(job.id(), "stopped");

        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(40, 0, 400, 10_000, 1,
                        LocalDateTime.now(), LocalDateTime.now())));

        var read = jobs.fetch(job.id()).orElseThrow().progress();
        assertEquals(100, read.blocksSent(), "the stale reading must not pull progress backwards");
    }

    // the half the first version got wrong: the timer's readings are up to a second stale, so
    // throwing away the accurate final one made a paused job restart thousands of blocks early.
    @Test
    void theExactReadingTakenAtAPauseIsKept() {
        var machine = UUID.randomUUID();
        var job = queued("exact-pause.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(38419, 0, 500_000, 8_000_000, 95,
                        LocalDateTime.now(), LocalDateTime.now())));
        jobs.pause(job.id());

        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(41996, 0, 546_000, 8_000_000, 104,
                        LocalDateTime.now(), LocalDateTime.now())));

        assertEquals(41996, jobs.fetch(job.id()).orElseThrow().progress().blocksSent(),
                "a resume would otherwise restart 3,577 blocks early");
    }

    /** A job that never ran reports nothing rather than zero-of-zero. */
    @Test
    void aJobThatNeverRanHasNoProgress() {
        var job = queued("never-run.gcode");

        var read = jobs.fetch(job.id()).orElseThrow().progress();
        assertEquals(0, read.blocksSent());
        assertNull(read.at());
    }

    // plan item C5's "the honest first version": the feed lived in memory and the restart took it,
    // so a job left RUNNING would hold its printer forever and claim a cold machine is mid-part.
    @Test
    void aJobThatWasPrintingWhenTheProcessDiedIsFailed() {
        var machine = UUID.randomUUID();
        var job = queued("interrupted.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(7400, 2, 90_000, 500_000, 18,
                        LocalDateTime.now(), LocalDateTime.now())));

        roster.failWhatTheRestartInterrupted();

        var after = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.FAILED, after.state());
        assertTrue(after.reason().contains("7400"), after.reason());
        assertEquals(7400, after.progress().blocksSent(),
                "and the position survives, because a better recovery starts from it");
    }

    // the useful half of the same rule: its machine is still connected and hot (the farm redials at
    // startup), and the block it stopped at is in the checkpoint.
    @Test
    void aPausedJobSurvivesARestart() {
        var machine = UUID.randomUUID();
        var job = queued("paused-over-restart.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(5000, 0, 60_000, 500_000, 10,
                        LocalDateTime.now(), LocalDateTime.now())));
        jobs.pause(job.id());

        roster.failWhatTheRestartInterrupted();

        var after = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.PAUSED, after.state(), "a paused job is not an interrupted one");
        assertEquals(5000, after.progress().blocksSent(), "and it knows where to pick up");
    }

    /** Nothing to reconcile is not an error, and is the normal case. */
    @Test
    void aRestartWithNothingPrintingDoesNothing() {
        var job = queued("quiet-restart.gcode");

        roster.failWhatTheRestartInterrupted();

        assertEquals(JobState.QUEUED, jobs.fetch(job.id()).orElseThrow().state());
    }

    /** The listing is newest first, and a machine's own jobs are a narrower question. */
    @Test
    void jobsCanBeListedWholeOrPerMachine() {
        var machine = UUID.randomUUID();
        var mine = queued("mine.gcode");
        var theirs = queued("theirs.gcode");
        jobs.assign(mine.id(), machine);

        var forMachine = jobs.forMachine(machine).stream().map(Job::id).toList();
        assertTrue(forMachine.contains(mine.id()));
        assertTrue(!forMachine.contains(theirs.id()));
        assertTrue(jobs.fetchAll().size() >= 2);
    }

    // --- where a feed outcome is written down -----------------------------------------------
    //
    // Both tests below report the outcome from Schedulers.parallel(), whose workers carry the same
    // NonBlocking marker a reactor-netty event loop does. That is the thread a feed that runs out
    // of file actually reports on, and the probe is the thread the write ran on rather than
    // whether it ran at all - H2 would happily serve JDBC from an event loop, which is the whole
    // reason this had no symptom.

    /** A print that reaches the end of its file still reaches {@code COMPLETED}, and not from the thread that said so. */
    @Test
    void aFeedThatCompletesOnAnEventLoopIsWrittenDownOffIt() {
        var machine = UUID.randomUUID();
        var job = queued("off-the-loop.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        announcements.fromAThreadThatCannotBlock.clear();

        Schedulers.parallel().schedule(() -> publisher.publishEvent(
                new JobFeedCompleted(job.id(), machine, reading(96_152), LocalDateTime.now())));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(JobState.COMPLETED,
                jobs.fetch(job.id()).orElseThrow().state()));
        assertEquals(List.of(), mine(announcements.fromAThreadThatCannotBlock, job),
                "the transaction that finished the job must not run on the thread that reported it");
    }

    /** And the other way a feed ends. */
    @Test
    void aFeedThatFailsOnAnEventLoopIsWrittenDownOffIt() {
        var machine = UUID.randomUUID();
        var job = queued("broken-off-the-loop.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        announcements.fromAThreadThatCannotBlock.clear();

        Schedulers.parallel().schedule(() -> publisher.publishEvent(new JobFeedFailed(job.id(),
                machine, reading(1_204), "the connection went away", LocalDateTime.now())));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var after = jobs.fetch(job.id()).orElseThrow();
            assertEquals(JobState.FAILED, after.state());
            assertTrue(after.reason().contains("1204"), after.reason());
        });
        assertEquals(List.of(), mine(announcements.fromAThreadThatCannotBlock, job),
                "the transaction that failed the job must not run on the thread that reported it");
    }

    /** The exact end-of-feed reading a {@code JobFeedCompleted}/{@code JobFeedFailed} carries (#102). */
    private static JobProgress reading(long blocksSent) {
        return new JobProgress(blocksSent, 0, blocksSent * 11, blocksSent * 11, null,
                LocalDateTime.now().minusMinutes(5), LocalDateTime.now());
    }

    private static List<JobStateChanged> mine(List<JobStateChanged> all, Job job) {
        return all.stream().filter(event -> job.id().equals(event.jobId())).toList();
    }

    // --- two writers, one row ---------------------------------------------------------------
    //
    // The first two tests below hold one transaction open at the point a real caller holds one -
    // having read the job, before writing a field onto it - and move the job from another thread in
    // between. The third does the same the other way round, through the service, using the
    // announcement a transition publishes from inside its own transaction as the seam. The
    // interleaving is forced rather than hoped for in all three: the window is a few milliseconds
    // and a test that writes from two threads and hopes passes against the bug on nearly every run.

    /** Runs {@code body} in its own transaction on another thread, so the test can move the job while it is open. */
    private CompletableFuture<Void> inAnOpenTransaction(Runnable body) {
        return CompletableFuture.runAsync(() -> transactions.executeWithoutResult(status -> body.run()));
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /**
     * {@code FarmScheduler} decides a pass against {@link JobService#queued()} and then writes a
     * reason onto each job it could not place. That read is a snapshot, so an operator pressing
     * Assign in between leaves the pass writing onto a job that has moved - and the pass's write is
     * not a transition, which is exactly why it was not suspected.
     *
     * <p>Measured against {@code PrintJobIntegrationTest}: three runs, three failures, one test
     * each time, all of them {@code POST /api-jobs/{id}/start} answering
     * {@code {"state":"QUEUED","attempted":"RUNNING"}} four milliseconds after the log had recorded
     * {@code QUEUED -> ASSIGNED} for that job.
     *
     * <p>{@code @DynamicUpdate} (#97) narrowed what such a write carries, so that it stopped
     * dragging the {@code state} column along with it. {@code @Version} (#100) is the stronger
     * statement and the one asserted here: the write is refused outright, because the row its
     * reader saw is not the row it is writing to.
     */
    @Test
    void aReasonWrittenFromAStaleReadDoesNotUndoAnAssignmentMadeSince() {
        var machine = UUID.randomUUID();
        var job = queued("stale-pass.gcode");
        var read = new CountDownLatch(1);
        var assigned = new CountDownLatch(1);

        var pass = inAnOpenTransaction(() -> {
            var entity = repo.findById(job.id()).orElseThrow();
            assertEquals(JobState.QUEUED, entity.getState(), "the pass read a queued job");
            read.countDown();
            waitFor(assigned);
            entity.blocked("no machine is idle");
            repo.save(entity);
        });

        waitFor(read);
        assertEquals(JobState.ASSIGNED, done(jobs.assign(job.id(), machine)).state());
        assigned.countDown();

        var refused = assertThrows(CompletionException.class, pass::join);
        assertInstanceOf(OptimisticLockingFailureException.class, refused.getCause(),
                "a writer that was overtaken is refused rather than landing on top of the winner");

        var after = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.ASSIGNED, after.state(),
                "writing why a job could not be placed must not put it back in the queue - the"
                        + " reason is a field, and a row write that carries the state column with it"
                        + " undoes a transition nobody asked it to touch");
        assertEquals(machine, after.machineId(), "and the machine it was given goes with it");
    }

    /**
     * Two genuine transitions on one row. The other writer commits while this one is still open -
     * it has read {@code QUEUED} and decided, and has not yet written - which is the race
     * {@code @DynamicUpdate} explicitly does not close: both writers carry the {@code state}
     * column because moving the job is the whole of what they do.
     *
     * <p>The loser is told where the job actually went, in the same
     * {@code {"state":…,"attempted":…}} shape an illegal transition answers with, so there is one
     * failure shape for "the job was not in the state you thought" and
     * {@code Outcomes.of(JobOutcome)} turns both into a 409. Without {@code @Version} the losing
     * write lands, this test's {@code cancel} answers {@code Done}, and the assignment is gone with
     * no trace anywhere.
     */
    @Test
    void aTransitionThatLosesTheRaceIsRefusedWithWhereTheJobWent() {
        var machine = UUID.randomUUID();
        var job = queued("contended.gcode");

        announcements.alsoDo = event -> {
            if (!job.id().equals(event.jobId()) || event.to() != JobState.CANCELLED) {
                return;
            }
            announcements.alsoDo = null;
            inAnOpenTransaction(() -> {
                var entity = repo.findById(job.id()).orElseThrow();
                entity.moveTo(JobState.ASSIGNED, machine, null, LocalDateTime.now());
                repo.save(entity);
            }).join();
        };

        var refusal = refused(jobs.cancel(job.id(), "the operator changed their mind"));

        assertEquals(job.id(), refusal.jobId());
        assertEquals(JobState.ASSIGNED, refusal.state(), "where the job actually went");
        assertEquals(JobState.CANCELLED, refusal.attempted());

        var after = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.ASSIGNED, after.state(), "and the writer that won keeps its move");
        assertEquals(machine, after.machineId());
        assertNull(after.finishedAt(), "nothing about the cancellation reached the row");
    }

    /**
     * The same shape with a far shorter fuse: a checkpoint arrives about once a second for every
     * running printer, so a checkpoint whose transaction is still open when a pause commits is the
     * designed sequence, not an unlucky one. It is refused and dropped, which costs nothing: the
     * timer writes again a second later, and the reading that must not be lost - the exact one
     * taken when the feed stops - is published from inside the transition's own transaction and so
     * shares its persistence context instead of racing it.
     */
    @Test
    void aProgressCheckpointFromBeforeAPauseDoesNotPutTheJobBackToRunning() {
        var machine = UUID.randomUUID();
        var job = queued("stale-checkpoint.gcode");
        jobs.assign(job.id(), machine);
        jobs.start(job.id());
        var read = new CountDownLatch(1);
        var paused = new CountDownLatch(1);

        var checkpoint = inAnOpenTransaction(() -> {
            var entity = repo.findById(job.id()).orElseThrow();
            assertEquals(JobState.RUNNING, entity.getState(), "the checkpoint read a running job");
            read.countDown();
            waitFor(paused);
            entity.progressed(new JobProgress(1200, 3, 14_000, 500_000, 4,
                    LocalDateTime.now(), LocalDateTime.now()));
            repo.save(entity);
        });

        waitFor(read);
        assertEquals(JobState.PAUSED, done(jobs.pause(job.id())).state());
        paused.countDown();

        var refused = assertThrows(CompletionException.class, checkpoint::join);
        assertInstanceOf(OptimisticLockingFailureException.class, refused.getCause());

        var after = jobs.fetch(job.id()).orElseThrow();
        assertEquals(JobState.PAUSED, after.state(),
                "a job the operator paused must stay paused; a checkpoint records where it got to"
                        + " and decides nothing about whether it is still running");
        assertEquals(0, after.progress().blocksSent(), "the overtaken reading is dropped");

        // and nothing is lost for long: the next one is written against the row as it now is.
        publisher.publishEvent(new JobProgressed(job.id(), machine,
                new JobProgress(1200, 3, 14_000, 500_000, 4,
                        LocalDateTime.now(), LocalDateTime.now())));
        assertEquals(1200, jobs.fetch(job.id()).orElseThrow().progress().blocksSent());
    }
}
