package org.qw3rtrun.p3d.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.qw3rtrun.p3d.api.files.FileTooLarge;
import org.qw3rtrun.p3d.files.service.GcodeBlobStore;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bytes: hashed, counted and written without ever being held. No Spring and no database. The
 * memory question is answered deterministically - by counting what is in flight - rather than by
 * measuring a heap and hoping.
 */
class GcodeBlobStoreTest {

    @TempDir
    Path root;

    private GcodeBlobStore store() {
        return new GcodeBlobStore(root);
    }

    private static ByteBuffer chunk(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(String text) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Test
    void itHashesCountsAndSizesInOnePass() {
        var content = "G28\nG1 X10\nG1 X20\n";

        StepVerifier.create(store().write(Flux.just(chunk(content))))
                .assertNext(stored -> {
                    assertEquals(sha256(content), stored.contentHash());
                    assertEquals(content.length(), stored.sizeBytes());
                    assertEquals(3, stored.lineCount());
                })
                .verifyComplete();
    }

    /** A chunk boundary is not a line boundary, and the counting must not care where they fall. */
    @Test
    void aLineSplitAcrossChunksIsStillOneLine() {
        StepVerifier.create(store().write(Flux.just(chunk("G1 X"), chunk("10\nG1 "), chunk("X20\n"))))
                .assertNext(stored -> {
                    assertEquals(2, stored.lineCount());
                    assertEquals(sha256("G1 X10\nG1 X20\n"), stored.contentHash());
                })
                .verifyComplete();
    }

    // counting newlines alone would report one fewer, and slicers omitting the final terminator are
    // common - plan item C4 measures progress against this number.
    @Test
    void aFileWithNoTrailingNewlineStillCountsItsLastLine() {
        StepVerifier.create(store().write(Flux.just(chunk("G28\nG1 X10"))))
                .assertNext(stored -> assertEquals(2, stored.lineCount()))
                .verifyComplete();
    }

    @Test
    void anEmptyFileHasNoLines() {
        StepVerifier.create(store().write(Flux.empty()))
                .assertNext(stored -> {
                    assertEquals(0, stored.sizeBytes());
                    assertEquals(0, stored.lineCount());
                })
                .verifyComplete();
    }

    /**
     * The memory proof, a count rather than a measurement: a heap-watching test proves nothing,
     * since a garbage collector can make any implementation look fine, so what is asserted is how
     * many chunks the store has asked for and not finished with - one, throughout. It bites:
     * {@code reduce}/{@code doOnNext} both request {@code Long.MAX_VALUE} and would show 2048 here;
     * {@code toIterable} would show up to its queue size.
     */
    @Test
    void theUploadNeverAsksForMoreThanOneChunk() {
        var largestRequest = new AtomicLong();
        var totalRequested = new AtomicLong();

        Flux<ByteBuffer> content = Flux.range(0, 2048)
                .map(i -> chunk("G1 X" + i + "\n"))
                .doOnRequest(n -> {
                    largestRequest.accumulateAndGet(n, Math::max);
                    totalRequested.addAndGet(n);
                });

        StepVerifier.create(store().write(content))
                .assertNext(stored -> assertEquals(2048, stored.lineCount()))
                .verifyComplete();

        assertEquals(1, largestRequest.get(),
                "the store asked for " + largestRequest.get() + " chunks at once; it may ask for one");
        assertTrue(totalRequested.get() >= 2048,
                "and it must ask once per chunk rather than once for everything, but it asked "
                        + totalRequested.get() + " times for 2048 chunks");
    }

    // asserted on the filesystem, not the return value, since the hash looks identical either way.
    @Test
    void theSameBytesAreNotStoredTwice() throws Exception {
        var content = "G28\nG1 X10\n";
        var store = store();

        StepVerifier.create(store.write(Flux.just(chunk(content)))).expectNextCount(1).verifyComplete();
        StepVerifier.create(store.write(Flux.just(chunk(content)))).expectNextCount(1).verifyComplete();

        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(1, files.filter(Files::isRegularFile).count(),
                    "two uploads of the same file must leave one blob and no temporary files");
        }
    }

    /** Different bytes are different files, which is the other half of the same claim. */
    @Test
    void differentBytesAreStoredSeparately() throws Exception {
        var store = store();

        StepVerifier.create(store.write(Flux.just(chunk("G28\n")))).expectNextCount(1).verifyComplete();
        StepVerifier.create(store.write(Flux.just(chunk("G29\n")))).expectNextCount(1).verifyComplete();

        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(2, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void whatWasWrittenIsWhatIsReadBack() {
        var content = "G28\nG1 X10\nG1 X20\n";
        var store = store();
        var hash = sha256(content);

        StepVerifier.create(store.write(Flux.just(chunk(content)))).expectNextCount(1).verifyComplete();

        var read = Flux.from(store.read(hash))
                .map(buffer -> StandardCharsets.UTF_8.decode(buffer).toString())
                .reduce("", String::concat);

        StepVerifier.create(read).expectNext(content).verifyComplete();
    }

    /** A download holds one chunk at a time too - the same claim, the other direction. */
    @Test
    void theDownloadHoldsOneChunkAtATime() {
        var content = "G1 X1\n".repeat(50_000);
        var store = store();

        StepVerifier.create(store.write(Flux.just(chunk(content)))).expectNextCount(1).verifyComplete();

        StepVerifier.create(store.read(sha256(content)), 1)
                .expectNextCount(1)
                .thenCancel()
                .verify();
    }

    @Test
    void aFailedUploadLeavesNothingBehind() throws Exception {
        var store = store();

        StepVerifier.create(store.write(Flux.concat(
                        Flux.just(chunk("G28\n")),
                        Flux.error(new IllegalStateException("the client went away")))))
                .verifyError(IllegalStateException.class);

        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(0, files.filter(Files::isRegularFile).count(),
                    "a half-written upload must not be left in the store or in the temp directory");
        }
    }

    // ---------------------------------------------------------------- the ceiling (#239)

    /** Over the limit by one byte: refused, and nothing on disk - not the blob, not the temp file. */
    @Test
    void aFileOverTheLimitIsRefusedAndLeavesNothingBehind() throws Exception {
        StepVerifier.create(new GcodeBlobStore(root, 10).write(Flux.just(chunk("G28\n"), chunk("G1 X10\n"))))
                .expectErrorSatisfies(refused -> {
                    assertTrue(refused instanceof FileTooLarge, "refused with " + refused);
                    assertEquals(10, ((FileTooLarge) refused).limitBytes());
                })
                .verify();

        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(0, files.filter(Files::isRegularFile).count(),
                    "an over-limit upload must leave neither a blob nor a temporary file");
        }
    }

    /** The limit is inclusive: a file of exactly {@code max-bytes} is a file this farm stores. */
    @Test
    void aFileExactlyAtTheLimitIsStored() {
        StepVerifier.create(new GcodeBlobStore(root, 11).write(Flux.just(chunk("G28\n"), chunk("G1 X10\n"))))
                .assertNext(stored -> assertEquals(11, stored.sizeBytes()))
                .verifyComplete();
    }

    /**
     * A body with no length - chunked, or a client that never stops - is refused at the chunk that
     * crosses the limit, and the store stops asking for more. That is what "while streaming" means:
     * the refusal costs at most {@code max-bytes} of disk and one chunk past it of reading.
     */
    @Test
    void anEndlessBodyIsCutOffAtTheChunkThatCrossesTheLimit() throws Exception {
        var delivered = new AtomicLong();
        var cancelled = new AtomicBoolean();
        Flux<ByteBuffer> endless = Flux.<ByteBuffer>generate(sink -> sink.next(chunk("G1 X1\n")))
                .take(1000)  // a bound for the test, not for the store: unbounded, a regression would hang
                .doOnNext(chunk -> delivered.incrementAndGet())
                .doOnCancel(() -> cancelled.set(true));

        StepVerifier.create(new GcodeBlobStore(root, 60).write(endless))
                .expectError(FileTooLarge.class)
                .verify(Duration.ofSeconds(10));

        assertEquals(11, delivered.get(), "ten six-byte chunks fit in 60 bytes; the eleventh crosses it");
        assertTrue(cancelled.get(), "the body must be cancelled, not read to its end");
        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(0, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void removingTheBytesRemovesThem() {
        var store = store();
        var hash = sha256("G28\n");

        StepVerifier.create(store.write(Flux.just(chunk("G28\n")))).expectNextCount(1).verifyComplete();
        assertTrue(store.holds(hash));

        assertTrue(store.removeUnlessReferenced(hash, () -> false));

        assertFalse(store.holds(hash));
    }

    @Test
    void bytesSomethingStillPointsAtAreKept() {
        var store = store();
        var hash = sha256("G29\nG28\n");

        StepVerifier.create(store.write(Flux.just(chunk("G29\nG28\n")))).expectNextCount(1).verifyComplete();

        assertFalse(store.removeUnlessReferenced(hash, () -> true));
        assertTrue(store.holds(hash));
    }

    /**
     * The commit runs under the hash's lock, so a removal of the same bytes - started while the commit
     * is open - checks only after it has finished. The bounded wait gives an unlocked removal its chance
     * to run first; it decides nothing for a locked one.
     */
    @Test
    void aRemovalWaitsForACommitOnTheSameBytes() throws Exception {
        var store = store();
        var hash = sha256("G30\n");
        var order = new CopyOnWriteArrayList<String>();
        var committing = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var write = store.write(Flux.just(chunk("G30\n")), stored -> {
            committing.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            order.add("committed");
            return stored;
        }).toFuture();
        assertTrue(committing.await(10, TimeUnit.SECONDS));

        var removal = CompletableFuture.supplyAsync(
                () -> store.removeUnlessReferenced(hash, () -> order.add("checked") && false));
        try {
            removal.get(500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException heldBack) {
            // the lock holding it
        }
        release.countDown();
        write.get(10, TimeUnit.SECONDS);
        assertTrue(removal.get(10, TimeUnit.SECONDS));

        assertEquals(List.of("committed", "checked"), order);
    }
}
