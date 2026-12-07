package org.qw3rtrun.p3d.files.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.UUID;

/**
 * One key the slicer wrote about one file.
 *
 * <p>A row per key rather than a column per interesting value, so that every key a slicer writes is
 * kept and the next question about a file needs no changeset and no re-read of the blob store - and
 * a table of its own for the same reason the picture has one: a listing must never load 376 rows a
 * file. {@code meta_key}/{@code meta_value} because {@code KEY} and {@code VALUE} are reserved words
 * in several engines.
 *
 * <p>Insert-once and never updated, like {@link GcodeThumbnailEntity}: a file's bytes do not change,
 * so neither does what its comments say. The one reserved key, {@link
 * org.qw3rtrun.p3d.api.files.FileMetadata#READ_MARKER}, is what makes "this file has been read" a
 * fact a row can carry - without it a file whose comments said nothing would be indistinguishable
 * from one never read, and the backfill would read it again on every start.
 */
@Entity
@Table(name = "file_metadata")
@IdClass(FileMetadataEntity.Key.class)
@NoArgsConstructor
@AllArgsConstructor
@Getter
public class FileMetadataEntity {

    @Id
    @Column(name = "file_id")
    UUID fileId;

    @Id
    @Column(name = "meta_key", length = 128)
    String metaKey;

    @Column(name = "meta_value", length = 4000)
    String metaValue;

    /** The composite identity. A class and not a record: Hibernate constructs it reflectively. */
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        UUID fileId;
        String metaKey;
    }
}
