package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.Thumbnail;
import org.reactivestreams.Publisher;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code GET /api-files/{id}/thumbnail}: the slicer's picture as an image the page can put straight
 * into an {@code <img src>}, under the media type it actually is, and a 404 for a file with none -
 * the same "not here" every other lookup on this controller answers.
 *
 * <p>Driven through {@link WebTestClient#bindToController} against a hand-written service, as
 * {@link GcodeFileFetchStatusTest} is.
 */
class GcodeFileThumbnailTest {

    private static final UUID PICTURED = UUID.randomUUID();
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01, 0x02};

    private final GcodeFileService files = new GcodeFileService() {
        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            return Mono.empty();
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

        @Override
        public Optional<Thumbnail> thumbnail(UUID id) {
            return PICTURED.equals(id)
                    ? Optional.of(new Thumbnail("image/jpeg", 300, 300, JPEG))
                    : Optional.empty();
        }
    };

    private final WebTestClient client =
            WebTestClient.bindToController(new GcodeFileController(files)).build();

    @Test
    void thePictureIsServedUnderTheMediaTypeItIs() {
        client.get().uri("/api-files/{id}/thumbnail", PICTURED)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.IMAGE_JPEG)
                .expectBody(byte[].class).isEqualTo(JPEG);
    }

    // a stored file never changes, so neither does its picture - the browser need not ask twice.
    @Test
    void thePictureMayBeCachedForAsLongAsTheBrowserLikes() {
        client.get().uri("/api-files/{id}/thumbnail", PICTURED)
                .exchange()
                .expectHeader().value("Cache-Control", value -> assertTrue(
                        value.contains("immutable") && value.contains("private"), value));
    }

    @Test
    void aFileWithNoPictureIsNotFound() {
        client.get().uri("/api-files/{id}/thumbnail", UUID.randomUUID())
                .exchange()
                .expectStatus().isNotFound();
    }
}
