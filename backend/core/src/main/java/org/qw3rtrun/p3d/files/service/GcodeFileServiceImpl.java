package org.qw3rtrun.p3d.files.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.files.FileMetadata;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.FileReferences;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.Preheat;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.api.files.Thumbnail;
import org.qw3rtrun.p3d.files.model.FileMetadataEntity;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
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
 * <p><strong>Ordering alone does not keep them agreeing under dedupe</strong> (#240): a re-upload
 * that skips its write because the blob is there, and a delete that removes the blob because no row
 * is on it, each act on a fact the other is about to change. So {@link #store}'s record is committed
 * inside {@link GcodeBlobStore}'s per-hash lock and {@link #delete}'s check-and-remove runs under the
 * same one; {@code GcodeFileDeleteRaceTest} forces both interleavings. Above that, {@link #delete}
 * and {@link #withFile} share a per-id lock, so a job queued on a file and that file's delete cannot
 * both succeed.
 *
 * <p>The slicer's preview picture and its settings fence are read on the way in too, for every
 * upload whichever door it came through - the Storage tab and the OctoPrint emulation both end in
 * {@link #store} - and kept in {@link GcodeThumbnailRepository}'s and
 * {@link FileMetadataRepository}'s tables. Files stored before either table existed are read once,
 * after start up, by {@link #backfillReadings}: <strong>one listener over one walk of the store</strong>,
 * because two would read every row twice to answer two questions about the same file.
 *
 * <p>Each file is read once <em>ever</em> for each, and what makes that decidable differs between
 * them: a file with no picture still gets a thumbnail row with a null media type, while a file with
 * no metadata would have no rows at all - so the metadata table always gets one row under
 * {@link FileMetadata#READ_MARKER}, whose value is the convention the file was recognised under.
 */
@Slf4j
@RequiredArgsConstructor
public class GcodeFileServiceImpl implements GcodeFileService {

    /** What {@code file_metadata} will take, from changeset 4. A freak line costs its own row. */
    private static final int KEY_LIMIT = 128;
    private static final int VALUE_LIMIT = 4000;

    private final GcodeFileRepository repo;
    private final GcodeBlobStore blobs;
    private final GcodeThumbnailRepository thumbnails;
    private final FileMetadataRepository meta;
    private final FileReferences references;

    /** Per-file-id; always taken before {@link GcodeBlobStore}'s per-hash one, never after. */
    private final StripedLocks ids = new StripedLocks(64);

    /** A store nothing holds references into - for a context with no {@code jobs} module. */
    public GcodeFileServiceImpl(GcodeFileRepository repo, GcodeBlobStore blobs,
                                GcodeThumbnailRepository thumbnails, FileMetadataRepository meta) {
        this(repo, blobs, thumbnails, meta, FileReferences.NONE);
    }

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
        return blobs.write(content, stored -> record(name, stored));
    }

    @Override
    public long maxBytes() {
        return blobs.maxBytes();
    }

    /**
     * The row for these bytes: the one already held, or a new one with its short name chosen here
     * (issue #214). The short name is checked against the table before the insert, and the unique
     * constraint behind it settles the race the check cannot: a concurrent upload that took the same
     * name - or stored the same bytes - first makes this insert fail, and the second try sees it.
     */
    private GcodeFile record(String name, GcodeBlobStore.Stored stored) {
        try {
            return recordOnce(name, stored);
        } catch (DataIntegrityViolationException raced) {
            log.debug("{} raced another upload for its short name or its bytes; trying again", name);
            return recordOnce(name, stored);
        }
    }

    private GcodeFile recordOnce(String name, GcodeBlobStore.Stored stored) {
        var existing = repo.findByContentHash(stored.contentHash());
        if (existing.isPresent()) {
            log.info("{} is the same file as {}, so it was not stored twice",
                    name, existing.get().getName());
            return describe(withShortName(existing.get()));
        }
        var shortName = freeShortName(name);
        var entity = repo.save(new GcodeFileEntity(
                UUID.randomUUID(), name, shortName, stored.contentHash(), stored.sizeBytes(),
                stored.lineCount(), LocalDateTime.now(), readSlice(stored.contentHash())));
        log.info("stored {} as {} ({} bytes, {} lines), {} on a card",
                name, stored.contentHash(), stored.sizeBytes(), stored.lineCount(), shortName);
        return describe(entity);
    }

    /**
     * The first {@link ShortNames#candidate} no stored file goes by. Throws only after
     * {@link ShortNames#ATTEMPTS} misses, which would take that many stored files sharing one name's
     * four-character prefix and fingerprint sequence - a state the farm should hear about, not one it
     * should paper over with a name that overwrites another file on a card.
     */
    private String freeShortName(String name) {
        for (int attempt = 0; attempt < ShortNames.ATTEMPTS; attempt++) {
            var candidate = ShortNames.candidate(name, attempt);
            if (!repo.existsByShortName(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no free short name for " + name + " after "
                + ShortNames.ATTEMPTS + " attempts");
    }

    /** This row, given its short name first if it was stored before #214 and has none yet. */
    private GcodeFileEntity withShortName(GcodeFileEntity entity) {
        if (entity.getShortName() != null) {
            return entity;
        }
        entity.assignShortName(freeShortName(entity.getName()));
        return repo.save(entity);
    }

    /** An upload's own answer, after both readings - so a re-upload is where an older file gets them. */
    private GcodeFile describe(GcodeFileEntity entity) {
        return entity.describe(readThumbnailOnce(entity),
                readMetadataOnce(entity).preheat().orElse(null));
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
     * Reads and records the file's settings fence unless that has already been done, answering with
     * what it says. Like {@link #readThumbnailOnce} the re-upload path asks, so a file stored before
     * this table existed gets its keys the moment somebody uploads it again rather than only at the
     * next restart.
     */
    private FileMetadata readMetadataOnce(GcodeFileEntity entity) {
        var known = meta.findByFileIdOrderByMetaKeyAsc(entity.getId());
        if (!known.isEmpty()) {
            return asMetadata(known);
        }
        var read = readMetadata(entity.getContentHash());
        if (read.isEmpty()) {
            // Nothing is recorded, not even the marker: an I/O failure must not make itself
            // permanent by convincing the backfill this file has been read.
            return FileMetadata.empty();
        }
        try {
            meta.saveAll(rowsOf(entity.getId(), read.get()));
        } catch (DataIntegrityViolationException raced) {
            // the backfill or a concurrent re-upload recorded the same keys first
            log.debug("the settings of {} were recorded concurrently", entity.getName());
        }
        return new FileMetadata(read.get().values());
    }

    /** Like an unreadable picture, an unreadable fence is not fatal: the file is still a file. */
    private Optional<SliceInfoReader.Capture> readMetadata(String contentHash) {
        try {
            return Optional.of(
                    SliceInfoReader.capture(contentHash, blobs.headAndTail(contentHash)));
        } catch (IOException e) {
            log.warn("could not read the slicer settings of {}", contentHash, e);
            return Optional.empty();
        }
    }

    /** The captured keys as rows, plus the marker row that says this file has been read at all. */
    private List<FileMetadataEntity> rowsOf(UUID id, SliceInfoReader.Capture captured) {
        var rows = new ArrayList<FileMetadataEntity>();
        captured.values().forEach((key, value) -> {
            if (key.length() > KEY_LIMIT || value.length() > VALUE_LIMIT) {
                log.warn("a {}-character key with a {}-character value does not fit the metadata"
                        + " table, so that one row of {} was not kept", key.length(), value.length(), id);
                return;
            }
            rows.add(new FileMetadataEntity(id, key, value));
        });
        rows.add(new FileMetadataEntity(id, FileMetadata.READ_MARKER, captured.dialect()));
        return rows;
    }

    /**
     * Reads the picture and the settings of every file that has never been read for each - the ones
     * stored before those tables existed. One walk of the store answers both questions, and each
     * file is read once ever for each. Off the starting thread, since it is file I/O over the whole
     * store and nothing waits for it.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void backfillReadings() {
        Schedulers.boundedElastic().schedule(() -> {
            backfillShortNames();
            var picturesRead = thumbnails.filesRead();
            var settingsRead = meta.filesRead(FileMetadata.READ_MARKER);
            var all = repo.findAll();

            var unpictured = all.stream().filter(e -> !picturesRead.contains(e.getId())).toList();
            if (!unpictured.isEmpty()) {
                long found = unpictured.stream().filter(this::readThumbnailOnce).count();
                log.info("read the thumbnails of {} files stored before thumbnails were kept;"
                        + " {} had one", unpictured.size(), found);
            }

            var unread = all.stream().filter(e -> !settingsRead.contains(e.getId())).toList();
            if (!unread.isEmpty()) {
                long found = unread.stream().filter(e -> !readMetadataOnce(e).isEmpty()).count();
                log.info("read the slicer settings of {} files stored before they were kept;"
                        + " {} said something", unread.size(), found);
            }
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
                .map(e -> e.describe(thumbnails.existsByFileIdAndMediaTypeIsNotNull(id),
                        asMetadata(meta.findByFileIdAndMetaKeyIn(id, FileMetadata.PREHEAT_KEYS))
                                .preheat().orElse(null)));
    }

    @Override
    public Stream<GcodeFile> fetchAll() {
        var withPicture = thumbnails.filesWithPicture();
        var preheats = preheats();
        return repo.findAll().stream()
                .sorted(Comparator.comparing(GcodeFileEntity::getUploadedAt, Comparator.reverseOrder()))
                .map(e -> e.describe(withPicture.contains(e.getId()), preheats.get(e.getId())));
    }

    /**
     * The two preheat keys for every file in one query, the way {@code filesWithPicture()} already
     * does for pictures - a listing of a hundred files must cost one round trip and not a hundred.
     */
    private Map<UUID, Preheat> preheats() {
        var byFile = new HashMap<UUID, Map<String, String>>();
        for (var row : meta.findByMetaKeyIn(FileMetadata.PREHEAT_KEYS)) {
            byFile.computeIfAbsent(row.getFileId(), f -> new HashMap<>())
                    .put(row.getMetaKey(), row.getMetaValue());
        }
        var preheats = new HashMap<UUID, Preheat>();
        byFile.forEach((id, values) ->
                new FileMetadata(values).preheat().ifPresent(p -> preheats.put(id, p)));
        return preheats;
    }

    @Override
    public FileMetadata metadata(UUID id) {
        return asMetadata(meta.findByFileIdOrderByMetaKeyAsc(id));
    }

    private static FileMetadata asMetadata(List<FileMetadataEntity> rows) {
        var values = new LinkedHashMap<String, String>();
        rows.forEach(row -> values.put(row.getMetaKey(), row.getMetaValue()));
        return new FileMetadata(values);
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
     * Refused while {@link FileReferences} names a holder; otherwise the row goes, then the bytes if
     * no row is on them any more. Under the id's lock, so a {@link #withFile} reference - a job being
     * queued - is either committed before the check or finds no file; the bytes' check-and-remove is
     * under the hash's lock in {@link GcodeBlobStore#removeUnlessReferenced}, so a re-upload of the
     * same bytes in flight is either counted or re-publishes them. Each repository call commits on its
     * own, which is what makes the row's absence visible to that re-upload - this must not be called
     * inside a transaction.
     */
    @Override
    public FileOutcome delete(UUID id) {
        return ids.get(id, () -> {
            var found = repo.findById(id);
            if (found.isEmpty()) {
                return FileOutcome.deleted(id);
            }
            var hold = references.holdOn(id);
            if (hold.isPresent()) {
                log.info("{} was not deleted: {}", found.get().getName(), hold.get().reason());
                return new FileOutcome.Refused(id, hold.get().holder(), hold.get().reason());
            }
            var entity = found.get();
            var hash = entity.getContentHash();
            repo.delete(entity);
            repo.flush();
            if (!blobs.removeUnlessReferenced(hash, () -> repo.existsByContentHash(hash))) {
                log.info("{} is still stored under another record, so the content stays", hash);
            }
            return FileOutcome.deleted(id);
        });
    }

    /** Holds {@link #delete} of this id off until {@code use} returns - see the interface. */
    @Override
    public <T> Optional<T> withFile(UUID id, Function<GcodeFile, T> use) {
        return ids.get(id, () -> fetch(id).map(use));
    }

    @Override
    public Optional<Thumbnail> thumbnail(UUID id) {
        return thumbnails.findById(id).flatMap(GcodeThumbnailEntity::describe);
    }

    /**
     * The short name of this file, assigned on the spot if it was stored before #214 and the
     * backfill has not reached it yet - so an upload to a card never has to go without one.
     */
    @Override
    public Optional<String> shortName(UUID id) {
        // findById and save are each their own transaction here, like every other multi-step
        // method in this class - so the entity is detached by the time it is mutated, and the
        // mutation needs its own save to reach the row.
        return repo.findById(id).map(this::withShortName).map(GcodeFileEntity::getShortName);
    }

    /**
     * Gives every row stored before issue #214 a short name, oldest first - so where changeset 5
     * cleared a duplicate, the file that kept the name is the one uploaded first. Part of
     * {@link #backfillReadings}'s walk, and first in it, since it reads no blob and is the one
     * reading a card listing depends on.
     */
    public void backfillShortNames() {
        var unnamed = repo.findByShortNameIsNullOrderByUploadedAtAsc();
        for (var entity : unnamed) {
            try {
                withShortName(entity);
            } catch (DataIntegrityViolationException raced) {
                // an upload of the same name took the candidate between the check and this save;
                // the file is named on its next upload to a card instead (shortName above)
                log.warn("could not name {} for a card yet: {}", entity.getName(), raced.getMessage());
            }
        }
        if (!unnamed.isEmpty()) {
            log.info("gave {} files stored before short names were chosen at landing a short name",
                    unnamed.size());
        }
    }
}
