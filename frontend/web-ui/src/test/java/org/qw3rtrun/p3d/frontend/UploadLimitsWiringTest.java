package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The multipart spill is bounded by the store's own limit in the assembled application, not only in
 * {@code UploadSizeLimitTest}'s hand-built codec (#239). What is at stake is ordering: Boot's own
 * {@code spring.webflux.multipart.*} customizer sets {@code maxDiskUsagePerPart} to {@code -1}
 * (unbounded) on every boot, so a customizer of ours that ran before it would be silently undone.
 * The reader has no getter for either limit, hence the reflection - read-only, and in a test.
 */
@SpringBootTest
@Import(BootVuejsApplicationTests.Collaborators.class)
class UploadLimitsWiringTest {

    @Autowired
    private ServerCodecConfigurer codecs;

    @Autowired
    private GcodeFileService files;

    @Test
    void theMultipartReaderSpillsNoPartPastTheStoresLimit() {
        var reader = codecs.getReaders().stream()
                .filter(MultipartHttpMessageReader.class::isInstance)
                .map(MultipartHttpMessageReader.class::cast)
                .map(MultipartHttpMessageReader::getPartReader)
                .filter(DefaultPartHttpMessageReader.class::isInstance)
                .findFirst().orElseThrow();

        assertEquals(files.maxBytes(), ReflectionTestUtils.getField(reader, "maxDiskUsagePerPart"));
        assertEquals(UploadLimits.MAX_PARTS, ReflectionTestUtils.getField(reader, "maxParts"));
    }
}
