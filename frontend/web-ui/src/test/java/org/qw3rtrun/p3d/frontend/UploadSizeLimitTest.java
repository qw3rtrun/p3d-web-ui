package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.qw3rtrun.p3d.api.files.FileTooLarge;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.api.jobs.JobService;
import org.qw3rtrun.p3d.frontend.security.PrinterApiKeyAuthentication;
import org.reactivestreams.Publisher;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code p3d.files.max-bytes} at both upload doors (#239): {@code POST /api-files}, a raw body, and
 * {@code POST /octoprint/api/files/local}, a multipart one. Over the limit is 413 and nothing is
 * stored; exactly at it is an ordinary upload.
 *
 * <p>The store here is a fake that counts the way {@code GcodeBlobStore} does and fails with the same
 * {@link FileTooLarge} - that the real store leaves no row and no blob is
 * {@code GcodeFileSizeLimitTest}'s claim in {@code :backend:core}, which this module cannot name.
 * What is asserted here is what each controller makes of the refusal, and the two refusals that
 * happen <em>before</em> the store sees a byte: a declared {@code Content-Length} over the limit, and
 * a multipart part spilled to disk past it.
 */
class UploadSizeLimitTest {

    private static final int LIMIT = 64;
    private static final UUID MACHINE = UUID.randomUUID();

    @TempDir
    Path spill;

    /** Every name the fake store was asked to store, whether or not it got there. */
    private final List<String> asked = new ArrayList<>();
    /** Every name it actually recorded - the fake's "row". */
    private final List<String> recorded = new ArrayList<>();
    private final List<String> queued = new ArrayList<>();
    private final AtomicLong declaredLength = new AtomicLong(Long.MIN_VALUE);

    private final GcodeFileService files = new GcodeFileService() {
        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            asked.add(name);
            var size = new AtomicLong();
            return Flux.from(content)
                    .concatMap(chunk -> size.addAndGet(chunk.remaining()) > LIMIT
                            ? Mono.error(new FileTooLarge(LIMIT)) : Mono.just(chunk), 1)
                    .then(Mono.fromSupplier(() -> {
                        recorded.add(name);
                        return new GcodeFile(UUID.randomUUID(), name, null, "a".repeat(64), size.get(), 1L,
                                LocalDateTime.of(2026, 12, 31, 12, 0), SliceInfo.unknown(), false);
                    }));
        }

        @Override
        public long maxBytes() {
            return LIMIT;
        }

        @Override
        public Optional<GcodeFile> fetch(UUID id) {
            return Optional.empty();
        }

        @Override
        public Stream<GcodeFile> fetchAll() {
            return Stream.empty();
        }

        @Override
        public Publisher<ByteBuffer> read(UUID id) {
            return Flux.empty();
        }

        @Override
        public FileOutcome delete(UUID id) {
            return FileOutcome.deleted(id);
        }
    };

    /** No upload in this class asks to print, so any call on the queue is recorded as a failure of the test. */
    private final JobService jobs = (JobService) java.lang.reflect.Proxy.newProxyInstance(
            JobService.class.getClassLoader(), new Class<?>[]{JobService.class}, (proxy, method, args) -> {
                queued.add(method.getName());
                throw new UnsupportedOperationException("nothing here should reach the print queue");
            });

    private static byte[] bytes(int count) {
        var line = "G1 X1\n";
        return line.repeat(count / line.length() + 1).substring(0, count).getBytes();
    }

    private static Flux<DataBuffer> chunked(int count) {
        var all = bytes(count);
        int half = count / 2;
        var factory = DefaultDataBufferFactory.sharedInstance;
        return Flux.just(factory.wrap(java.util.Arrays.copyOfRange(all, 0, half)),
                factory.wrap(java.util.Arrays.copyOfRange(all, half, count)));
    }

    // ---------------------------------------------------------------- POST /api-files

    private WebTestClient files() {
        return WebTestClient.bindToController(new GcodeFileController(files))
                .webFilter((exchange, chain) -> {
                    declaredLength.set(exchange.getRequest().getHeaders().getContentLength());
                    return chain.filter(exchange);
                })
                .build();
    }

    /** Refused on the header alone: the store is never asked, so not a byte of the body is read. */
    @Test
    void aDeclaredLengthOverTheLimitIsRefusedBeforeTheBodyIsRead() {
        files().post().uri("/api-files").header("X-File-Name", "big.gcode")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(bytes(LIMIT + 1))
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.reason").value(reason -> assertTrue(
                        String.valueOf(reason).contains(String.valueOf(LIMIT)), "names the limit: " + reason))
                .jsonPath("$.limitBytes").isEqualTo(LIMIT);

        assertEquals(LIMIT + 1, declaredLength.get(), "the request did declare its length");
        assertEquals(List.of(), asked, "a declared over-limit body must not reach the store");
    }

    /** No {@code Content-Length} at all: only counting can catch it, and the store's count is the one. */
    @Test
    void aChunkedBodyOverTheLimitIsRefusedWhileItStreams() {
        files().post().uri("/api-files").header("X-File-Name", "chunked.gcode")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(chunked(LIMIT + 1), DataBuffer.class)
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.reason").exists()
                .jsonPath("$.limitBytes").isEqualTo(LIMIT);

        assertEquals(-1, declaredLength.get(), "the body must have been sent without a length");
        assertEquals(List.of("chunked.gcode"), asked);
        assertEquals(List.of(), recorded, "and nothing may be recorded for it");
    }

    @Test
    void aBodyExactlyAtTheLimitIsStored() {
        files().post().uri("/api-files").header("X-File-Name", "fits.gcode")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(bytes(LIMIT))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.sizeBytes").isEqualTo(LIMIT);

        assertEquals(List.of("fits.gcode"), recorded);
    }

    @Test
    void aChunkedBodyExactlyAtTheLimitIsStored() {
        files().post().uri("/api-files").header("X-File-Name", "fits.gcode")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(chunked(LIMIT), DataBuffer.class)
                .exchange()
                .expectStatus().isOk();

        assertEquals(List.of("fits.gcode"), recorded);
    }

    // ---------------------------------------------------------------- POST /octoprint/api/files/local

    /**
     * The controller with the multipart reader configured the way production configures it -
     * {@link UploadLimits#bound} from the store's own limit - and with an in-memory threshold of 16
     * bytes, so a part of any size this class sends spills to {@link #spill} as it would at 256 KiB.
     */
    private WebTestClient slicer() {
        var authentication = new PrinterApiKeyAuthentication(MACHINE);
        return WebTestClient.bindToController(new OctoPrintController(files, jobs))
                .httpMessageCodecs(configurer -> configurer.defaultCodecs().configureDefaultCodec(codec -> {
                    if (codec instanceof DefaultPartHttpMessageReader reader) {
                        reader.setMaxInMemorySize(16);
                        try {
                            reader.setFileStorageDirectory(spill);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                    UploadLimits.bound(codec, files.maxBytes());
                }))
                .webFilter((exchange, chain) -> chain.filter(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)))
                .build();
    }

    private static BodyInserters.MultipartInserter multipart(int... fileSizes) {
        var body = new MultipartBodyBuilder();
        for (int i = 0; i < fileSizes.length; i++) {
            var name = i == 0 ? "file" : "extra" + i;
            var filename = "part" + i + ".gcode";
            body.part(name, new ByteArrayResource(bytes(fileSizes[i])) {
                @Override
                public String getFilename() {
                    return filename;
                }
            }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        }
        body.part("select", "true").contentType(MediaType.TEXT_PLAIN);
        return BodyInserters.fromMultipartData(body.build());
    }

    private long spilledFiles() throws IOException {
        try (Stream<Path> walk = Files.walk(spill)) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    /** The part spills past the limit, so the multipart reader refuses it and the store never sees it. */
    @Test
    void aSlicerPartOverTheLimitIsRefusedBeforeItReachesTheStore() throws IOException {
        slicer().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(multipart(LIMIT + 1))
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody()
                .jsonPath("$.error").value(error -> assertTrue(
                        String.valueOf(error).contains(String.valueOf(LIMIT)), "names the limit: " + error));

        assertEquals(List.of(), asked, "the store must not be handed a part the reader refused");
        assertEquals(List.of(), queued);
        assertEquals(0, spilledFiles(), "and the spill must not be left on disk");
    }

    /**
     * A part that spilled whole and was handed over, followed by one that is refused: the first one's
     * temp file is this controller's to delete, since the request failed before it could be used.
     */
    @Test
    void aPartAlreadySpilledIsDeletedWhenALaterPartIsRefused() throws IOException {
        slicer().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(multipart(LIMIT, LIMIT + 1))
                .exchange()
                .expectStatus().isEqualTo(413)
                .expectBody().jsonPath("$.error").exists();

        assertEquals(List.of(), recorded);
        assertEquals(0, spilledFiles(), "no spilled part may outlive the request");
    }

    /** The store's own refusal, in OctoPrint's error shape rather than the farm's. */
    @Test
    void theStoresRefusalIsASlicerShaped413() {
        var refusing = new OctoPrintController(files, jobs);
        var response = refusing.upload(Flux.just(new InMemoryFilePart("file", "big.gcode", bytes(LIMIT + 1))))
                .contextWrite(ReactiveSecurityContextHolder
                        .withAuthentication(new PrinterApiKeyAuthentication(MACHINE)))
                .block();

        assertEquals(413, response.getStatusCode().value());
        assertTrue(response.getBody() instanceof OctoPrintController.Failed failed
                        && failed.error().contains(String.valueOf(LIMIT)),
                "OctoPrint's {\"error\": ...} naming the limit, but was " + response.getBody());
        assertEquals(List.of("big.gcode"), asked);
        assertEquals(List.of(), recorded);
        assertEquals(List.of(), queued);
    }

    @Test
    void aSlicerPartExactlyAtTheLimitIsStored() throws IOException {
        slicer().post().uri("/octoprint/api/files/local")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(multipart(LIMIT))
                .exchange()
                .expectStatus().isCreated();

        assertEquals(List.of("part0.gcode"), recorded);
        assertEquals(0, spilledFiles(), "the part is released once stored");
    }

    /** A file part as the multipart reader hands one over, with its bytes in memory. */
    private record InMemoryFilePart(String name, String filename, byte[] bytes) implements FilePart {

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.EMPTY;
        }

        @Override
        public Flux<DataBuffer> content() {
            return Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes));
        }

        @Override
        public Mono<Void> delete() {
            return Mono.empty();
        }

        @Override
        public Mono<Void> transferTo(Path dest) {
            return Mono.error(new UnsupportedOperationException());
        }
    }
}
