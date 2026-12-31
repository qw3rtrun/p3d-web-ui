package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.reactivestreams.Publisher;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code DELETE /api-files/{id}} (#240): a file a live job holds is 409 with the refusal as the body -
 * {@code reason} naming the job, which {@code client.ts} shows - and anything else, an unknown id
 * included, is the 200 with no body it always was. The store's own call is off the event loop.
 */
class GcodeFileDeleteStatusTest {

    private final UUID held = UUID.randomUUID();
    private final UUID job = UUID.randomUUID();
    private volatile boolean calledOnALoop;

    private final GcodeFileService files = new GcodeFileService() {
        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            throw new UnsupportedOperationException();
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
            calledOnALoop |= Schedulers.isInNonBlockingThread();
            return held.equals(id)
                    ? new FileOutcome.Refused(id, job, "job " + job + " is QUEUED on this file")
                    : FileOutcome.deleted(id);
        }
    };

    private final WebTestClient client =
            WebTestClient.bindToController(new GcodeFileController(files)).build();

    @Test
    void aFileALiveJobHoldsIsAConflictNamingTheJob() {
        client.delete().uri("/api-files/{id}", held)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.fileId").isEqualTo(held.toString())
                .jsonPath("$.heldBy").isEqualTo(job.toString())
                .jsonPath("$.reason").isEqualTo("job " + job + " is QUEUED on this file");
        assertFalse(calledOnALoop);
    }

    @Test
    void aFileNothingHoldsIsDeletedWithNoBody() {
        client.delete().uri("/api-files/{id}", UUID.randomUUID())
                .exchange()
                .expectStatus().isOk()
                .expectBody().isEmpty();
        assertFalse(calledOnALoop);
    }
}
