package org.qw3rtrun.p3d.files.service;

import org.qw3rtrun.p3d.files.model.GcodeThumbnailEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Set;
import java.util.UUID;

public interface GcodeThumbnailRepository extends JpaRepository<GcodeThumbnailEntity, UUID> {

    /** Every file that has been read, picture or not - what the backfill skips. */
    @Query("select t.fileId from GcodeThumbnailEntity t")
    Set<UUID> filesRead();

    /** The files that have a picture, without loading one - what a listing needs for its flags. */
    @Query("select t.fileId from GcodeThumbnailEntity t where t.mediaType is not null")
    Set<UUID> filesWithPicture();

    /** Whether this file has a picture, again without loading it. */
    boolean existsByFileIdAndMediaTypeIsNotNull(UUID fileId);
}
