package org.qw3rtrun.p3d.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.FileReferences;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.files.service.FileMetadataRepository;
import org.qw3rtrun.p3d.files.service.GcodeBlobStore;
import org.qw3rtrun.p3d.files.service.GcodeFileRepository;
import org.qw3rtrun.p3d.files.service.GcodeFileServiceImpl;
import org.qw3rtrun.p3d.files.service.GcodeThumbnailRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #240: a delete and an upload of the same bytes, interleaved at the two points where the old
 * {@code delete} and {@code store} each read a fact and acted on it later. Each test parks one side
 * at its step through a repository proxy, runs the other side to completion (or for as long as it
 * can get), then releases - so the interleaving is forced rather than hoped for.
 *
 * <p>The verdict is the invariant, not the order: <strong>a row on a hash always has its blob</strong>.
 * Unfixed, both tests leave a row whose content is gone - a file that lists fine and fails when a
 * print starts. Fixed, the parked side holds the hash and the other one waits, and the invariant holds
 * whichever finishes first. The bounded wait is for the side that is <em>expected</em> to block once
 * fixed; its length decides nothing about the verdict.
 */
@SpringBootTest
class GcodeFileDeleteRaceTest {

    @SpringBootApplication
    static class TestApp {
    }

    @DynamicPropertySource
    static void blobRoot(DynamicPropertyRegistry registry) throws IOException {
        var root = Files.createTempDirectory("gcode-race-");
        root.toFile().deleteOnExit();
        registry.add("p3d.files.root", root::toString);
    }

    @Autowired
    private GcodeFileRepository realRepo;

    @Autowired
    private GcodeBlobStore blobs;

    @Autowired
    private GcodeThumbnailRepository thumbnails;

    @Autowired
    private FileMetadataRepository meta;

    /** Park the next call of one repository method, before it runs or after it answered, until released. */
    private final AtomicReference<String> parkBefore = new AtomicReference<>();
    private final AtomicReference<String> parkAfter = new AtomicReference<>();
    private CountDownLatch parked;
    private CountDownLatch release;

    /** What the stand-in for the job queue says holds each file. */
    private final Map<UUID, FileReferences.Hold> holds = new ConcurrentHashMap<>();

    private GcodeFileServiceImpl service;

    @BeforeEach
    void build() {
        parked = new CountDownLatch(1);
        release = new CountDownLatch(1);
        var repo = (GcodeFileRepository) Proxy.newProxyInstance(
                GcodeFileRepository.class.getClassLoader(),
                new Class<?>[]{GcodeFileRepository.class},
                (proxy, method, args) -> {
                    if (parkBefore.compareAndSet(method.getName(), null)) {
                        park();
                    }
                    Object answer;
                    try {
                        answer = method.invoke(realRepo, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (parkAfter.compareAndSet(method.getName(), null)) {
                        park();
                    }
                    return answer;
                });
        service = new GcodeFileServiceImpl(repo, blobs, thumbnails, meta,
                fileId -> Optional.ofNullable(holds.get(fileId)));
    }

    private void park() throws InterruptedException {
        parked.countDown();
        assertTrue(release.await(10, TimeUnit.SECONDS), "never released");
    }

    @AfterEach
    void unpark() {
        parkBefore.set(null);
        parkAfter.set(null);
        release.countDown();
    }

    private static String contentOf(String marker) {
        return ";FLAVOR:Marlin\nG28\nG1 X" + marker + "\n";
    }

    private GcodeFile store(String name, String content) {
        return Mono.from(service.store(name, Flux.just(
                ByteBuffer.wrap(content.getBytes(StandardCharsets.US_ASCII))))).block();
    }

    /** Waits for {@code side} for a bounded time; a timeout is the fixed code holding it back. */
    private static void letItRun(CompletableFuture<?> side) throws Exception {
        try {
            side.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException heldBack) {
            // expected once the two are serialised on the hash
        }
    }

    private void assertEveryRowHasItsContent(String hash, String content) {
        var row = realRepo.findByContentHash(hash);
        if (row.isEmpty()) {
            return; // the delete won outright: no row, and nothing to orphan
        }
        assertTrue(blobs.holds(hash), "a row on " + hash + " survived with no content behind it");
        var read = Flux.from(service.read(row.get().getId()))
                .map(b -> StandardCharsets.US_ASCII.decode(b).toString())
                .reduce("", String::concat)
                .block();
        assertEquals(content, read);
    }

    /**
     * The upload has already seen the blob and skipped writing it, and is about to look for a row;
     * the delete runs in that gap, finds no other row and removes the blob; the upload then inserts a
     * row on content that is gone.
     */
    @Test
    void aDeleteBetweenAnUploadsSkippedWriteAndItsRowCannotOrphanTheRow() throws Exception {
        var content = contentOf("240-1");
        var original = store("original.gcode", content);

        parkBefore.set("findByContentHash");
        var upload = CompletableFuture.supplyAsync(() -> store("again.gcode", content));
        assertTrue(parked.await(10, TimeUnit.SECONDS), "the upload never reached its row");

        var delete = CompletableFuture.runAsync(() -> service.delete(original.id()));
        letItRun(delete);
        release.countDown();
        upload.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);

        assertEveryRowHasItsContent(original.contentHash(), content);
    }

    /**
     * The delete has removed the row and found nothing else on the hash, and is about to remove the
     * blob; a re-upload runs in that gap, sees the blob, skips its write and inserts a row; the delete
     * then removes the blob from under it.
     */
    @Test
    void anUploadBetweenADeletesCheckAndItsRemovalCannotOrphanTheRow() throws Exception {
        var content = contentOf("240-2");
        var original = store("original.gcode", content);

        parkAfter.set("existsByContentHash");
        var delete = CompletableFuture.runAsync(() -> service.delete(original.id()));
        assertTrue(parked.await(10, TimeUnit.SECONDS), "the delete never reached its check");

        var upload = CompletableFuture.supplyAsync(() -> store("again.gcode", content));
        letItRun(upload);
        release.countDown();
        delete.get(10, TimeUnit.SECONDS);
        upload.get(10, TimeUnit.SECONDS);

        assertEveryRowHasItsContent(original.contentHash(), content);
    }

    /** A file a live job holds is refused with the holder named, and keeps its row and its bytes. */
    @Test
    void aFileSomethingHoldsIsRefusedAndKeepsItsRowAndItsBytes() {
        var content = contentOf("240-3");
        var file = store("held.gcode", content);
        var job = UUID.randomUUID();
        holds.put(file.id(), new FileReferences.Hold(job, "job " + job + " is QUEUED on this file"));

        var refused = assertInstanceOf(FileOutcome.Refused.class, service.delete(file.id()));

        assertEquals(job, refused.heldBy());
        assertTrue(refused.reason().contains(job.toString()), refused.reason());
        assertTrue(realRepo.findById(file.id()).isPresent(), "the row stays");
        assertEveryRowHasItsContent(file.contentHash(), content);
    }

    @Test
    void anUnknownFileIsAlreadyDeleted() {
        var unknown = UUID.randomUUID();
        assertEquals(FileOutcome.deleted(unknown), service.delete(unknown));
    }

    /**
     * A job being queued writes its reference inside {@code withFile}; a delete arriving meanwhile
     * waits for it and then sees it, so the two cannot both succeed.
     */
    @Test
    void aReferenceRecordedWhileTheFileIsHeldIsSeenByTheDelete() throws Exception {
        var file = store("queued.gcode", contentOf("240-4"));
        var job = UUID.randomUUID();

        var queue = CompletableFuture.supplyAsync(() -> service.withFile(file.id(), held -> {
            try {
                park();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            holds.put(held.id(), new FileReferences.Hold(job, "job " + job + " is QUEUED on this file"));
            return held;
        }));
        assertTrue(parked.await(10, TimeUnit.SECONDS), "the queue never got hold of the file");

        var delete = CompletableFuture.supplyAsync(() -> service.delete(file.id()));
        letItRun(delete);
        release.countDown();

        assertTrue(queue.get(10, TimeUnit.SECONDS).isPresent(), "the file was there to queue");
        assertInstanceOf(FileOutcome.Refused.class, delete.get(10, TimeUnit.SECONDS));
        assertTrue(realRepo.findById(file.id()).isPresent());
    }
}
