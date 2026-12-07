package org.qw3rtrun.p3d.files.service;

import org.qw3rtrun.p3d.files.model.FileMetadataEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface FileMetadataRepository
        extends JpaRepository<FileMetadataEntity, FileMetadataEntity.Key> {

    /**
     * Everything known about one file - what the metadata endpoint answers with, in the order a
     * person reads 376 keys in. The sort costs nothing: the primary key is (file_id, meta_key), so
     * one file's rows are already in that order.
     */
    List<FileMetadataEntity> findByFileIdOrderByMetaKeyAsc(UUID fileId);

    /**
     * Every file that has been read, whether or not it said anything - what the backfill skips.
     * Keyed on the reserved marker rather than {@code distinct fileId} so it reads one row per file
     * through {@code idx_file_metadata_key} instead of scanning every key of every file.
     */
    @Query("select m.fileId from FileMetadataEntity m where m.metaKey = ?1")
    Set<UUID> filesRead(String marker);

    /**
     * Two keys across the whole store, for a listing that must cost one round trip rather than one
     * per file. This is the query {@code idx_file_metadata_key} exists for - the primary key leads
     * with {@code file_id}, which this does not know.
     */
    List<FileMetadataEntity> findByMetaKeyIn(Collection<String> metaKeys);

    /** The same two keys for one file, for a fetch by id. */
    List<FileMetadataEntity> findByFileIdAndMetaKeyIn(UUID fileId, Collection<String> metaKeys);
}
