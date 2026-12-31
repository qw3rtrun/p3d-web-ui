package org.qw3rtrun.p3d.frontend;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.files.FileTooLarge;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Upload, download and list stored G-code.
 *
 * <p><strong>Nothing here reads a file into memory, and the shape of every method is what says
 * so.</strong> The request body arrives as a {@code Flux<DataBuffer>} and leaves as one; neither
 * direction ever holds more than a chunk. A {@code @RequestBody byte[]} or a {@code String} would
 * be the obvious spelling and would put a two-hundred-megabyte array on the heap per concurrent
 * upload, which is plan item C1's "watch" in one line of code.
 *
 * <p><strong>The buffer conversion is this layer's job, and it is where the pooled buffer's
 * lifetime ends.</strong> {@code api} may not name a Spring type - it is the vocabulary every
 * submodel is written in - so the store takes {@code ByteBuffer}. WebFlux hands out pooled,
 * reference-counted {@code DataBuffer}s that must be released, and this is the only place that
 * knows both facts, so the copy and the release happen together, in {@link DataBuffers}. One copy
 * per chunk, chunks being tens of kilobytes.
 */
@Slf4j
@RestController
@RequestMapping("/api-files")
@RequiredArgsConstructor
public class GcodeFileController {

    private static final DataBufferFactory BUFFERS = new DefaultDataBufferFactory();

    private final GcodeFileService files;

    // The name is a header, not a multipart form: multipart would mean the framework deciding where
    // to put the parts, a temporary file or the heap for something this size. A raw body keeps the
    // bytes under this method's control the whole way.
    //
    // A header value is a ByteString, so a browser refuses to send a name above U+00FF (#218):
    // fetch throws before the request leaves. client.ts therefore percent-encodes the name as UTF-8
    // and says so in X-File-Name-Encoding: uri. The marker, rather than decoding every name, is
    // what keeps an older caller's literal "%41.gcode" its own name: without it the header is taken
    // as it arrives, which is what every caller before #218 relied on.
    //
    // Over p3d.files.max-bytes is 413 (#239), decided twice: a declared Content-Length over it is
    // refused before a byte is read (the body is never subscribed, so netty discards it), and a body
    // with no length - chunked - is refused by the store's own count at the chunk that crosses the
    // limit, which cancels the body and leaves no blob and no row.
    @PostMapping(consumes = MediaType.ALL_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<?>> upload(
            @RequestHeader(value = "X-File-Name", defaultValue = "upload.gcode") String name,
            @RequestHeader(value = "X-File-Name-Encoding", required = false) String encoding,
            @RequestHeader(value = HttpHeaders.CONTENT_LENGTH, required = false) Long declared,
            @RequestBody Flux<DataBuffer> body) {
        if (declared != null && declared > files.maxBytes()) {
            return Mono.just(tooLarge(new FileTooLarge(files.maxBytes())));
        }
        String decoded = UploadNames.decode(name, encoding);
        if (decoded == null) {
            // Not stored under a name nobody chose; the body is drained and released unread.
            return body.doOnNext(DataBufferUtils::release).then(
                    Mono.just(ResponseEntity.badRequest().build()));
        }
        return Mono.from(files.store(decoded, body.map(DataBuffers::copyAndRelease)))
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .onErrorResume(FileTooLarge.class, refused -> Mono.just(tooLarge(refused)));
    }

    private static ResponseEntity<TooLarge> tooLarge(FileTooLarge refused) {
        return Outcomes.tooLarge(new TooLarge(refused.getMessage(), refused.limitBytes()));
    }

    /** The 413's body. {@code reason}, because that is the field {@code client.ts} shows. */
    public record TooLarge(String reason, long limitBytes) {
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public Flux<GcodeFile> list() {
        return offLoop(() -> files.fetchAll().toList()).flatMapIterable(f -> f);
    }

    // The blocking boundary, in one place - the same shape FDMPrinterManagementController uses.
    private <T> Mono<T> offLoop(Supplier<T> blocking) {
        return Mono.fromSupplier(blocking).subscribeOn(Schedulers.boundedElastic());
    }

    // See Outcomes#found for why an empty Mono cannot be returned here directly.
    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<GcodeFile>> fetch(@PathVariable UUID id) {
        return offLoop(() -> files.fetch(id)).map(Outcomes::found);
    }

    // APPLICATION_OCTET_STREAM so a browser saves rather than renders it; content length comes from
    // the row, which is what lets a client show a progress bar without the server buffering first.
    @GetMapping("/{id}/content")
    public Mono<ResponseEntity<Flux<DataBuffer>>> download(@PathVariable UUID id) {
        return offLoop(() -> files.fetch(id))
                .flatMap(Mono::justOrEmpty)
                .map(file -> ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .contentLength(file.sizeBytes())
                        .header(HttpHeaders.CONTENT_DISPOSITION, UploadNames.attachment(file.name()))
                        .body(Flux.from(files.read(id)).map(BUFFERS::wrap)))
                .defaultIfEmpty(ResponseEntity.notFound().build());
    }

    // The slicer's preview, kilobytes, so a plain byte[] body. A stored file's bytes never change and
    // neither does its picture, so a browser may keep it for as long as it likes - the id would
    // have to be reused for that to be wrong, and ids are random UUIDs.
    @GetMapping("/{id}/thumbnail")
    public Mono<ResponseEntity<byte[]>> thumbnail(@PathVariable UUID id) {
        return offLoop(() -> files.thumbnail(id))
                .flatMap(Mono::justOrEmpty)
                .map(picture -> ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType(picture.mediaType()))
                        .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable())
                        .body(picture.data()))
                .defaultIfEmpty(ResponseEntity.notFound().build());
    }

    /**
     * Every key the farm read out of this file's comments, as a flat object of key to string.
     *
     * <p>Empty, and still 200, for a file that was read and said nothing - most files, since Cura
     * writes no settings fence at all. <strong>404 is reserved for an id the farm does not hold</strong>,
     * which is the one case a caller can act on; a file with nothing to say is a fact rather than an
     * absence, and the two are told apart by asking the store for the record first.
     *
     * <p>Not on {@code GET /api-files/{id}} and not in the listing: a page of a hundred files would
     * carry tens of thousands of entries. What the listing carries is {@code preheat}, two numbers.
     */
    @GetMapping(value = "/{id}/metadata", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, String>>> metadata(@PathVariable UUID id) {
        return offLoop(() -> files.fetch(id).map(held -> files.metadata(id).values()))
                .map(Outcomes::found);
    }

    // 200 for gone (or never there), 409 naming the job for a file a live job still holds (#240).
    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<?>> delete(@PathVariable UUID id) {
        return offLoop(() -> files.delete(id)).map(Outcomes::of);
    }
}
