package org.qw3rtrun.p3d.files.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.qw3rtrun.p3d.api.files.Thumbnail;

import java.util.Optional;
import java.util.UUID;

/**
 * The preview picture read out of one stored file - or the record that there was none.
 *
 * <p>A table of its own rather than columns on {@link GcodeFileEntity}, so that listing files never
 * loads a picture, and so that a stored file stays a row nothing writes after its insert.
 *
 * <p><strong>A row with no {@code mediaType} means "this file was read and carries no picture a
 * browser can show"</strong>, which is a different fact from no row at all ("never read"). The
 * difference is what lets the files stored before thumbnails existed be read exactly once, at start
 * up, rather than on every start.
 */
@Entity
@Table(name = "gcode_thumbnail")
@NoArgsConstructor
@Getter
public class GcodeThumbnailEntity {

    @Id
    @Column(name = "file_id")
    UUID fileId;

    @Column(name = "media_type", length = 32)
    String mediaType;

    @Column(name = "width")
    Integer width;

    @Column(name = "height")
    Integer height;

    @Lob
    @Column(name = "data")
    byte[] data;

    public GcodeThumbnailEntity(UUID fileId, Optional<Thumbnail> read) {
        this.fileId = fileId;
        read.ifPresent(thumbnail -> {
            this.mediaType = thumbnail.mediaType();
            this.width = thumbnail.width();
            this.height = thumbnail.height();
            this.data = thumbnail.data();
        });
    }

    public Optional<Thumbnail> describe() {
        return mediaType == null
                ? Optional.empty()
                : Optional.of(new Thumbnail(mediaType, width, height, data));
    }
}
