package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.api.jobs.Job;
import org.qw3rtrun.p3d.api.jobs.JobOutcome;
import org.qw3rtrun.p3d.api.jobs.JobProgress;
import org.qw3rtrun.p3d.api.jobs.JobRequirements;
import org.qw3rtrun.p3d.api.jobs.JobService;
import org.qw3rtrun.p3d.api.jobs.JobState;
import org.qw3rtrun.p3d.frontend.security.PrinterApiKeyAuthentication;
import org.reactivestreams.Publisher;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OctoPrint emulation's own contract - issue #181, the third piece.
 *
 * <p>Bound to the controller rather than to a context, like {@code MachineSpecBindingTest}: the
 * filter chain in front of it is {@code OctoPrintSecurityTest}'s subject, and what is under test
 * here is what a slicer's multipart body <em>becomes</em> - which file is stored, which machine the
 * job lands on, and whether it prints.
 *
 * <p>The machine is written into the reactive security context by a {@code WebFilter} rather than
 * taken from a path or a parameter, because that is the only way the real request carries it:
 * {@code PrinterApiKeyWebFilter} resolved it from the {@code X-Api-Key} header and there is no
 * printer id in any of these URIs.
 */
class OctoPrintControllerTest {

    private static final UUID MACHINE = UUID.randomUUID();
    private static final UUID ANOTHER_MACHINE = UUID.randomUUID();
    private static final UUID FILE = UUID.randomUUID();
    private static final UUID JOB = UUID.randomUUID();

    private static final GcodeFile STORED = new GcodeFile(FILE, "benchy.gcode", null,
            "0".repeat(64), 7, 1, LocalDateTime.of(2026, 12, 3, 12, 0), SliceInfo.unknown(), false);

    /** What the fake store was handed. */
    private final AtomicReference<String> storedAs = new AtomicReference<>();
    private final ByteArrayOutputStream storedBytes = new ByteArrayOutputStream();

    /** What the fake queue was asked, in order. */
    private final List<String> asked = new ArrayList<>();
    private final AtomicReference<JobRequirements> queuedWith = new AtomicReference<>();
    private final AtomicReference<UUID> assignedTo = new AtomicReference<>();

    /** Overridden by the one test about a queue that refuses. */
    private final AtomicReference<JobOutcome> queueAnswers = new AtomicReference<>();

    /** What {@code forMachine(MACHINE)} answers - set by the two stub-endpoint tests. */
    private final AtomicReference<List<Job>> machineJobs = new AtomicReference<>(List.of());

    /** Which thread the blocking queue was called on - see the two tests at the end. */
    private final AtomicReference<String> queueCalledOn = new AtomicReference<>();

    private Job job(JobState state) {
        return job(state, JobProgress.none());
    }

    private Job job(JobState state, JobProgress progress) {
        return new Job(JOB, FILE, STORED.name(), MACHINE, state, null,
                LocalDateTime.of(2026, 12, 3, 12, 0), null, null, progress,
                JobRequirements.any());
    }

    /** Half done by bytes, a minute in - so a minute left, by straight extrapolation. */
    private static final JobProgress HALFWAY = new JobProgress(12, 2, 500, 1000, null,
            LocalDateTime.of(2026, 12, 3, 12, 0), LocalDateTime.of(2026, 12, 3, 12, 1));

    private GcodeFileService files() {
        return new GcodeFileService() {
            @Override
            public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
                return Flux.from(content)
                        .doOnNext(chunk -> {
                            var bytes = new byte[chunk.remaining()];
                            chunk.get(bytes);
                            storedBytes.write(bytes, 0, bytes.length);
                        })
                        .then(Mono.fromSupplier(() -> {
                            storedAs.set(name);
                            return STORED;
                        }));
            }

            @Override
            public Optional<GcodeFile> fetch(UUID id) {
                throw new UnsupportedOperationException("the OctoPrint surface reads no file rows");
            }

            @Override
            public Stream<GcodeFile> fetchAll() {
                throw new UnsupportedOperationException("the OctoPrint surface lists no files");
            }

            @Override
            public Publisher<ByteBuffer> read(UUID id) {
                throw new UnsupportedOperationException("the OctoPrint surface reads no content");
            }

            @Override
            public FileOutcome delete(UUID id) {
                throw new UnsupportedOperationException("the OctoPrint surface deletes nothing");
            }
        };
    }

    private JobService jobs() {
        return new JobService() {
            @Override
            public JobOutcome queue(UUID fileId, JobRequirements requires) {
                asked.add("queue " + fileId);
                queueCalledOn.set(Thread.currentThread().getName());
                queuedWith.set(requires);
                return queueAnswers.get() == null
                        ? new JobOutcome.Done(job(JobState.QUEUED)) : queueAnswers.get();
            }

            @Override
            public JobOutcome assign(UUID jobId, UUID machineId) {
                asked.add("assign " + jobId);
                assignedTo.set(machineId);
                return new JobOutcome.Done(job(JobState.ASSIGNED));
            }

            @Override
            public JobOutcome start(UUID jobId) {
                asked.add("start " + jobId);
                return new JobOutcome.Done(job(JobState.RUNNING));
            }

            @Override
            public List<Job> forMachine(UUID machineId) {
                asked.add("forMachine " + machineId);
                queueCalledOn.set(Thread.currentThread().getName());
                return MACHINE.equals(machineId) ? machineJobs.get() : List.of();
            }

            @Override
            public JobOutcome unassign(UUID jobId, String reason) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome pause(UUID jobId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome resume(UUID jobId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome complete(UUID jobId, JobProgress finalReading) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome fail(UUID jobId, String reason, JobProgress finalReading) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome cancel(UUID jobId, String reason) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JobOutcome blocked(UUID jobId, String why) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Job> queued() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<Job> fetch(UUID jobId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<Job> fetchAll() {
                throw new UnsupportedOperationException();
            }
        };
    }

    private WebTestClient client() {
        var authentication = new PrinterApiKeyAuthentication(MACHINE);
        return WebTestClient.bindToController(new OctoPrintController(files(), jobs()))
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)))
                .build();
    }

    private BodyInserters.MultipartInserter upload(String... fields) {
        var body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource("G28 ;x".getBytes()) {
            @Override
            public String getFilename() {
                return "benchy.gcode";
            }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        for (int i = 0; i < fields.length; i += 2) {
            body.part(fields[i], fields[i + 1]).contentType(MediaType.TEXT_PLAIN);
        }
        return BodyInserters.fromMultipartData(body.build());
    }

    // ---------------------------------------------------------------- the probe

    /**
     * All three slicers probe this before they will offer the printer at all, and PrusaSlicer's
     * check is that {@code text} begins with the word {@code OctoPrint}.
     */
    @Test
    void theVersionProbeIdentifiesAsOctoPrint() {
        client().get().uri("/octoprint/api/version")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.api").isEqualTo("0.1")
                .jsonPath("$.server").exists()
                .jsonPath("$.text").value(text -> assertTrue(
                        String.valueOf(text).startsWith("OctoPrint"),
                        "a slicer tests the connection by reading this prefix: " + text));
    }

    // ---------------------------------------------------------------- the upload

    /**
     * The whole feature in one assertion set: the bytes reach the store under the slicer's own
     * filename, and the job is queued, given to <strong>the machine the key named</strong> and
     * started - never to {@link #ANOTHER_MACHINE}, which is the failure a per-printer credential
     * exists to prevent.
     */
    @Test
    void anUploadAskingToPrintIsStoredQueuedAndStartedOnTheKeysOwnMachine() {
        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("print", "true"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.done").isEqualTo(true)
                .jsonPath("$.effectivePrint").isEqualTo(true)
                .jsonPath("$.effectiveSelect").isEqualTo(false)
                .jsonPath("$.files.local.name").isEqualTo("benchy.gcode")
                .jsonPath("$.files.local.origin").isEqualTo("local");

        assertEquals("benchy.gcode", storedAs.get());
        assertEquals("G28 ;x", storedBytes.toString());
        assertEquals(List.of("queue " + FILE, "assign " + JOB, "start " + JOB), asked);
        assertEquals(MACHINE, assignedTo.get(), "the key names the machine, and nothing else may");
        assertEquals(MACHINE, queuedWith.get().machineId(),
                "and the job is pinned to it, so a scheduler pass that gets there first cannot "
                        + "hand it to a different printer");
    }

    /**
     * <strong>An upload that did not ask for a print queues nothing at all</strong>, and that is a
     * decision rather than a shortcut: in this farm, queueing a job <em>is</em> asking for it to
     * run. {@code FarmScheduler.onJobStateChanged} hears the {@code JobStateChanged} that
     * {@code queue} publishes and its pass both assigns and starts, so a job queued "but not
     * started" starts anyway, within milliseconds, on whichever machine is idle. There is no
     * held-back state to represent "in the library, not printing" - the library is the file store,
     * which is exactly where this upload stops.
     */
    @Test
    void anUploadThatDidNotAskToPrintIsStoredAndNotQueued() {
        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("select", "true"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.done").isEqualTo(true)
                .jsonPath("$.effectivePrint").isEqualTo(false)
                .jsonPath("$.effectiveSelect").isEqualTo(true);

        assertEquals("benchy.gcode", storedAs.get());
        assertEquals(List.of(), asked, "nothing may reach the queue, or the farm prints it unasked");
    }

    /** And an explicit {@code print=false} is the same thing, not a different one. */
    @Test
    void printFalseIsTheSameAsNoPrintAtAll() {
        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("print", "false"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.effectivePrint").isEqualTo(false);

        assertEquals(List.of(), asked);
    }

    /**
     * A slicer picks whichever spelling it likes, and OctoPrint's own
     * {@code valid_boolean_trues} is {@code [True, "true", "yes", "y", "1"]} - so the difference
     * between {@code 1} and {@code true} must not be the difference between a print and a file
     * sitting in the library. Not verified against a live slicer; see the report.
     */
    @Test
    void theTruthyFormValuesAreOctoPrintsOwn() {
        for (var truthy : List.of("true", "TRUE", "1", "yes", "y")) {
            asked.clear();
            client().post().uri("/octoprint/api/files/local")
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(upload("print", truthy))
                    .exchange()
                    .expectStatus().isCreated();

            assertEquals(List.of("queue " + FILE, "assign " + JOB, "start " + JOB), asked,
                    "'" + truthy + "' must start the print");
        }
    }

    // ---------------------------------------------------------------- and what it refuses

    /**
     * A body with no {@code file} part is <strong>400</strong>. It is the one refusal this surface
     * decides for itself rather than through {@link Outcomes}, because it is not about a machine or
     * a record at all - there is nothing to store, so there is no state anything could be in.
     * Asserted as a status and not merely as "not 2xx": a 500 would be this layer letting an
     * {@code orElseThrow} out of a handler, which is how the farm used to answer a file it did not
     * hold.
     */
    @Test
    void anUploadWithNoFilePartIsABadRequestAndNotAServerError() {
        var body = new MultipartBodyBuilder();
        body.part("print", "true").contentType(MediaType.TEXT_PLAIN);

        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").exists();

        assertNull(storedAs.get(), "and nothing was stored on the way to deciding that");
        assertEquals(List.of(), asked);
    }

    /**
     * A part named {@code file} with no filename is not a file - the multipart reader gives back a
     * form field for it - and that must read as the same 400 rather than as a
     * {@code ClassCastException} out of a handler.
     */
    @Test
    void aFilePartWithNoFilenameIsABadRequestToo() {
        var body = new MultipartBodyBuilder();
        body.part("file", "G28").contentType(MediaType.TEXT_PLAIN);

        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isBadRequest();
    }

    /**
     * A refusal from the queue comes back as <strong>the farm's own refusal</strong>, through
     * {@link Outcomes}, rather than as a second status mapping invented for slicers. A slicer shows
     * the response body as text, and the farm's sentence is the useful text.
     */
    @Test
    void aRefusedQueueComesBackAsTheFarmsOwnRefusal() {
        queueAnswers.set(new JobOutcome.Refused(JOB, null, null,
                "there is no file 00000000-0000-0000-0000-000000000000 to print"));

        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("print", "true"))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.reason").value(reason -> assertTrue(
                        String.valueOf(reason).contains("no file"), String.valueOf(reason)));

        assertEquals(List.of("queue " + FILE), asked, "and nothing was assigned or started");
    }

    /** The same, for a job that was somewhere else by the time it was assigned - 409, not 404. */
    @Test
    void aJobThatMovedUnderTheUploadIsAConflict() {
        queueAnswers.set(new JobOutcome.Refused(JOB, JobState.CANCELLED, JobState.ASSIGNED,
                "a CANCELLED job cannot become ASSIGNED"));

        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("print", "true"))
                .exchange()
                .expectStatus().isEqualTo(409);
    }

    /** A client that puts a path in front of the filename gets the last segment stored, not a path. */
    @Test
    void aFilenameCarryingADirectoryIsStoredUnderItsLastSegment() {
        var body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource("G28".getBytes()) {
            @Override
            public String getFilename() {
                return "../../etc/benchy.gcode";
            }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);

        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isCreated();

        assertEquals("benchy.gcode", storedAs.get());
    }

    // ---------------------------------------------------------------- the two polls

    /**
     * Both stubs are scoped to the key's own machine and read <strong>one</strong> thing - the
     * queue - so a slicer polling them costs one query and builds no printer runtime. Reading the
     * live connection state or a temperature would mean {@code PrinterControl}, whose every method
     * goes through {@code PrinterReactorManager.openReactor}, and that <em>creates</em> a runtime:
     * two threads, a sink and a dial, for a machine nobody asked to connect.
     */
    @Test
    void theJobPollSaysNothingIsPrintingWhenNothingIs() {
        client().get().uri("/octoprint/api/job")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("Operational")
                .jsonPath("$.job.file.name").doesNotExist()
                .jsonPath("$.progress.completion").doesNotExist();

        assertEquals(List.of("forMachine " + MACHINE), asked);
    }

    /**
     * And describes the machine's own running job when there is one, from the checkpoint the job
     * already carries - approximate while a job runs, as {@code JobProgress} says, and no number
     * here is invented.
     */
    @Test
    void theJobPollDescribesTheMachinesOwnRunningJob() {
        machineJobs.set(List.of(job(JobState.RUNNING, HALFWAY)));

        client().get().uri("/octoprint/api/job")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("Printing")
                .jsonPath("$.job.file.name").isEqualTo("benchy.gcode")
                .jsonPath("$.job.file.origin").isEqualTo("local")
                .jsonPath("$.progress.completion").isEqualTo(50.0)
                .jsonPath("$.progress.filepos").isEqualTo(500)
                .jsonPath("$.progress.printTime").isEqualTo(60)
                .jsonPath("$.progress.printTimeLeft").isEqualTo(60);
    }

    @Test
    void thePrinterPollReportsReadyWhenNothingIsPrinting() {
        client().get().uri("/octoprint/api/printer")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state.text").isEqualTo("Operational")
                .jsonPath("$.state.flags.printing").isEqualTo(false)
                .jsonPath("$.state.flags.paused").isEqualTo(false)
                .jsonPath("$.state.flags.ready").isEqualTo(true)
                .jsonPath("$.state.flags.error").isEqualTo(false)
                .jsonPath("$.sd.ready").isEqualTo(false);
    }

    @Test
    void thePrinterPollReportsPrintingWhileAJobRuns() {
        machineJobs.set(List.of(job(JobState.RUNNING, HALFWAY)));

        client().get().uri("/octoprint/api/printer")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state.text").isEqualTo("Printing")
                .jsonPath("$.state.flags.printing").isEqualTo(true)
                .jsonPath("$.state.flags.ready").isEqualTo(false);
    }

    /** A paused job is {@code Paused} and not {@code Printing} - the two flags are separate. */
    @Test
    void thePrinterPollReportsAPausedJobAsPaused() {
        machineJobs.set(List.of(job(JobState.PAUSED, HALFWAY)));

        client().get().uri("/octoprint/api/printer")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state.text").isEqualTo("Paused")
                .jsonPath("$.state.flags.paused").isEqualTo(true)
                .jsonPath("$.state.flags.printing").isEqualTo(false);
    }

    /**
     * A job the machine has finished is not the job it is doing. Without this the stub would report
     * a week-old {@code COMPLETED} print as the current one for ever, since {@code forMachine}
     * answers with a machine's whole history.
     */
    @Test
    void aFinishedJobIsNotReportedAsTheCurrentOne() {
        machineJobs.set(List.of(job(JobState.COMPLETED, HALFWAY)));

        client().get().uri("/octoprint/api/job")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("Operational")
                .jsonPath("$.job.file.name").doesNotExist();
    }

    // ---------------------------------------------------------------- the temp file it leaves

    /**
     * <strong>Every part is deleted when the upload is over, on both paths.</strong> This is the
     * one resource a multipart upload creates that the request's own end does not reclaim:
     * {@code spring.webflux.multipart.max-in-memory-size} is 256 KiB, so a sliced part is written
     * to a {@code .multipart} temp file under a {@code spring-multipart-*} directory, and
     * <em>reading</em> that part's content does not remove it - {@code Part#delete} is the only
     * thing that does (measured in {@code DefaultParts.FileContent#delete}, Spring 7.0.9). Without
     * this, every slicer upload would leave a second copy of the file on disk for ever.
     *
     * <p>Driven through the handler rather than over HTTP because what is asserted is a call on the
     * {@code Part} contract, and the real multipart reader is the thing being stood in for.
     */
    @Test
    void everyPartIsReleasedWhenTheUploadIsOver() {
        var file = new RecordingPart("file", "benchy.gcode");
        var stray = new RecordingPart("userdata", null);

        var response = new OctoPrintController(files(), jobs())
                .upload(Flux.just(file, stray))
                .contextWrite(ReactiveSecurityContextHolder
                        .withAuthentication(new PrinterApiKeyAuthentication(MACHINE)))
                .block();

        assertEquals(201, response.getStatusCode().value());
        assertTrue(file.deleted.get(), "the file part's temp file must be deleted");
        assertTrue(stray.deleted.get(), "and so must every other part's");
    }

    /** Including when the body was refused, which is when nothing else would have touched them. */
    @Test
    void everyPartIsReleasedWhenTheUploadIsRefused() {
        var stray = new RecordingPart("userdata", null);

        var response = new OctoPrintController(files(), jobs())
                .upload(Flux.just(stray))
                .block();

        assertEquals(400, response.getStatusCode().value());
        assertTrue(stray.deleted.get());
    }

    // ---------------------------------------------------------------- off the event loop

    /**
     * {@code BlockingBoundaryTest}'s claim, for this controller's own two blocking paths. Asserted
     * on the thread the queue was called from rather than on the shape of the code, because
     * {@code Mono.fromSupplier} with no {@code subscribeOn} reads as asynchronous and is not - a
     * {@code Mono} is lazy, so its supplier runs on whoever subscribed, which under WebFlux is a
     * netty event loop. (It is here and not in {@code BlockingBoundaryTest} because that class has
     * no {@code JobService} fake and this one does; see the report.)
     */
    @Test
    void queueingAPrintRunsOffTheCallersThread() {
        client().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(upload("print", "true"))
                .exchange()
                .expectStatus().isCreated();

        assertRanOffTheCallersThread();
    }

    @Test
    void theJobPollRunsOffTheCallersThread() {
        client().get().uri("/octoprint/api/job").exchange().expectStatus().isOk();

        assertRanOffTheCallersThread();
    }

    private void assertRanOffTheCallersThread() {
        var thread = queueCalledOn.get();
        assertTrue(thread != null && thread.startsWith("boundedElastic"),
                "the print queue is blocking JDBC and was called on '" + thread
                        + "' - it has to be scheduled onto boundedElastic");
    }

    /** A {@link FilePart} that records whether anything released it. */
    private static final class RecordingPart implements FilePart {

        private final String name;
        private final String filename;
        private final AtomicBoolean deleted = new AtomicBoolean();

        private RecordingPart(String name, String filename) {
            this.name = name;
            this.filename = filename;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String filename() {
            return filename;
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.EMPTY;
        }

        @Override
        public Flux<DataBuffer> content() {
            return Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("G28 ;x".getBytes()));
        }

        @Override
        public Mono<Void> delete() {
            return Mono.fromRunnable(() -> deleted.set(true));
        }

        @Override
        public Mono<Void> transferTo(Path dest) {
            return Mono.error(new UnsupportedOperationException("nothing here transfers a part"));
        }
    }
}
