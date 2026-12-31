package org.qw3rtrun.p3d.frontend;

import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;

/**
 * Bounds the multipart temp spill by the file store's own ceiling, {@code p3d.files.max-bytes}
 * (issue #239), so the slicer upload cannot write to disk what the store would refuse to keep.
 *
 * <p>A file part over {@code spring.webflux.multipart.max-in-memory-size} is spilled whole to a
 * {@code .multipart} temp file before {@code OctoPrintController} sees a byte of it, and Boot's
 * defaults for {@code max-disk-usage-per-part} and {@code max-parts} are both {@code -1}. So the
 * per-part spill is capped at the store's limit - the reader refuses the part at the byte that
 * crosses it (Spring 7.0.9 {@code PartGenerator}: {@code count <= maxDiskUsagePerPart} passes,
 * so exactly at the limit is accepted, as in the store), deletes its temp file and fails the
 * request with a 413 - and the number of parts at {@link #MAX_PARTS}, so many parts each under the
 * limit cannot add up to an unbounded spill. A request therefore spills at most
 * {@code MAX_PARTS x max-bytes}. OctoPrint's upload names six fields; sixteen is generous.
 *
 * <p>The number is read from {@link GcodeFileService#maxBytes()} rather than from the property, so
 * the store's count and the reader's are one number with one default. <strong>This overrides
 * {@code spring.webflux.multipart.max-disk-usage-per-part} and {@code max-parts}</strong>: Boot's
 * own customizer is {@code @Order(0)} and writes {@code -1} on every boot, so this one is ordered
 * last to be the one that stands - {@code UploadLimitsWiringTest} is what would notice otherwise.
 */
@Configuration(proxyBeanMethods = false)
class UploadLimits {

    static final int MAX_PARTS = 16;

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    CodecCustomizer multipartBoundedByTheFileStore(GcodeFileService files) {
        return configurer -> configurer.defaultCodecs()
                .configureDefaultCodec(codec -> bound(codec, files.maxBytes()));
    }

    static void bound(Object codec, long maxBytes) {
        if (codec instanceof DefaultPartHttpMessageReader reader) {
            reader.setMaxDiskUsagePerPart(maxBytes);
            reader.setMaxParts(MAX_PARTS);
        }
    }
}
