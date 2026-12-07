package org.qw3rtrun.p3d.core;

import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.control.ControlOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.Preheat;
import org.qw3rtrun.p3d.api.jobs.Job;
import org.qw3rtrun.p3d.api.msg.SdUploadProgressed;
import org.qw3rtrun.p3d.api.msg.SdUploadState;
import org.qw3rtrun.p3d.g.code.core.GEncoder;
import org.qw3rtrun.p3d.g.marlin.MarlinG;
import org.qw3rtrun.p3d.g.marlin.command.StartSDWrite;
import org.qw3rtrun.p3d.g.protocol.GRq;
import org.springframework.scheduling.annotation.Scheduled;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Writes a stored G-code file onto a machine's SD card - shaped like {@link JobFeeder}, except the
 * blocks go into a file instead of being executed and nothing else may reach the wire meanwhile. No
 * bytes pass through here from a browser: the file already lives in the content-addressed store
 * behind {@code /api-files}, which is what makes {@link GcodeFile#sizeBytes()} an exact denominator
 * before a single line goes out and lets a second machine reuse the same upload.
 *
 * <p>What this has to get right - the count is deliberately not stated, since the list has already
 * outgrown it twice:
 * <ol>
 *   <li><strong>Exclusivity.</strong> {@code M28} turns the wire into a file sink until
 *       {@code M29}; any other command landing in between is written into the G-code rather than
 *       executed, silently, surfacing later as nonsense mid-print.
 *       {@link PrinterReactor#uploadToCard} queues this as an exclusive source for that reason.</li>
 *   <li><strong>{@code M29} goes out even when stopped.</strong> A cancel completes the content with
 *       {@code takeUntilOther} rather than tearing the source out, and {@code concat} moves on to the
 *       close - cancelling outright would leave the file open, and the very next command given to
 *       the machine would be written into it: the corruption this exists to prevent, caused by the
 *       button meant to stop it.</li>
 *   <li><strong>The name has to be listable.</strong> {@code M20} reports only what Marlin considers
 *       printable, so a file written as {@code benchy} is on the card, printable by exact name, and
 *       invisible to every listing - measured, not read: a probe once wrote an extensionless file,
 *       got an empty listing, and the first conclusion drawn was that the simulator was broken.
 *       {@link #cardNameFor} gives it an extension instead.</li>
 *   <li><strong>The name has to be a name and not a second command.</strong> It travels as a bare
 *       rest-of-line string, so {@link #openingLineFor} builds a {@link StartSDWrite} rather than
 *       concatenating one and the DSL's {@code bareString} refuses {@code \n}, {@code \r},
 *       {@code ;}, {@code *} and anything outside printable ASCII. {@link #start} asks the same
 *       question as a {@link ControlOutcome} in front of everything else, because the HTTP boundary's
 *       own check is not on the path a caller inside the farm takes (issue #82).</li>
 *   <li><strong>The name has to be one the firmware will open.</strong> A machine that never
 *       reported {@code Cap:LFN_WRITE} drops an over-long {@code M28} while still answering
 *       {@code ok}, so {@link #resolveCardName} substitutes a DOS-8.3 name before the open goes
 *       out - {@link #cardNameFor(String, boolean)}'s javadoc carries the measurement (issue
 *       #148). The substitution is <strong>persisted</strong> on {@code GcodeFile}'s own row,
 *       not recomputed every time: the generator is pure and deterministic today, but a card
 *       already holding a file under a generated name must not have that name move under it if
 *       the generator's own output ever changes, which only persisting - and not mere
 *       determinism - can promise.</li>
 *   <li><strong>A preheat has to beat the {@code M28} onto the wire, and only being <em>inside</em>
 *       the transfer's own source gets it there.</strong> Issue #186 overlaps the transfer with
 *       heating the nozzle, so {@link #preheatLinesFor} builds the two lines and
 *       {@link #transferOf}/{@link #binaryTransferOf} emit them first. <strong>Applying the
 *       commands to the aggregate instead orders nothing on the wire</strong>, which is what the
 *       first implementation did and what PR #189's CI disproved:
 *       {@code PrinterReactor.enqueue} makes <em>every</em> command its own {@code REGULAR} source
 *       in the {@code PublisherQueue}, an upload is one {@code REALTIME} <em>exclusive</em> source,
 *       {@code REALTIME} outranks {@code REGULAR}, and {@code PublisherQueue.headThatMayRun} holds
 *       an exclusive head back only while some other source still has <em>unspent</em> demand - so
 *       a preheat source that has not been given any does not block it. {@code reactor.handle(...)}
 *       completing therefore promises both commands were <em>enqueued</em>, never that either was
 *       <em>written</em>. On a loaded CI runner the machine received
 *       {@code [M104 S240.00 T0, M28 B1, M21, M140 S75.00]}: the bed heat arriving after the whole
 *       transfer had finished. Measured by {@code SdPreheatProbe} in {@code :backend:terminal}
 *       against MarlinSim ({@code Marlin bugfix-2.1.x}, compiled Nov 18 2026) on 2026-12-04, the
 *       other way the ordering fails is corruption rather than lateness: a 675-byte file came back
 *       <strong>685</strong> - {@code N7 M28 ctl2.gco}, {@code N8 G90}, {@code N9 M140 S40}, exactly
 *       the ten bytes of an {@code M140 S40} line, stored in the G-code. Nothing reported it: the
 *       firmware answered {@code ok N9 P15 B2} for the line it had filed, the transfer completed, and
 *       only the byte count said the bed had never heated. The cost of putting the lines here is
 *       that they do not cross {@link PrinterState} - deliberate, because this route is already the
 *       exception {@code PrinterState.onCommand} names when it refuses {@code M28}/{@code M29}, and
 *       because {@code handle(SetHotendTemperature)}/{@code handle(SetBedTemperature)} record no
 *       state: they validate the extruder index, which tool 0 always passes, and send. What they
 *       <em>did</em> contribute is the wire format, which {@link PrinterState#wireTemp} still
 *       supplies.</li>
 * </ol>
 *
 * <p><strong>A preheat is {@code M104}/{@code M140} and never {@code M109}/{@code M190}</strong>,
 * from the same capture. Acknowledgement latency, two runs from different starting temperatures:
 * {@code M104 S40} 10 ms and 6 ms, {@code M140 S40} 4 ms and 5 ms, {@code M109 S40} 37,636 ms and
 * 11,922 ms, {@code M190 S40} 50,464 ms and 26,215 ms. The waiting forms block Marlin's command
 * queue for the whole heat-up plus the {@code W:} residency countdown, so one sent before the
 * {@code M28} would stall the send window and the transfer would not begin until the printer was
 * already hot - the inverse of the feature - and they emit {@code echo:busy: processing} throughout,
 * which is routed to {@code onBusy} and so zeroes {@code sentWithoutAck} in the send window
 * repeatedly while they run. {@code PrinterState} has no handler for either and must not grow one
 * for this path.
 *
 * <p><strong>Nothing cools the machine down again</strong>, however a transfer ends - deliberately:
 * an operator who cancels in order to retry wants it still hot. And a file that names no first-layer
 * temperature is skipped in silence rather than refused, because the file's own start G-code heats
 * the printer when the print begins (measured - a PrusaSlicer file's start sequence is an
 * {@code M104} on the first element of {@code first_layer_temperature}, then {@code M190}, then
 * {@code M109}), which is what makes the whole option an optimisation and never a correctness
 * requirement.
 *
 * <h3>Two modes</h3>
 * The ASCII one above, and Marlin's Binary Protocol - {@code M28 B1}, packets, then {@code M21}.
 * Same request boundary, same exclusive queue, same one-at-a-time guard, same 1 Hz progress pump,
 * same {@link SdUploadProgressed} and the same terminal states; only the middle of the transfer
 * differs, and {@link SdUploadProgressed#binary()} says which ran. Measured against MarlinSim
 * ({@code Marlin bugfix-2.1.x}, compiled Oct 29 2026) on 2026-11-16:
 * <ul>
 *   <li><strong>{@code M21} after a binary transfer is not optional.</strong> The firmware
 *       releases the card when the transfer closes - {@code >> PFT CLOSE} answered {@code ok6},
 *       then {@code echo:SD card released} and {@code PFT:success}, after which {@code M20}
 *       answers {@code echo:No media} until an {@code M21} is sent. Without it the Storage tab's
 *       listing is broken for the rest of the session. The ASCII path has no equivalent.</li>
 *   <li><strong>A binary transfer is byte-exact and the ASCII one is not</strong> - unless the
 *       request asks otherwise. 250 bytes sent, {@code MBP.GCO 250} listed; the ASCII path
 *       re-assembles lines through {@link GcodeLines#blocksOf} and the stored lines come back
 *       stripped of their {@code N} and {@code *} fields. Issue #146's {@code trim} makes the
 *       byte-exactness opt-out: a binary transfer asked to trim sends
 *       {@link #trimmedWholeOf} - the same stripped content the ASCII path always sends - and
 *       {@link SdUploadProgressed#trimmed()} says which happened.</li>
 *   <li><strong>The capability is {@code Cap:BINARY_FILE_TRANSFER}</strong>, reported {@code 1} on
 *       that simulator beside {@code Cap:SDCARD:1} and {@code Cap:SD_WRITE:1}. A machine that
 *       never reported it is refused rather than downgraded: the server is the authority on what
 *       an operator may do, and reporting success for the mode they did not ask for would hide a
 *       real client bug.</li>
 * </ul>
 *
 * <p><strong>A binary transfer is held in memory, which is why it has a ceiling.</strong>
 * {@code MbpTransfer} in {@code :gcode} does no I/O and so needs the whole file as one array; the
 * bytes are collected on {@code boundedElastic} and bounded by
 * {@code p3d.sd.binary-max-bytes} (64 MiB by default), above which the request is refused. The
 * honest fix is a block-at-a-time entry point in {@code :gcode} - named as future work in
 * {@code MbpTransfer}'s own javadoc and out of scope for issue #122. The ASCII path streams and
 * needs no such limit. The ceiling is checked against {@link GcodeFile#sizeBytes()} whether or not
 * {@code trim} was asked for - the trimmed length is not known until the file has been read, so
 * sizing it against that would mean reading the file to find out whether it may be read.
 *
 * <p><strong>{@code bytesTotal} is the stored file in every mode, so a trimmed binary transfer can
 * finish short of it.</strong> {@link SdUploadProgressed#bytesSent} is cumulative acknowledged
 * <em>wire</em> bytes and a trimmed transfer puts fewer of those on the wire than the file holds, so
 * the progress bar reaches {@code DONE} below 100%. Left as it is deliberately: the alternative is
 * to read the file, strip it, and only then announce a denominator, which delays the first event
 * until the whole transfer has been prepared. It is the same imprecision the ASCII path has already
 * accepted for {@code blocksSent} - "worth showing but not dividing" - in the one count that was
 * exact.
 */
@Slf4j
public class SdUploader {

    /** What Marlin's {@code M20} considers printable, lower-cased - anything else exists, prints, and is invisible to every listing. */
    private static final List<String> PRINTABLE = List.of(".gcode", ".gco", ".g");

    /** What a name without a printable extension gets. The short one, because the block is 96 bytes. */
    static final String DEFAULT_EXTENSION = ".gco";

    /** 64 MiB. Not a protocol limit - see the class javadoc: the state machine holds the file. */
    static final long DEFAULT_BINARY_MAX_BYTES = 64L * 1024 * 1024;

    private final PrinterReactorManager reactors;
    private final GcodeFileService files;

    /** What the job queue holds for a machine; see the constructor. */
    private final Function<UUID, List<Job>> jobsOf;

    /** The ceiling on a binary transfer, {@code p3d.sd.binary-max-bytes}. */
    private final long binaryMaxBytes;

    private final Map<UUID, Transfer> running = new ConcurrentHashMap<>();

    public SdUploader(PrinterReactorManager reactors, GcodeFileService files) {
        this(reactors, files, DEFAULT_BINARY_MAX_BYTES);
    }

    public SdUploader(PrinterReactorManager reactors, GcodeFileService files, long binaryMaxBytes) {
        this(reactors, files, machineId -> List.of(), binaryMaxBytes);
    }

    /**
     * @param jobsOf what the job queue holds for a machine - {@code JobService::forMachine} in the
     *               application. Blocking; asked only from the {@code boundedElastic} callable
     *               {@link #start} already schedules.
     */
    public SdUploader(PrinterReactorManager reactors, GcodeFileService files,
                      Function<UUID, List<Job>> jobsOf, long binaryMaxBytes) {
        this.reactors = reactors;
        this.files = files;
        this.jobsOf = jobsOf;
        this.binaryMaxBytes = binaryMaxBytes;
    }

    /** One transfer in flight. */
    private static final class Transfer {

        private final String cardName;
        private final long bytesTotal;

        private final Sinks.Empty<Void> stop = Sinks.empty();

        private final AtomicLong bytesSent = new AtomicLong();
        private final AtomicLong blocksSent = new AtomicLong();

        /** Set when the stop was asked for, so a stopped transfer is not reported as a finished one. */
        private final AtomicBoolean cancelled = new AtomicBoolean();

        /** Set once, so a terminal signal that arrives twice reports once. */
        private final AtomicBoolean reported = new AtomicBoolean();

        /**
         * Why a binary transfer gave up, recorded rather than propagated. The packets and the
         * exclusive hold of the wire are two concurrent subscriptions (see
         * {@link SdUploader#startedBinary}) and the
         * {@code M21} has to go out after a failure as much as after a success, so the packet
         * stream's error is kept here and raised when both have finished. Null on the ASCII path,
         * whose one stream carries its own error.
         */
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private volatile Disposable subscription;

        /** Which mode this transfer is, carried on every event it produces - the timer's and the terminal one alike. */
        private final boolean binary;

        /**
         * Whether this transfer is dropping comments and blank lines. Resolved at construction
         * rather than at {@link #at}, because for an ASCII transfer the answer is not the request's:
         * that path strips regardless, so the flag is a fact about the mode and not a choice the
         * caller made.
         */
        private final boolean trimmed;

        /**
         * What this transfer is heating to, or null - resolved from the stored file before the
         * transfer was claimed, so every event says what actually went out rather than what was
         * asked for. Null for a request that did not ask and for a file that named nothing.
         */
        private final Preheat preheat;

        Transfer(String cardName, long bytesTotal, boolean binary, boolean trim, Preheat preheat) {
            this.cardName = cardName;
            this.bytesTotal = bytesTotal;
            this.binary = binary;
            this.trimmed = !binary || trim;
            this.preheat = preheat;
        }

        SdUploadProgressed at(SdUploadState state, String reason) {
            return new SdUploadProgressed(cardName, state, bytesSent.get(), bytesTotal,
                    blocksSent.get(), reason, binary, trimmed, preheat);
        }
    }

    /**
     * Starts writing {@code fileId} to {@code machineId}'s card and answers whether it was taken on
     * - it does not wait for the transfer, since a real file takes minutes of round trips and an
     * HTTP request held open for it would time out; {@link SdUploadProgressed} on the machine's
     * event stream says how it is going. Every way this can decline is a {@link ControlOutcome}, not
     * an exception - a stale file id and an unplugged printer are ordinary, and as exceptions both
     * used to answer 500. Checks run cheapest and most certain first (known machine, then the name,
     * then link, then the capability if {@code binary} was asked for, then the card name's own cache
     * and the file together, then "one at a time"), so a blocking round trip never runs for a
     * printer that could not have taken the file anyway - the common case on a farm that is mostly
     * idle. The capability joins the link in that first tier because it is the same kind of
     * question: one volatile read of what the machine already said, with no store behind it. The
     * card-name lookup moved behind both of those with issue #148's follow-on, once it stopped being
     * pure CPU - see {@link #resolveCardName}.
     *
     * <p>The name is checked here, in front of all of it, because this is the entry a caller that is
     * <em>not</em> the HTTP surface uses: {@code PrinterController}'s {@code UploadToCard} already
     * refuses a bad name as a 400, and nothing else did until issue #82.
     *
     * @param reactor   the machine's runtime, which the caller has already opened
     * @param requested what the operator asked to call it, which may lack an extension
     * @param binary    whether to use Marlin's Binary Protocol rather than the ASCII write loop -
     *                  refused rather than downgraded on a machine that never reported the
     *                  capability, since reporting success for a mode nobody asked for would hide a
     *                  client that ignored the UI's own check
     * @param trim      whether to drop comments and blank lines rather than send the stored bytes
     *                  (issue #146). Consulted on a <em>binary</em> transfer only: the ASCII write
     *                  loop strips regardless, so it is not a check of its own and nothing refuses
     *                  it - there is no capability behind it and no mode to fall back to
     * @param preheat   whether to heat the machine to the file's own first-layer temperatures while
     *                  the transfer runs (issue #186). Resolved inside the same blocking callable as
     *                  the file and the card name - one round trip, not two - and only when asked,
     *                  so an unticked transfer pays for no query. Sent from {@link #begin} once every
     *                  refusal above has passed, never before: heating a printer and then answering
     *                  409 leaves it hot with nothing coming
     */
    public Mono<ControlOutcome> start(PrinterReactor reactor, UUID machineId, UUID fileId,
                                      String requested, boolean binary, boolean trim,
                                      boolean preheat) {
        return Mono.defer(() -> {
            // asked of what the caller asked for, before any substitution: the short-name fallback
            // strips everything outside A-Za-z0-9, so a \n would be sanitised into an accepted
            // upload and issue #82's refusal would be gone. The two character rules are layered,
            // not one - a space is a legal bare string and an illegal DOS 8.3 name - so a name the
            // wire cannot carry is refused here and a name the card cannot hold is substituted
            // below.
            var extended = cardNameFor(requested);
            var unwritable = whyUnwritable(extended);
            if (unwritable != null) {
                // the name itself is not quoted back: it is the thing carrying a control character,
                // and the DSL's message already names the character and its position.
                return Mono.just(ControlOutcome.wrongState(machineId,
                        "that name cannot open a file on the card - " + unwritable));
            }
            if (!reactor.linked()) {
                return Mono.just(ControlOutcome.wrongState(machineId, "printer " + machineId
                        + " is not connected, so nothing can be written to its card"));
            }
            if (binary && !reactor.profile().hasBinaryFileTransfer()) {
                return Mono.just(ControlOutcome.wrongState(machineId, "printer " + machineId
                        + " did not report Cap:BINARY_FILE_TRANSFER, so it cannot take a binary transfer"));
            }
            var busy = reactor.busyWith();
            if (busy != null) {
                return Mono.just(ControlOutcome.wrongState(machineId, "printer " + machineId
                        + " cannot take an upload while " + busy));
            }
            var longFilenameWriteSupported = reactor.profile().hasLongFilenameWrite();
            // one blocking round trip, not two: the card name's own cache lookup (and the write
            // behind a miss), the file and - when asked for - the file's first-layer temperatures
            // all share the thread the file lookup already needed, rather than hopping onto
            // boundedElastic once per query.
            // the job check first, so a held machine neither caches a short name nor reads a file.
            return Mono.fromCallable(() -> {
                        var holding = heldBy(machineId);
                        return holding != null
                                ? new Resolved(holding, null, Optional.empty(), null)
                                : new Resolved(null,
                                        resolveCardName(fileId, extended, longFilenameWriteSupported),
                                        files.fetch(fileId),
                                        preheat ? firstLayerOf(machineId, fileId) : null);
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(resolved -> resolved.heldBy() != null
                            ? Mono.just(ControlOutcome.wrongState(machineId, "printer " + machineId
                                    + " cannot take an upload while " + resolved.heldBy()))
                            : resolved.file()
                                    .map(file -> begin(reactor, machineId, fileId, file,
                                            resolved.cardName(), binary, trim, resolved.preheat()))
                                    .orElseGet(() -> Mono.just(ControlOutcome.absent(machineId,
                                            "there is no file " + fileId + " to upload"))));
        });
    }

    /**
     * What {@link #start} needs out of its one blocking round trip: why the machine is held, or the
     * name, the file and the first-layer targets ({@code null} when none were asked for or the file
     * named none).
     */
    private record Resolved(String heldBy, String cardName, Optional<GcodeFile> file,
                            Preheat preheat) {
    }

    /**
     * What the stored file says its first layer wants, or null when it says nothing - a Cura file, a
     * hand-written one, a fence this host could not read. Null is not a refusal; see the class
     * javadoc's preheat item. Blocking, so this is called only from inside the one
     * {@code boundedElastic} callable {@link #start} already schedules.
     *
     * <p>The two key strings and the whole rule for when there is an answer at all are
     * {@link org.qw3rtrun.p3d.api.files.FileMetadata#preheat()}'s, including taking tool 0 out of a
     * per-extruder comma list; nothing here re-states any of it.
     */
    private Preheat firstLayerOf(UUID machineId, UUID fileId) {
        var wanted = files.metadata(fileId).preheat().orElse(null);
        if (wanted == null) {
            log.debug("{} was asked to preheat for {}, which names no first-layer temperature,"
                    + " so the transfer goes out without one", machineId, fileId);
        }
        return wanted;
    }

    /** Why a job holds this machine, or null - an assigned, running or paused job is feeding it or about to. */
    private String heldBy(UUID machineId) {
        for (var job : jobsOf.apply(machineId)) {
            if (job.state().holdsAMachine()) {
                return "job " + job.id() + " (" + job.fileName() + ") holds it as " + job.state();
            }
        }
        return null;
    }

    /**
     * The name this upload will actually use: {@code extended} verbatim when the machine can write
     * a long name or it already fits DOS 8.3; otherwise the file's own cached short name
     * ({@link GcodeFileService#shortName}), or - on a cache miss - a freshly generated one, written
     * back through {@link GcodeFileService#rememberShortName} before it is used. The cache wins over
     * a recomputation on purpose: {@link #shortened} is pure and deterministic today, but persisting
     * is what keeps a name already on a card stable even if a future change to the fingerprint ever
     * moved what that function would now produce.
     *
     * <p>Blocking - called only from inside the one {@code boundedElastic} callable {@link #start}
     * already schedules for the file lookup, never from the event loop.
     *
     * <p>Keyed by the file alone, not by this request's own {@code extended} name. That is correct
     * for every caller in this farm today: the UI always asks for a file under its own stored name
     * ({@code StorageTab.vue}), so the two agree on every real upload. A caller that asked for a
     * different display name for the same file would still be handed whatever was cached for the
     * first request, which is a known, narrow limitation rather than an oversight.
     */
    private String resolveCardName(UUID fileId, String extended, boolean longFilenameWriteSupported) {
        if (!needsShortening(extended, longFilenameWriteSupported)) {
            return extended;
        }
        return files.shortName(fileId).orElseGet(() -> {
            var shortName = shortened(extended);
            files.rememberShortName(fileId, shortName);
            return shortName;
        });
    }

    /**
     * Queues the transfer, or says why it could not be. A {@code Mono} because the binary branch has
     * one asynchronous step - reading the whole file - and the ASCII branch has none; both run on
     * {@code boundedElastic}, having been reached from inside the {@code flatMap} the file lookup was
     * scheduled on.
     *
     * <p><strong>The preheat is turned into lines here and handed to the transfer</strong>, after
     * {@code running.putIfAbsent} has succeeded and after the binary ceiling below - every refusal
     * is behind it, so a machine is never heated for a transfer that is then declined. See the class
     * javadoc for why the lines go <em>inside</em> the transfer's own source rather than being
     * applied to the aggregate in front of it.
     *
     * @param cardName the name as it will be on the card, already extended by
     *                 {@link #cardNameFor} and already known to be one a block can carry
     * @param preheat  the first-layer targets to set while the transfer runs, or null for none
     */
    private Mono<ControlOutcome> begin(PrinterReactor reactor, UUID machineId, UUID fileId,
                                       GcodeFile file, String cardName, boolean binary,
                                       boolean trim, Preheat preheat) {
        // before the map is touched, so a refusal cannot leave the machine marked busy. Against the
        // stored size whether or not trim was asked for: the trimmed length is only known once the
        // file has been read, so sizing the ceiling against it would mean reading the file to find
        // out whether reading it is allowed.
        if (binary && file.sizeBytes() > binaryMaxBytes) {
            return Mono.just(ControlOutcome.wrongState(machineId, "file " + fileId + " is "
                    + file.sizeBytes() + " bytes and a binary transfer is held in memory, so it is"
                    + " capped at " + binaryMaxBytes + " bytes (p3d.sd.binary-max-bytes)"));
        }

        var transfer = new Transfer(cardName, file.sizeBytes(), binary, trim, preheat);

        // one at a time per machine - a second would have its M28 written into the first one's file.
        if (running.putIfAbsent(machineId, transfer) != null) {
            return Mono.just(ControlOutcome.wrongState(machineId,
                    "printer " + machineId + " is already writing to its card"));
        }

        log.info("writing {} ({} bytes) to {} as {}{}{}{}", file.name(), file.sizeBytes(), machineId,
                cardName, binary ? " over the binary protocol" : "",
                transfer.trimmed ? " with comments stripped" : "",
                preheat == null ? "" : ", preheating to " + preheat.hotend() + "C/"
                        + preheat.bed() + "C meanwhile");

        var preheatLines = preheatLinesFor(preheat);

        return binary
                ? (trim ? trimmedWholeOf(fileId) : wholeOf(fileId, file))
                        .flatMap(bytes -> Mono.fromCallable(
                                () -> startedBinary(reactor, machineId, transfer, bytes, preheatLines)))
                        // the slot is claimed before the read, so a read that fails has to give it
                        // back or this machine never takes another transfer.
                        .onErrorResume(unreadable -> {
                            running.remove(machineId);
                            return Mono.just(ControlOutcome.absent(machineId, "file " + fileId
                                    + " could not be read: " + unreadable));
                        })
                // fromCallable and not Mono.just: uploadToCard takes the connection when it is
                // CALLED, so Mono.just would claim the wire at assembly rather than on subscribe.
                : Mono.fromCallable(() -> started(reactor, machineId, transfer,
                        reactor.uploadToCard(transferOf(preheatLines, transfer.cardName,
                                asciiContentOf(fileId, transfer), transfer.stop.asMono()))));
    }

    /**
     * The binary transfer: <strong>two subscriptions, and the statement order is the wire order.</strong>
     *
     * <p>The driver goes first because it starts waiting for
     * {@code echo:Switching to Binary Protocol} at subscribe, while
     * {@link PrinterReactor#uploadToCard} is <em>not</em> lazy - it is
     * {@code PublisherQueue.addExclusivePublisher}, which takes the connection and starts draining
     * when it is <em>called</em>, the returned {@code Mono} being only the completion. So anything
     * that subscribes the driver after that call has already missed the echo. Measured on the
     * trace: {@code -> N3 M28 B1*73} at {@code .546}, {@code BinaryModeSwitched} delivered at
     * {@code .548}, the driver's {@code reading replies as binary-protocol replies first} at
     * {@code .551}, then {@code gave up: the printer did not switch to binary mode within 10000ms}
     * - every run against {@code MockPrinter}, which answers instantly. Composing the driver as the
     * middle of {@link #binaryTransferOf}'s {@code concat} reads as the obvious shape and is this
     * bug; so is {@code Mono.when}, which was tried. <strong>Neither unit test in this module can
     * see it</strong> - a {@code TestPublisher} stands in for the very thing whose subscribe time is
     * the bug - so {@code SdCardIntegrationTest} in {@code :app} is the only guard, and
     * {@code HostTerminal.binaryTransfer}'s javadoc is the authority for the pairing.
     *
     * <p>The wire's source is {@code M28 B1}, then nothing until the packets are over, then
     * {@code M21}; a middle that completed would release the exclusivity and let a temperature poll
     * write an ASCII line into a packet. The gate fires from {@code doFinally}, so a failure and a
     * cancellation reach it too - without that the never-completing middle holds the wire for ever
     * and the machine takes no further command of any kind. Verified on the same trace: the driver
     * gave up and {@code -> N4 M21*20} still went out.
     */
    private ControlOutcome startedBinary(PrinterReactor reactor, UUID machineId, Transfer transfer,
                                         byte[] bytes, List<String> preheatLines) {
        var transferred = Sinks.<Void>empty();

        reactor.announce(transfer.at(SdUploadState.UPLOADING, null));

        var packets = reactor.binaryTransfer(transfer.cardName, bytes, transfer.stop.asMono())
                .doOnNext(sent -> acknowledged(transfer, sent))
                .doOnError(transfer.failure::set)
                .onErrorComplete()
                .doFinally(signal -> transferred.tryEmitEmpty())
                .subscribe();

        var wire = reactor.uploadToCard(binaryTransferOf(preheatLines, transferred.asMono())).subscribe(
                nothing -> {
                },
                error -> finish(machineId, SdUploadState.FAILED, error.toString()),
                () -> ended(machineId, transfer));

        transfer.subscription = Disposables.composite(packets, wire);

        return ControlOutcome.accepted(machineId);
    }

    /** The ASCII content: the stored bytes re-assembled into blocks, counted as they pass. */
    private Flux<String> asciiContentOf(UUID fileId, Transfer transfer) {
        return GcodeLines.blocksOf(
                        Flux.from(files.read(fileId)).doOnNext(chunk -> read(transfer, chunk)))
                .doOnNext(block -> transfer.blocksSent.incrementAndGet());
    }

    /**
     * The whole file as one array, because {@code MbpTransfer} in {@code :gcode} does no I/O and
     * cannot be handed the file a block at a time (its javadoc names a streaming entry point as
     * future work). Demand is unbounded here, unlike every other bulk path in this application -
     * deliberately, since the destination <em>is</em> the heap; what bounds it is
     * {@code p3d.sd.binary-max-bytes}, checked against the stored size before this runs. On
     * {@code boundedElastic} because the store reads a file channel.
     */
    private Mono<byte[]> wholeOf(UUID fileId, GcodeFile file) {
        return Flux.from(files.read(fileId))
                .reduce(new ByteArrayOutputStream(Math.max(32, (int) Math.min(file.sizeBytes(), binaryMaxBytes))),
                        (collected, chunk) -> {
                            var slice = chunk.duplicate();
                            var bytes = new byte[slice.remaining()];
                            slice.get(bytes);
                            collected.write(bytes, 0, bytes.length);
                            return collected;
                        })
                .map(ByteArrayOutputStream::toByteArray)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The whole file as one array, after the same comment/blank-line strip the ASCII write loop
     * always applies ({@link GcodeLines#blocksOf}) - what "Trim GCode" (issue #146) asks a binary
     * transfer to send instead of the stored file verbatim. Each surviving block is followed by a
     * single {@code \n}, the plain convention a G-code file already uses, so the card holds a file
     * that opens and prints the same as one the ASCII path would have produced. Same unbounded
     * demand and same {@code boundedElastic} as {@link #wholeOf}, and the same ceiling in front of
     * it - the stripped content is never larger than the file it came from.
     */
    private Mono<byte[]> trimmedWholeOf(UUID fileId) {
        return GcodeLines.blocksOf(Flux.from(files.read(fileId)))
                .reduce(new ByteArrayOutputStream(), (collected, block) -> {
                    collected.writeBytes((block + "\n").getBytes(StandardCharsets.UTF_8));
                    return collected;
                })
                .map(ByteArrayOutputStream::toByteArray)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Announces the transfer, subscribes it, and says it was taken on - the ASCII path, whose one
     * stream is both the wire and the outcome ({@link #startedBinary} needs two). Announced before
     * the first block so the page shows the panel from the moment the request is answered rather
     * than a second later. {@code lifecycle} completes when the machine is <em>free</em> - after the
     * {@code M29}, not when the content ran out - because that is what the terminal event re-enables
     * the page's controls on. A cancellation is a completion rather than an error on both paths
     * ({@code takeUntilOther} completes the content here, the transport completes on an abort
     * there), so the state comes from the flag the cancel set and not from the signal.
     */
    private ControlOutcome started(PrinterReactor reactor, UUID machineId, Transfer transfer,
                                   Mono<Void> lifecycle) {
        reactor.announce(transfer.at(SdUploadState.UPLOADING, null));

        transfer.subscription = lifecycle.subscribe(
                nothing -> {
                },
                error -> finish(machineId, SdUploadState.FAILED, error.toString()),
                () -> ended(machineId, transfer));

        return ControlOutcome.accepted(machineId);
    }

    /** Both halves are over: a recorded packet failure outranks the clean completion that followed it. */
    private void ended(UUID machineId, Transfer transfer) {
        var failed = transfer.failure.get();
        if (failed != null) {
            finish(machineId, SdUploadState.FAILED, failed.toString());
            return;
        }
        finish(machineId, transfer.cancelled.get() ? SdUploadState.CANCELLED : SdUploadState.DONE, null);
    }

    /**
     * One acknowledgement from the binary transfer. {@code set}, not {@code addAndGet}: the
     * transport reports <em>cumulative</em> acknowledged payload bytes, so accumulating them would
     * read 538 for a 250-byte file.
     */
    private static void acknowledged(Transfer transfer, long sent) {
        transfer.bytesSent.set(sent);
        transfer.blocksSent.incrementAndGet();
    }

    /**
     * Stops the transfer this machine is running, if any - a no-op rather than an error when there
     * is none, since the page's button and the machine's state are different clocks. {@code M29}
     * still follows, so what is left on the card is short but closed.
     */
    public Mono<Void> cancel(UUID machineId) {
        return Mono.fromRunnable(() -> {
            var transfer = running.get(machineId);
            if (transfer == null) {
                log.debug("{} was asked to stop writing to its card and was not writing", machineId);
                return;
            }
            transfer.cancelled.set(true);
            transfer.stop.tryEmitEmpty();
            log.info("{} was asked to stop writing {} after {} block(s)",
                    machineId, transfer.cardName, transfer.blocksSent.get());
        });
    }

    /**
     * Whether this machine is writing to its card right now, in either mode - from the moment the
     * upload is accepted until its terminal event. What a host-side poller asks before queueing
     * anything: the upload holds the wire exclusively, so a poll queued meanwhile only waits and
     * piles up behind it (see {@code SdStatusPoll}).
     */
    public boolean writing(UUID machineId) {
        return running.containsKey(machineId);
    }

    /** On a timer rather than per block - the same rate decision {@code JobFeeder} makes, and for the same reason. */
    @Scheduled(fixedDelayString = "${p3d.sd.upload-progress-interval:1000}")
    public void reportProgress() {
        running.forEach((machineId, transfer) -> {
            var reactor = reactors.runtimeOf(machineId);
            if (reactor != null) {
                reactor.announce(transfer.at(SdUploadState.UPLOADING, null));
            }
        });
    }

    /** The transfer is over, one way or another - published here rather than left to the timer, which is up to a second stale, since this is what re-enables the controls the transfer was holding. */
    private void finish(UUID machineId, SdUploadState state, String reason) {
        var transfer = running.remove(machineId);
        if (transfer == null || !transfer.reported.compareAndSet(false, true)) {
            return;
        }
        if (state == SdUploadState.FAILED) {
            log.warn("writing {} to {} failed after {} block(s): {}",
                    transfer.cardName, machineId, transfer.blocksSent.get(), reason);
        } else {
            log.info("{} finished writing {} after {} block(s) ({})",
                    machineId, transfer.cardName, transfer.blocksSent.get(), state);
        }
        var reactor = reactors.runtimeOf(machineId);
        if (reactor != null) {
            reactor.announce(transfer.at(state, reason));
        }
        if (transfer.subscription != null) {
            transfer.subscription.dispose();
        }
    }

    /**
     * The blocks of one transfer: preheat, open, write, close. The close is concatenated rather than
     * appended to the content - {@code takeUntilOther} completes the content when {@code stop} fires
     * and {@code concat} moves on to it - so {@code M29} goes out either way and the card keeps a
     * closed file; cancelling the transfer outright instead would leave it open for the next command
     * to be written into. Package-private and taking its pieces rather than finding them, so this
     * shape can be asserted without a printer on the end of it.
     *
     * <p>The preheat leads, inside this source rather than in front of it, which is what makes it
     * reach the wire before the {@code M28} - see the class javadoc. It is not cancellable, exactly
     * as the {@code M28} is not: {@code stop} wraps only the content, so a cancel arriving
     * immediately may still send the two temperature lines, and nothing cools the machine down
     * again either way.
     */
    static Flux<String> transferOf(List<String> preheat, String cardName, Flux<String> content,
                                   Mono<Void> stop) {
        return Flux.concat(
                Flux.fromIterable(preheat),
                Mono.just(openingLineFor(cardName)),
                content.takeUntilOther(stop),
                Mono.just("M29"));
    }

    /**
     * The preheat as the lines it means, or nothing at all - {@code M104} for tool 0 and
     * {@code M140}, built by the DSL and rendered by the same encoder {@link #openingLineFor} uses,
     * at the two decimals {@link PrinterState#wireTemp} puts on every temperature this farm sends.
     * Pure and package-private for the same reason {@link #transferOf} takes its pieces: the order
     * is the feature, so it has to be assertable without a printer on the end of it.
     *
     * <p><strong>Never {@code M109}/{@code M190}</strong> - see the class javadoc's measured
     * latencies.
     */
    static List<String> preheatLinesFor(Preheat preheat) {
        if (preheat == null) {
            return List.of();
        }
        return List.of(
                lineFor(MarlinG.INSTANCE.m104(PrinterState.wireTemp(preheat.hotend()), 0)),
                lineFor(MarlinG.INSTANCE.m140(PrinterState.wireTemp(preheat.bed()))));
    }

    /** One command as the bytes it becomes - the one construction every built line in here goes through. */
    private static String lineFor(GRq<?> command) {
        return GEncoder.INSTANCE.encode(command.encode());
    }

    /**
     * The line that opens the file: {@link StartSDWrite} rendered by the encoder, not
     * {@code "M28 " + cardName}. The name is a bare rest-of-line string (spec 3.4a) and
     * {@code bareString} in {@code :gcode}'s DSL is the one place that rule lives, so building the
     * command is what makes the name meet it <em>where it becomes bytes</em> rather than only where
     * it entered the system - {@link #start} answers the same question as a {@link ControlOutcome}
     * before anything is claimed, and this is the backstop for a caller that skipped it. The rest of
     * the transfer stays {@code Flux<String>} on purpose: those are arbitrary G-code lines read off
     * the store and not re-parsed, and this is the one element that is a <em>command</em>. Issue #82.
     *
     * @throws IllegalArgumentException if the name cannot be a bare string - a {@code \n} there is
     *                                  not a rejected block but an {@code M28} plus a second command
     *                                  nobody wrote, in front of a file transfer the firmware is now
     *                                  mis-framing
     */
    static String openingLineFor(String cardName) {
        return lineFor(new StartSDWrite(cardName));
    }

    /**
     * Why this name cannot open a file on the card, or null - asked of the construction the transfer
     * will actually use, so there is no second copy of the character rule to drift from the DSL's.
     * Both modes are held to it: the ASCII one carries the name in an {@code M28}, and a binary one
     * would create a file whose name no later {@code M23} could select.
     */
    private static String whyUnwritable(String cardName) {
        try {
            openingLineFor(cardName);
            return null;
        } catch (IllegalArgumentException refused) {
            return refused.getMessage();
        }
    }

    /**
     * The blocks of one <em>binary</em> transfer: preheat, switch into the protocol, write nothing at
     * all while the packets go, then remount the card. Takes a gate that fires when the packets are
     * over rather than the packet stream itself - see {@link #startedBinary} for why those cannot
     * be one subscription - so this shape can be asserted without a printer on the end of it, the
     * same reason {@link #transferOf} takes its pieces.
     *
     * <p>{@code Flux.never()} is the middle, and it has to be something that stays alive: while the
     * packets go, the exclusive publisher is the queue's head and emits nothing, so nothing else is
     * drained and nothing else is written - which is what keeps an {@code M105} from the
     * temperature poller out of the middle of a packet, reusing the exclusivity the queue already
     * provides rather than adding a second mechanism. A middle that <em>completed</em> would
     * release that hold. The ASCII cancel path relies on a stalled exclusive head in just the same
     * way.
     *
     * <p>The {@code M21} is not optional - see the class javadoc's measured capture: the firmware
     * releases the card the moment the binary transfer closes, so without it every later
     * {@code M20} answers {@code echo:No media}.
     *
     * <p>The preheat leads here too, so the driver's wait for
     * {@code echo:Switching to Binary Protocol} starts two ASCII lines earlier - which costs
     * milliseconds against its ten-second budget, and is the only way those two lines can be
     * ordered against an exclusive source at all.
     */
    static Flux<String> binaryTransferOf(List<String> preheat, Mono<Void> transferred) {
        return Flux.concat(
                Flux.fromIterable(preheat),
                Mono.just("M28 B1"),
                Flux.<String>never().takeUntilOther(transferred),
                Mono.just("M21"));
    }

    /**
     * Counts a chunk without consuming it ({@code GcodeLines} reads the same buffer, so this
     * duplicates first) - the count therefore runs slightly ahead of the blocks, which is the right
     * way round for a progress bar, and the same thing {@code JobFeeder} does.
     */
    private static void read(Transfer transfer, ByteBuffer chunk) {
        transfer.bytesSent.addAndGet(chunk.duplicate().remaining());
    }

    /**
     * The name the file will have on the card. {@code M20} lists only {@code .gcode}, {@code .gco}
     * and {@code .g}; anything else opens under {@code M23} but is invisible to every listing, so an
     * operator typing {@code benchy} would make a file they cannot find or delete. The comparison is
     * a plain lower-cased tail check, since the card's own names are ASCII; the result is what
     * travels in {@code SdUploadProgressed}, so a page shows what is really on the card.
     */
    static String cardNameFor(String requested) {
        var trimmed = requested == null ? "" : requested.trim();
        var lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        for (var extension : PRINTABLE) {
            if (lower.endsWith(extension)) {
                return trimmed;
            }
        }
        return trimmed + DEFAULT_EXTENSION;
    }

    /**
     * The name this machine will actually accept for a write. A firmware built without
     * {@code LONG_FILENAME_WRITE_SUPPORT} takes only DOS 8.3 - at most eight base characters, at
     * most three of extension, every one of them {@code A-Za-z0-9} - and <strong>does not truncate
     * or rewrite anything longer: it drops the write and says so where nothing is listening.</strong>
     * Measured by {@code LongFileNameProbe} against MarlinSim ({@code Marlin bugfix-2.1.x},
     * compiled Nov 18 2026) on 2026-11-21, repeatable across two connections: {@code M28
     * eightchr.gco} opens, writes and lists back as {@code EIGHTCHR.GCO}, while
     * {@code M28 ninechars.gco} - one character over - is echoed
     * {@code echo:Now fresh file: ninechars.gco} and then {@code open failed, File: ninechars.gco.}
     * The {@code M28} line still answers {@code ok}, so nothing in the acknowledgement path
     * notices; the next content line ({@code G28}) <em>executed live on the machine</em> instead of
     * landing in a file, {@code M29} answered a bare {@code ok} with no {@code Done saving file.},
     * and {@code M20} showed no trace of the file under any name. {@code M28 my file.gco} fails
     * identically at seven base characters - <strong>length is not the whole rule, an illegal
     * character is enough on its own</strong> - as does
     * {@code M28 a_very_long_benchy_name.gco}. There is no decoder for
     * {@code open failed, File:…} anywhere in {@code :gcode}, which is why this prevents rather
     * than detects.
     *
     * <p>Pure, and kept so: this is the reference algorithm the deterministic shape is pinned
     * against, and {@link #resolveCardName} is the production entry point - it asks
     * {@link #needsShortening} the same question, but checks a per-file cache before shortening
     * and writes the result back rather than returning it unconditionally (issue #148's
     * follow-on).
     *
     * @param longFilenameWriteSupported {@code Cap:LFN_WRITE}, via
     *        {@link org.qw3rtrun.p3d.api.model.MachineProfile#hasLongFilenameWrite()} - gated the
     *        same way {@link #start} gates {@code Cap:BINARY_FILE_TRANSFER}, but
     *        <em>substituted</em> rather than refused: issue #148 asks for an automatic fallback,
     *        not a 409
     */
    static String cardNameFor(String requested, boolean longFilenameWriteSupported) {
        var extended = cardNameFor(requested);
        return needsShortening(extended, longFilenameWriteSupported) ? shortened(extended) : extended;
    }

    /**
     * Whether this name needs the DOS-8.3 fallback at all - named once so {@link #cardNameFor} and
     * {@link #resolveCardName} ask the same question rather than two copies of it that could drift.
     */
    private static boolean needsShortening(String extended, boolean longFilenameWriteSupported) {
        return !longFilenameWriteSupported && !fitsDos83(extended);
    }

    /** Whether this name is one the measured firmware opens as it stands. */
    private static boolean fitsDos83(String name) {
        var dot = name.lastIndexOf('.');
        if (dot < 0) {
            return false; // cardNameFor always appends one; defensive only
        }
        return isDos83Safe(name.substring(0, dot), 8) && isDos83Safe(name.substring(dot + 1), 3);
    }

    /** One part of a DOS 8.3 name: non-empty, within {@code maxLength}, and alphanumeric throughout. */
    private static boolean isDos83Safe(String part, int maxLength) {
        if (part.isEmpty() || part.length() > maxLength) {
            return false;
        }
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) {
                return false;
            }
        }
        return true;
    }

    /**
     * A deterministic, DOS-8.3-safe name generated without consulting the card: up to four
     * characters from the requested base plus a tilde plus a 3-hex-digit fingerprint of the whole
     * requested name - the shape VFAT's own {@code ~1}/{@code ~2}/{@code ~3} short names take, with
     * a hash standing in for the sequential counter since nothing here tracks what the card already
     * holds.
     */
    private static String shortened(String extended) {
        var dot = extended.lastIndexOf('.');
        var base = dot < 0 ? extended : extended.substring(0, dot);
        var ext = dot < 0 ? "" : extended.substring(dot + 1);

        var strippedBase = stripToDos83(base).toUpperCase(java.util.Locale.ROOT);
        var prefix = strippedBase.isEmpty()
                ? "FILE"
                : strippedBase.substring(0, Math.min(4, strippedBase.length()));

        var strippedExt = stripToDos83(ext).toUpperCase(java.util.Locale.ROOT);
        var shortExt = strippedExt.isEmpty()
                ? "GCO"
                : strippedExt.substring(0, Math.min(3, strippedExt.length()));

        return prefix + "~" + fingerprint(extended) + "." + shortExt;
    }

    /** Everything outside {@code A-Za-z0-9}, dropped rather than substituted. */
    private static String stripToDos83(String s) {
        var out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** A 3-hex-digit (12-bit), deterministic fingerprint of the whole requested name. */
    private static String fingerprint(String s) {
        int h = 0;
        for (byte b : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            h = (h * 31 + (b & 0xFF)) & 0xFFF;
        }
        return String.format("%03X", h);
    }
}
