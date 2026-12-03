package org.qw3rtrun.p3d.files.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.api.files.Thumbnail;
import org.qw3rtrun.p3d.files.model.GcodeFileEntity;
import org.qw3rtrun.p3d.files.model.GcodeThumbnailEntity;
import org.reactivestreams.Publisher;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The file store, joined to the row that describes it.
 *
 * <p>Two halves that have to agree: {@link GcodeBlobStore} owns the bytes and
 * {@link GcodeFileRepository} owns what is known about them. The order of operations is what keeps
 * them agreeing - the blob is written first and the row second, so the worst a crash between them
 * can do is leave bytes nothing refers to. The other order would leave a row pointing at content
 * that is not there, which is a file that appears in a list and fails when a print starts.
 *
 * <p>The slicer's preview picture is read on the way in too, for every upload whichever door it
 * came through - the Storage tab and the OctoPrint emulation both end in {@link #store} - and kept in
 * {@link GcodeThumbnailRepository}'s table. Files stored before that table existed are read once,
 * after start up, by {@link #backfillThumbnails}.
 */
@Slf4j
@RequiredArgsConstructor
public class GcodeFileServiceImpl implements GcodeFileService {

    private final GcodeFileRepository repo;
    private final GcodeBlobStore blobs;
    private final GcodeThumbnailRepository thumbnails;

    /**
     * Streams the upload to disk, then records it - or finds it was already held. The content is
     * read to its end either way; the dedupe saves the storage, not the transfer, since leaving a
     * re-upload unread would stall the connection. Slicer metadata is read after the bytes have
     * landed, from two bounded windows of the stored file ({@link GcodeBlobStore#headAndTail}) -
     * not accumulated while streaming, which would mean holding whichever part of the file a slicer
     * wrote its summary in, and PrusaSlicer chooses the end.
     */
    @Override
    public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
        return blobs.write(content)
                .flatMap(stored -> Mono.fromCallable(() -> record(name, stored))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    private GcodeFile record(String name, GcodeBlobStore.Stored stored) {
        var existing = repo.findByContentHash(stored.contentHash());
        if (existing.isPresent()) {
            log.info("{} is the same file as {}, so it was not stored twice",
                    name, existing.get().getName());
            return existing.get().describe(readThumbnailOnce(existing.get()));
        }
        var entity = repo.save(new GcodeFileEntity(
                UUID.randomUUID(), name, stored.contentHash(), stored.sizeBytes(),
                stored.lineCount(), LocalDateTime.now(), readSlice(stored.contentHash())));
        log.info("stored {} as {} ({} bytes, {} lines)",
                name, stored.contentHash(), stored.sizeBytes(), stored.lineCount());
        return entity.describe(readThumbnailOnce(entity));
    }

    /**
     * Reads and records the file's picture unless that has already been done, answering whether it
     * has one. The re-upload path asks too, so a file stored before thumbnails existed gets one the
     * moment somebody uploads it again rather than only at the next restart.
     */
    private boolean readThumbnailOnce(GcodeFileEntity entity) {
        var known = thumbnails.findById(entity.getId());
        if (known.isPresent()) {
            return known.get().getMediaType() != null;
        }
        var read = readThumbnail(entity.getContentHash());
        try {
            thumbnails.save(new GcodeThumbnailEntity(entity.getId(), read));
        } catch (DataIntegrityViolationException raced) {
            // the backfill or a concurrent re-upload recorded the same picture first
            log.debug("the thumbnail of {} was recorded concurrently", entity.getName());
        }
        return read.isPresent();
    }

    /** Like a missing slicer header, an unreadable picture is not fatal: the file is still a file. */
    private Optional<Thumbnail> readThumbnail(String contentHash) {
        try {
            return ThumbnailReader.read(blobs.head(contentHash));
        } catch (IOException e) {
            log.warn("could not read the thumbnail of {}", contentHash, e);
            return Optional.empty();
        }
    }

    /**
     * Reads the picture of every file that has never been read - the ones stored before the
     * thumbnail table existed. Each file is read once ever: a file found to have no picture still
     * gets a row saying so. Off the starting thread, since it is file I/O over the whole store and
     * nothing waits for it.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillThumbnails() {
        Schedulers.boundedElastic().schedule(() -> {
            var read = thumbnails.filesRead();
            var unread = repo.findAll().stream().filter(e -> !read.contains(e.getId())).toList();
            if (unread.isEmpty()) {
                return;
            }
            long found = unread.stream().filter(this::readThumbnailOnce).count();
            log.info("read the thumbnails of {} files stored before thumbnails were kept; {} had one",
                    unread.size(), found);
        });
    }

    /** A file whose comments could not be read is still a file, so a failure here is not fatal. */
    private SliceInfo readSlice(String contentHash) {
        try {
            return SliceInfoReader.read(blobs.headAndTail(contentHash));
        } catch (IOException e) {
            log.warn("could not read the slicer header of {}", contentHash, e);
            return SliceInfo.unknown();
        }
    }

    @Override
    public Optional<GcodeFile> fetch(UUID id) {
        return repo.findById(id)
                .map(e -> e.describe(thumbnails.existsByFileIdAndMediaTypeIsNotNull(id)));
    }

    @Override
    public Stream<GcodeFile> fetchAll() {
        var withPicture = thumbnails.filesWithPicture();
        return repo.findAll().stream()
                .sorted(Comparator.comparing(GcodeFileEntity::getUploadedAt, Comparator.reverseOrder()))
                .map(e -> e.describe(withPicture.contains(e.getId())));
    }

    /**
     * The bytes, found by the row and streamed off disk.
     *
     * <p>Two steps and not one because the caller has an id and the store has a hash. The lookup is
     * blocking and the read is not, which is why only the first is scheduled here - the store
     * schedules its own.
     */
    @Override
    public Publisher<ByteBuffer> read(UUID id) {
        return Mono.fromCallable(() -> repo.findById(id))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(found -> found
                        .map(entity -> blobs.read(entity.getContentHash()))
                        .orElseGet(Flux::empty));
    }

    /**
     * Removes the row, and the bytes if nothing else refers to them - checked after the row is gone,
     * the order that cannot delete content out from under a surviving reference. Nothing creates a
     * second row on the same hash today ({@link #store} returns the existing one), so this guards a
     * future in which something does.
     */
    @Override
    public void delete(UUID id) {
        repo.findById(id).ifPresent(entity -> {
            repo.delete(entity);
            repo.flush();
            if (repo.existsByContentHash(entity.getContentHash())) {
                log.info("{} still refers to {}, so the content stays", entity.getName(),
                        entity.getContentHash());
                return;
            }
            blobs.remove(entity.getContentHash());
        });
    }

    @Override
    public Optional<Thumbnail> thumbnail(UUID id) {
        return thumbnails.findById(id).flatMap(GcodeThumbnailEntity::describe);
    }

    @Override
    public Optional<String> shortName(UUID id) {
        return repo.findById(id).map(GcodeFileEntity::getShortName);
    }

    @Override
    public void rememberShortName(UUID id, String shortName) {
        // findById and save are each their own transaction here, like every other multi-step
        // method in this class - so the entity is detached by the time it is mutated, and the
        // mutation needs its own save to reach the row.
        repo.findById(id).ifPresent(entity -> {
            entity.rememberShortName(shortName);
            repo.save(entity);
        });
    }
}
