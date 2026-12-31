package org.qw3rtrun.p3d.frontend;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.files.FileTooLarge;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.jobs.Job;
import org.qw3rtrun.p3d.api.jobs.JobOutcome;
import org.qw3rtrun.p3d.api.jobs.JobRequirements;
import org.qw3rtrun.p3d.api.jobs.JobService;
import org.qw3rtrun.p3d.api.jobs.JobState;
import org.qw3rtrun.p3d.frontend.security.PrinterApiKeyAuthentication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ContentTooLargeException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Enough of OctoPrint's REST API that PrusaSlicer, OrcaSlicer and Cura can upload straight to one
 * machine - issue #181, third piece.
 *
 * <p><strong>No path here names a printer, because the key is the address.</strong> Every method
 * reads the machine out of the reactive security context, where {@code PrinterApiKeyWebFilter} put
 * it; a slicer profile for a farm of forty differs only by its token. This class therefore holds
 * exactly two collaborators - the file store and the print queue - and <em>deliberately not</em>
 * {@code PrinterControl}: every method there goes through
 * {@code PrinterReactorManager.openReactor}, which <em>creates</em> a runtime (two threads, a sink,
 * a dial), so reading a live connection state or a temperature for a poll would stand a printer up
 * for a slicer that is only looking. That is why {@code Flags.operational} and {@code Sd.ready} say
 * what they say.
 *
 * <p><strong>Multipart is the protocol's choice, not this layer's</strong> - the opposite of
 * {@code GcodeFileController}, whose raw body is a decision it gets to make. Three measured facts
 * about Spring 7.0.9's {@code DefaultPartHttpMessageReader} are what make it safe here, and the
 * second is the one that was going to be got wrong:
 * <ul>
 *   <li>A part over {@code spring.webflux.multipart.max-in-memory-size} <strong>spills to a
 *       {@code .multipart} temp file</strong> and only its first 256 KiB are ever on the heap. So
 *       Boot's default is already the bound a hundred-megabyte part needs, and this build leaves it
 *       alone.</li>
 *   <li><strong>Setting that property to 0 would break every upload</strong>, not tighten it:
 *       {@code PartGenerator.FormFieldState#body} fails a <em>form field</em> whose length is not
 *       strictly below the limit, so a four-byte {@code print=true} would answer
 *       {@code Form field value exceeded the memory usage limit of 0 bytes}. The property bounds
 *       both kinds of part with one number and only the file kind can spill.</li>
 *   <li>Nothing deletes that temp file when the part's content is read - {@code Part#delete} is the
 *       only thing that does ({@code DefaultParts.FileContent#delete}). Hence {@code usingWhen}
 *       over the parts <em>as they arrive</em>: every part is released on success, on refusal, on
 *       cancellation, and when a later part fails the request - which a {@code collectList}
 *       resource never saw, since the list is not acquired until the body has been read whole.</li>
 * </ul>
 *
 * <p><strong>A part is never spilled past {@code p3d.files.max-bytes}</strong> (#239): {@link
 * UploadLimits} caps the reader's per-part disk usage and part count at the store's own limit, the
 * reader's disk refusal and the store's {@code FileTooLarge} both answer 413 with OctoPrint's
 * {@code {"error": ...}}, and a refused upload leaves no spilled part, no blob and no job.
 *
 * <p>Because the reader buffers rather than streams, a {@code Part} is emitted only once it is
 * whole, so the held list holds file <em>handles</em> and not file <em>bytes</em> - and
 * routing by {@link Part#name()} is then order-independent, which matters because the three slicers
 * do not agree on whether {@code print} precedes {@code file}. The cost is named rather than fixed:
 * a spilled part is re-read in <strong>1024-byte</strong> chunks ({@code FileContent#content}), so
 * a 200 MiB upload crosses this pipeline in ~205,000 pieces where {@code /api-files} gets netty's
 * own tens-of-kilobytes buffers. It is one extra disk write and a slower copy, not a correctness
 * problem.
 *
 * <p><strong>An upload that did not ask to print queues nothing</strong>, and that is this class's
 * one real domain decision. In this farm, queueing a job <em>is</em> asking for it to run:
 * {@code FarmScheduler.onJobStateChanged} hears the transition {@code queue} publishes and its pass
 * both assigns and starts. There is no held-back state for "in the library, not printing" - the
 * library is the file store, which is where such an upload stops. OctoPrint's {@code select} is
 * read back and otherwise ignored for the same reason, and {@code path} and {@code userdata} are
 * not read at all.
 *
 * <p>When it does print, the job is <strong>pinned</strong> to the machine before being assigned to
 * it, so a scheduler pass that gets there first can only give it to the same printer. The pass can
 * still win the race, in which case this request's own {@code assign} is refused and the slicer
 * gets a 409 describing where the job went while the print runs on the right machine - a stated
 * limitation rather than a guarantee, and the cheap half of it (the wrong machine) is the half that
 * is closed. Every refusal on the way through goes to {@link Outcomes}, this module's only status
 * mapping; the single exception is a body with no usable {@code file} part, which is a 400 this
 * class decides itself because nothing was stored and so there is no record for {@code Outcomes} to
 * say where it is.
 *
 * <p>Nothing here crosses {@code PrinterState}: an upload is a file and a job, and the commands
 * that eventually reach the wire are {@code JobFeeder}'s, through the handlers it already has.
 */
@Slf4j
@RestController
@RequestMapping("/octoprint/api")
@RequiredArgsConstructor
public class OctoPrintController {

    private static final Version VERSION =
            new Version("0.1", "1.9.3", "OctoPrint 1.9.3 (p3d-web-ui emulation)");

    /** The one part this surface reads bytes from. OctoPrint's own name for it. */
    private static final String FILE = "file";

    /** OctoPrint's name for "stored on the host rather than on the printer's SD card". */
    private static final String ORIGIN = "local";

    /** OctoPrint's {@code valid_boolean_trues}, so "1" and "true" mean the same thing here too. */
    private static final Set<String> TRUE = Set.of("true", "yes", "y", "1");

    private final GcodeFileService files;
    private final JobService jobs;

    @GetMapping(value = "/version", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Version> version() {
        return Mono.just(VERSION);
    }

    /**
     * What this machine is doing, in OctoPrint's shape. Enough for a post-upload poll, and no more:
     * the one source is the print queue, so a slicer polling it costs a single indexed query and
     * builds nothing.
     */
    @GetMapping(value = "/job", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<JobView> job() {
        return current().map(current -> new JobView(
                new JobDetail(new FileDetail(current.map(Job::fileName).orElse(null),
                        current.isEmpty() ? null : ORIGIN, null, null), null, null),
                progressOf(current),
                textOf(current)));
    }

    /** The same facts in the other shape a slicer's "Test connection" reads. */
    @GetMapping(value = "/printer", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<PrinterView> printer() {
        return current().map(current -> {
            boolean printing = current.map(job -> job.state() == JobState.RUNNING).orElse(false);
            boolean paused = current.map(job -> job.state() == JobState.PAUSED).orElse(false);
            return new PrinterView(new Sd(false), new State(textOf(current),
                    new Flags(true, paused, printing, false, false, false, false,
                            !printing && !paused, false)));
        });
    }

    /**
     * The job this machine is actually working on. A finished one is not it - {@code forMachine}
     * answers with a machine's whole history, so without the filter a week-old print would be
     * reported as current for ever.
     */
    private Mono<Optional<Job>> current() {
        return machine()
                .flatMap(id -> offLoop(() -> jobs.forMachine(id)))
                .map(held -> held.stream().filter(job -> job.state().isActive()).findFirst()
                        .or(() -> held.stream()
                                .filter(job -> job.state().holdsAMachine()).findFirst()));
    }

    /**
     * OctoPrint's own state words. Exhaustive over {@link JobState} rather than defaulted, so a new
     * state has to be given one here instead of silently reading as idle.
     */
    private static String textOf(Optional<Job> current) {
        if (current.isEmpty()) {
            return "Operational";
        }
        return switch (current.get().state()) {
            case RUNNING -> "Printing";
            case PAUSED -> "Paused";
            case QUEUED, ASSIGNED, COMPLETED, FAILED, CANCELLED -> "Operational";
        };
    }

    /**
     * The checkpoint the job already carries, in OctoPrint's units - {@code completion} is a
     * percentage, as real OctoPrint sends (its own documented example is a fraction, which the
     * implementation disagrees with). Null throughout when nothing is printing: a zero would read
     * as a print that has got nowhere rather than as no print at all, which is the distinction
     * {@code SliceInfo} makes for the same reason.
     */
    private static Progress progressOf(Optional<Job> current) {
        if (current.isEmpty()) {
            return new Progress(null, null, null, null);
        }
        var progress = current.get().progress();
        var remaining = progress.remaining();
        return new Progress(progress.fraction() * 100, progress.bytesSent(),
                progress.elapsed().toSeconds(), remaining == null ? null : remaining.toSeconds());
    }

    @PostMapping(value = "/files/local",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<?>> upload(@RequestBody Flux<Part> parts) {
        // Every part is held as it arrives rather than once the list is complete, so a part that
        // already spilled is still released when a later one fails the request (#239).
        List<Part> received = new CopyOnWriteArrayList<>();
        return Mono.usingWhen(Mono.just(received),
                        held -> parts.doOnNext(held::add).then(Mono.defer(() -> accept(List.copyOf(held)))),
                        OctoPrintController::release)
                .onErrorMap(ContentTooLargeException.class, spilled -> new FileTooLarge(files.maxBytes()))
                .onErrorResume(FileTooLarge.class,
                        refused -> Mono.just(Outcomes.tooLarge(new Failed(refused.getMessage()))));
    }

    /**
     * The {@code file} part is the only thing here that cannot be defaulted, so its absence is the
     * one refusal this class decides itself: nothing was stored, so there is no machine and no
     * record for {@link Outcomes} to say where it is. A part named {@code file} with no filename is
     * the same answer - the multipart reader hands that back as a form field, and a cast would be a
     * 500.
     */
    private Mono<ResponseEntity<?>> accept(List<Part> parts) {
        var file = parts.stream()
                .filter(part -> FILE.equals(part.name()))
                .filter(FilePart.class::isInstance).map(FilePart.class::cast)
                .findFirst();
        if (file.isEmpty()) {
            return Mono.just(ResponseEntity.badRequest()
                    .body(new Failed("no 'file' part with a filename was included in the upload")));
        }
        boolean print = flag(parts, "print");
        boolean select = flag(parts, "select");
        return machine().flatMap(machine -> store(file.get())
                .flatMap(stored -> queue(stored, machine, print, select)));
    }

    private Mono<GcodeFile> store(FilePart file) {
        return Mono.from(files.store(nameOf(file), file.content().map(DataBuffers::copyAndRelease)));
    }

    /**
     * No {@code print}, no job - see this class's note on why there is no third option. {@code
     * select} is read back and otherwise ignored: this farm has no notion of a file being loaded on
     * a machine without being printed.
     */
    private Mono<ResponseEntity<?>> queue(GcodeFile stored, UUID machine,
                                          boolean print, boolean select) {
        if (!print) {
            log.info("{} was uploaded for machine {} and left in the library: the slicer did not "
                    + "ask for a print", stored.name(), machine);
            return Mono.just(accepted(stored, select, false));
        }
        return offLoop(() -> startOn(stored, machine))
                .map(outcome -> outcome instanceof JobOutcome.Refused refused
                        ? Outcomes.of(refused)
                        : accepted(stored, select, print));
    }

    private JobOutcome startOn(GcodeFile stored, UUID machine) {
        var queued = jobs.queue(stored.id(), pinnedTo(machine));
        if (!(queued instanceof JobOutcome.Done done)) {
            return queued;
        }
        var assigned = jobs.assign(done.job().id(), machine);
        if (!(assigned instanceof JobOutcome.Done)) {
            return assigned;
        }
        return jobs.start(done.job().id());
    }

    private static JobRequirements pinnedTo(UUID machine) {
        return new JobRequirements(machine, null, null, null, null, null);
    }

    private static ResponseEntity<?> accepted(GcodeFile stored, boolean select, boolean print) {
        var refs = new Refs("/api-files/" + stored.id(), "/api-files/" + stored.id() + "/content");
        return ResponseEntity.status(HttpStatus.CREATED).body(new UploadAccepted(
                true, select, print,
                Map.of(ORIGIN, new StoredFile(stored.name(), ORIGIN, refs))));
    }

    // ---------------------------------------------------------------- the multipart body

    /** The slicer's own filename, without any directory a client may have put in front of it. */
    private static String nameOf(FilePart file) {
        var raw = file.filename();
        var cut = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        var name = cut < 0 ? raw : raw.substring(cut + 1);
        return name.isBlank() ? "upload.gcode" : name;
    }

    private static boolean flag(List<Part> parts, String name) {
        return parts.stream()
                .filter(part -> name.equals(part.name()))
                .filter(FormFieldPart.class::isInstance).map(FormFieldPart.class::cast)
                .map(FormFieldPart::value)
                .anyMatch(value -> TRUE.contains(value.trim().toLowerCase(Locale.ROOT)));
    }

    private static Mono<Void> release(List<Part> parts) {
        return Flux.fromIterable(parts)
                .concatMap(part -> part.delete().onErrorResume(failure -> {
                    log.warn("could not release the multipart '{}': {}", part.name(),
                            failure.toString());
                    return Mono.empty();
                }))
                .then();
    }

    // ---------------------------------------------------------------- plumbing

    /** Which printer the {@code X-Api-Key} resolved to. There is no id in any of these paths. */
    private static Mono<UUID> machine() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .cast(PrinterApiKeyAuthentication.class)
                .map(PrinterApiKeyAuthentication::machine)
                .switchIfEmpty(Mono.error(new IllegalStateException(
                        "nothing resolved a printer for this request - /octoprint/** has to stay "
                                + "behind SecurityConfiguration#slicerSecurity")));
    }

    // The blocking boundary, in one place - the same shape every other controller here uses.
    private <T> Mono<T> offLoop(Supplier<T> blocking) {
        return Mono.fromSupplier(blocking).subscribeOn(Schedulers.boundedElastic());
    }

    // ---------------------------------------------------------------- the wire shapes

    public record Version(String api, String server, String text) {
    }

    public record UploadAccepted(boolean done, boolean effectiveSelect, boolean effectivePrint,
                                 Map<String, StoredFile> files) {
    }

    public record StoredFile(String name, String origin, Refs refs) {
    }

    public record Refs(String resource, String download) {
    }

    /** OctoPrint's own error shape, for the one refusal this class decides itself. */
    public record Failed(String error) {
    }

    public record JobView(JobDetail job, Progress progress, String state) {
    }

    /**
     * {@code size} and {@code estimatedPrintTime} are deliberately null rather than read from the
     * file store: both would mean a second query on every poll, and this is one of two endpoints a
     * slicer polls while it watches a print - forty machines being watched is forty queries a
     * second for two numbers the slicer already knows, since it wrote them.
     */
    public record JobDetail(FileDetail file, Long estimatedPrintTime,
                            Map<String, Object> filament) {
    }

    public record FileDetail(String name, String origin, Long size, Long date) {
    }

    public record Progress(Double completion, Long filepos, Long printTime, Long printTimeLeft) {
    }

    public record PrinterView(Sd sd, State state) {
    }

    /**
     * Always false. A card is a {@code Cap:SDCARD} on the machine's profile and there is no card
     * operation on this surface at all - the farm's own SD endpoints are under
     * {@code /api-printer/{id}/sd}, where an operator chooses the mode.
     */
    public record Sd(boolean ready) {
    }

    public record State(String text, Flags flags) {
    }

    /**
     * {@code operational} is always true, and that is the honest reading of what this surface can
     * know: it means <em>the farm will take work for this machine</em>, which it will. It does not
     * mean a socket is open, because finding that out means {@code PrinterControl}, and every
     * method there opens a runtime as a side effect.
     */
    public record Flags(boolean operational, boolean paused, boolean printing, boolean cancelling,
                        boolean pausing, boolean sdReady, boolean error, boolean ready,
                        boolean closedOrError) {
    }
}
