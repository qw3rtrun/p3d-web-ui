package org.qw3rtrun.p3d.files.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.Preheat;
import org.qw3rtrun.p3d.api.files.SliceInfo;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One row about a stored file. The bytes are not here and never will be.
 *
 * <p>What is kept is what can be answered without opening the file: the hash that identifies it,
 * its size and line count, whatever the slicer said, and the short name it has on every card. All of
 * it is decided once, when the upload lands, and never changes afterwards - a stored file is
 * immutable in that sense.
 *
 * <p><strong>{@link #assignShortName} is the one exception, and it is why this entity carries
 * {@code @DynamicUpdate}</strong>. Since issue #214 a file gets its short name in the constructor;
 * only a row stored before then has none, and the startup backfill gives it one, once. Without
 * {@code @DynamicUpdate} that write would be a full-row {@code UPDATE} naming every column, which
 * costs nothing incorrect - nothing else writes this row - but states the wrong thing in SQL about
 * what the write decides.
 */
@Entity
@Table(name = "gcode_file")
@DynamicUpdate
@NoArgsConstructor
@AllArgsConstructor
@Getter
public class GcodeFileEntity {

    @Id
    UUID id;

    @Column(nullable = false)
    String name;

    /** SHA-256, lower-case hex. Unique: the same bytes are the same file. */
    @Column(name = "content_hash", nullable = false, unique = true, length = 64)
    String contentHash;

    @Column(name = "size_bytes", nullable = false)
    long sizeBytes;

    @Column(name = "line_count", nullable = false)
    long lineCount;

    @Column(name = "uploaded_at", nullable = false)
    LocalDateTime uploadedAt;

    @Column(name = "slice_slicer")
    String slicer;

    @Column(name = "slice_estimated_seconds")
    Long estimatedSeconds;

    @Column(name = "slice_filament_mm")
    BigDecimal filamentMillimetres;

    @Column(name = "slice_layer_height")
    BigDecimal layerHeight;

    /**
     * The DOS-8.3 name this file has on every card, upper case and unique across stored files
     * ({@code ShortNames}, issue #214). Null only on a row stored before #214 that the startup
     * backfill has not reached yet.
     */
    @Column(name = "short_name", length = 12, unique = true)
    String shortName;

    public GcodeFileEntity(UUID id, String name, String shortName, String contentHash, long sizeBytes,
                           long lineCount, LocalDateTime uploadedAt, SliceInfo slice) {
        this.id = id;
        this.name = name;
        this.shortName = shortName;
        this.contentHash = contentHash;
        this.sizeBytes = sizeBytes;
        this.lineCount = lineCount;
        this.uploadedAt = uploadedAt;
        var read = slice == null ? SliceInfo.unknown() : slice;
        this.slicer = read.slicer();
        this.estimatedSeconds = read.estimatedSeconds();
        this.filamentMillimetres = read.filamentMillimetres();
        this.layerHeight = read.layerHeight();
    }

    /**
     * Gives a row stored before issue #214 the short name every newer row got at landing. The only
     * write this entity ever takes outside its constructor.
     */
    public void assignShortName(String shortName) {
        this.shortName = shortName;
    }

    /**
     * This row as the record that leaves the module. An entity never does. The picture and the
     * first-layer targets are the caller's to supply: both live in tables of their own
     * ({@link GcodeThumbnailEntity}, {@link FileMetadataEntity}) rather than in columns here, so
     * only something that has already read them can say. A null {@code preheat} is the common case.
     */
    public GcodeFile describe(boolean thumbnail, Preheat preheat) {
        return new GcodeFile(id, name, shortName, contentHash, sizeBytes, lineCount, uploadedAt,
                new SliceInfo(slicer, estimatedSeconds, filamentMillimetres, layerHeight), thumbnail,
                preheat);
    }
}
