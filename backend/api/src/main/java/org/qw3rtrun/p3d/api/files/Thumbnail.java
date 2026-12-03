package org.qw3rtrun.p3d.api.files;

/**
 * The preview picture a slicer embedded in a file, decoded.
 *
 * <p>Only a picture a browser can show leaves the store: PNG or JPEG, told apart by the image's own
 * magic bytes rather than by the label the slicer wrote above it. PrusaSlicer can also embed QOI,
 * which no browser decodes, so such a block is passed over rather than kept as an image nobody can
 * look at.
 *
 * @param mediaType {@code image/png} or {@code image/jpeg}
 * @param width     in pixels, as the slicer declared it
 * @param height    in pixels, as the slicer declared it
 * @param data      the image file's bytes. A preview is kilobytes, which is why this one value is
 *                  a {@code byte[]} where a G-code file's content never is
 */
public record Thumbnail(String mediaType, int width, int height, byte[] data) {
}
