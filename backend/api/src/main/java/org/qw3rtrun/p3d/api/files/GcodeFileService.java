package org.qw3rtrun.p3d.api.files;

import org.reactivestreams.Publisher;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The farm's G-code file store.
 *
 * <p>Nothing here holds a file in memory - the signatures enforce it. A sliced part is tens to
 * hundreds of megabytes, so bytes go in and come out as a {@link Publisher}, never a
 * {@code byte[]} or a {@code String}.
 *
 * <p>{@link ByteBuffer}, not Spring's {@code DataBuffer}: {@code api} must stay free of
 * frameworks, so the web layer converts at its own edge, where it already owns the pooled
 * buffer's lifetime - one copy per chunk, bounded since chunks are tens of kilobytes.
 *
 * <p>Every method that touches the database is blocking, as the rest of the persistence side is;
 * the web layer schedules them off the event loop (see {@code BlockingBoundaryTest}).
 */
public interface GcodeFileService {

    /**
     * Stores a file, answering with what it turned out to be. The same bytes stored twice are one
     * file: the content is hashed as it streams, and a hash already held is read to its end,
     * discarded, and returns the existing record under its original name - so two jobs on
     * identical bytes refer to one file rather than forcing recovery to guess which copy printed.
     *
     * <p>A file longer than {@link #maxBytes} is refused while it streams: the publisher fails with
     * {@link FileTooLarge} at the chunk that crosses the limit, the body is cancelled rather than
     * read to its end, and nothing of it is kept - no blob, no temp file, no row. That is the one
     * error this publisher answers on purpose.
     *
     * @param content the bytes, streamed. Consumed at most once, and only as far as the limit
     * @return the stored file, new or already held
     */
    Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content);

    /**
     * The largest file {@link #store} takes, in bytes - {@code p3d.files.max-bytes}. Asked by the web
     * layer so that a declared {@code Content-Length} over it is refused before a byte is read, and so
     * a multipart part is never spilled to disk past it; the store's own count is the enforcement.
     *
     * <p>Defaults to unbounded, so a test double that is not about the ceiling need not state one.
     */
    default long maxBytes() {
        return Long.MAX_VALUE;
    }

    /**
     * One file's record, or empty when the farm holds no such file.
     *
     * <p>Blocking rather than a {@link Publisher}, unlike {@link #store} and {@link #read}: this
     * reads a row rather than streaming content, matching {@link #fetchAll}.
     */
    Optional<GcodeFile> fetch(UUID id);

    /** Every file the farm holds, newest first. The records only - no content is read. */
    Stream<GcodeFile> fetchAll();

    /**
     * The file's bytes, streamed from wherever they are kept. Empty when the id is unknown -
     * told apart from a legitimate empty file by asking {@link #fetch}.
     */
    Publisher<ByteBuffer> read(UUID id);

    /**
     * Forgets a file, unless something still needs it (#240). Refused, with row and bytes left
     * alone, while {@link FileReferences} names a holder - a job that has not finished. Otherwise the
     * record goes, and the bytes go when no other record is on them; that check and the removal are
     * atomic against a {@link #store} of the same bytes, so a concurrent re-upload can never be left
     * with a record whose content is gone. An unknown id is {@link FileOutcome.Deleted}. Blocking.
     */
    FileOutcome delete(UUID id);

    /**
     * Runs {@code use} on the file's record while no {@link #delete} of it can run, answering empty
     * for an unknown id. For a caller that records a reference - queueing a job - so "the file is
     * there" and "a reference to it is written" are one step against a delete. {@code use} must
     * <em>commit</em> what it writes before returning: a transaction left open past this call is
     * invisible to the delete's {@link FileReferences} check. Blocking.
     *
     * <p>Defaults to {@link #fetch} with no hold at all, for test doubles.
     */
    default <T> Optional<T> withFile(UUID id, Function<GcodeFile, T> use) {
        return fetch(id).map(use);
    }

    /**
     * The DOS-8.3 name this file has on every card - {@link GcodeFile#shortName}, chosen when the file
     * was stored (issue #214) - and the name every SD transfer opens it under. Blocking: a file stored
     * before #214 is given one here if the startup backfill has not reached it yet. Empty only for an
     * unknown id.
     *
     * <p>Defaults to {@link #fetch}'s answer, so a test double that already describes its files with a
     * short name need not implement this as well.
     */
    default Optional<String> shortName(UUID id) {
        return fetch(id).map(GcodeFile::shortName);
    }

    /**
     * The preview picture the slicer embedded in this file, read when it was stored. Empty for an
     * unknown id and for a file that carries no picture a browser can show.
     *
     * <p>Defaults to "none", for the same reason as {@link #shortName}: most test doubles have no
     * use for it.
     */
    default Optional<Thumbnail> thumbnail(UUID id) {
        return Optional.empty();
    }

    /**
     * Every key the farm read out of this file's comments, read once when it was stored.
     *
     * <p>Empty for an unknown id and for a file whose comments said nothing - the two are not told
     * apart here, because a caller that needs to is asking about the <em>file</em> and should ask
     * {@link #fetch}. Blocking, like every other method here that reads a row, and a query rather
     * than a column read: the keys are a row each, which is what lets every key a slicer writes be
     * kept without a schema change per question.
     *
     * <p>Defaults to {@link FileMetadata#empty()}, for the same reason as {@link #shortName} and
     * {@link #thumbnail}: most test doubles have no use for it.
     */
    default FileMetadata metadata(UUID id) {
        return FileMetadata.empty();
    }
}
