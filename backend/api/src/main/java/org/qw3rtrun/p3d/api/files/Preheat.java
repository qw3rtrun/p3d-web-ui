package org.qw3rtrun.p3d.api.files;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The two temperatures a transfer may bring a machine up to while it is still sending, in degrees
 * Celsius - read out of what the file says about its own first layer.
 *
 * <p>Resolved by {@link FileMetadata#preheat()} and nowhere else, which is where the rule for when
 * there is one at all lives. Both components are non-null: a {@code Preheat} exists only when the
 * file named both numbers, so "nobody said" is the <em>absence</em> of one of these rather than a
 * null inside one. A bed of zero is a real printer with no heated bed and is a perfectly good
 * value.
 *
 * <p>Browser-visible: it serialises onto {@link GcodeFile} and onto {@code SdUploadProgressed}, so
 * these two component names are a wire contract.
 */
public record Preheat(BigDecimal hotend, BigDecimal bed) {

    public Preheat {
        Objects.requireNonNull(hotend, "a preheat exists only when the hotend target is known");
        Objects.requireNonNull(bed, "a preheat exists only when the bed target is known");
    }
}
