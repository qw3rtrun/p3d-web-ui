package org.qw3rtrun.p3d.files;

import org.qw3rtrun.p3d.api.files.FileReferences;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.springframework.beans.factory.ObjectProvider;
import org.qw3rtrun.p3d.files.service.FileMetadataRepository;
import org.qw3rtrun.p3d.files.service.GcodeBlobStore;
import org.qw3rtrun.p3d.files.service.GcodeFileRepository;
import org.qw3rtrun.p3d.files.service.GcodeFileServiceImpl;
import org.qw3rtrun.p3d.files.service.GcodeThumbnailRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.nio.file.Path;

@Configuration
@EnableJpaRepositories
public class GcodeFilesModule {

    /**
     * Where the bytes are kept.
     *
     * <p>Configurable because it is the one thing about this module an operator has to decide: a
     * farm's G-code outgrows the directory the application happens to start in, and the answer is
     * a mount rather than a code change. The default sits beside the database for the same reason
     * that one defaults to {@code ./data} - a development machine should need no configuration at
     * all.
     */
    /*
     * p3d.files.max-bytes caps every stored file, whichever door it came through; the default is
     * spelled once, in GcodeBlobStore.DEFAULT_MAX_BYTES, and concatenated in so the two cannot drift.
     */
    @Bean
    public GcodeBlobStore gcodeBlobStore(@Value("${p3d.files.root:./data/gcode}") Path root,
                                         @Value("${p3d.files.max-bytes:"
                                                 + GcodeBlobStore.DEFAULT_MAX_BYTES + "}") long maxBytes) {
        return new GcodeBlobStore(root, maxBytes);
    }

    /**
     * {@link FileReferences} is another module's bean - {@code jobs}' - so it is optional here: this
     * module boots alone in its own tests, where nothing holds a file. In the assembled farm it is
     * there, and a delete of a file a live job holds is refused.
     */
    @Bean
    public GcodeFileService gcodeFileService(GcodeFileRepository repo, GcodeBlobStore blobs,
                                             GcodeThumbnailRepository thumbnails,
                                             FileMetadataRepository metadata,
                                             ObjectProvider<FileReferences> references) {
        return new GcodeFileServiceImpl(repo, blobs, thumbnails, metadata,
                references.getIfAvailable(() -> FileReferences.NONE));
    }
}
