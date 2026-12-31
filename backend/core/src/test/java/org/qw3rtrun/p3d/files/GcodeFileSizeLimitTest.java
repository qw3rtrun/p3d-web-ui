package org.qw3rtrun.p3d.files;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileTooLarge;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.files.service.GcodeFileRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code p3d.files.max-bytes} through the real service, the real blob store and the real schema
 * (#239): an upload past it leaves no row and no bytes, one exactly at it is an ordinary file. A
 * context of its own because the limit is a property of the store bean, and a 64-byte ceiling would
 * refuse every other test's content.
 */
@SpringBootTest
class GcodeFileSizeLimitTest {

    private static final int LIMIT = 64;

    private static Path root;

    @SpringBootApplication
    static class TestApp {
    }

    @DynamicPropertySource
    static void smallLimit(DynamicPropertyRegistry registry) throws IOException {
        root = Files.createTempDirectory("gcode-limit-");
        root.toFile().deleteOnExit();
        registry.add("p3d.files.root", root::toString);
        registry.add("p3d.files.max-bytes", () -> LIMIT);
    }

    @Autowired
    private GcodeFileService files;

    @Autowired
    private GcodeFileRepository repo;

    private static Flux<ByteBuffer> body(int bytes, char fill) {
        var line = (String.valueOf(fill).repeat(7) + "\n");
        var text = line.repeat(bytes / line.length() + 1).substring(0, bytes);
        // two chunks, so the crossing one is the second and the first has already reached the disk
        int half = bytes / 2;
        return Flux.just(text.substring(0, half), text.substring(half))
                .map(part -> ByteBuffer.wrap(part.getBytes(StandardCharsets.US_ASCII)));
    }

    private static long blobsOnDisk() throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void theServiceStatesTheLimitItEnforces() {
        assertEquals(LIMIT, files.maxBytes());
    }

    @Test
    void anUploadOverTheLimitLeavesNoRowAndNoBlob() throws IOException {
        long rows = repo.count();
        long blobs = blobsOnDisk();

        StepVerifier.create(files.store("too-big.gcode", body(LIMIT + 1, 'X')))
                .expectErrorSatisfies(refused -> assertTrue(refused instanceof FileTooLarge,
                        "refused with " + refused))
                .verify();

        assertEquals(rows, repo.count(), "an over-limit upload must not be recorded");
        assertEquals(blobs, blobsOnDisk(), "and must leave neither a blob nor a temporary file");
    }

    @Test
    void anUploadExactlyAtTheLimitIsStored() throws IOException {
        long blobs = blobsOnDisk();

        StepVerifier.create(files.store("just-fits.gcode", body(LIMIT, 'Y')))
                .assertNext(stored -> {
                    assertEquals(LIMIT, stored.sizeBytes());
                    assertTrue(repo.findById(stored.id()).isPresent());
                })
                .verifyComplete();

        assertEquals(blobs + 1, blobsOnDisk());
    }
}
