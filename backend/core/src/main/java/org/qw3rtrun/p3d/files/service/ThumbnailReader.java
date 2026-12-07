package org.qw3rtrun.p3d.files.service;

import org.qw3rtrun.p3d.api.files.Thumbnail;
import org.qw3rtrun.p3d.g.code.core.token.GComment;
import org.qw3rtrun.p3d.g.code.core.token.GTokenizer;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The preview picture a slicer embedded in a file's comments, found the way {@link SliceInfoReader}
 * finds the rest of what the slicer said: comments come from {@code :gcode}'s tokenizer, and only
 * the slicer's convention is read here.
 *
 * <p>The convention is PrusaSlicer's, and OrcaSlicer, SuperSlicer and Cura's thumbnail plugin write
 * the same thing: {@code thumbnail begin 300x300 12444}, the image base64-encoded across as many
 * comment lines as it takes, {@code thumbnail end}; {@code thumbnail_JPG} and {@code thumbnail_QOI}
 * label the other formats. Several blocks are written when several sizes were asked for, and the
 * largest a browser can show is kept. What the image is comes from its own magic bytes, not the
 * label - so QOI, which no browser decodes, is passed over however it was labelled.
 *
 * <p>A block cut off by the edge of the window, or one that is not valid base64, is simply not a
 * thumbnail: a file whose picture cannot be read is still a file.
 */
final class ThumbnailReader {

    private static final Pattern BEGIN =
            Pattern.compile("thumbnail(?:_[a-z0-9]+)? begin (\\d{1,5})x(\\d{1,5})(?: \\d+)?");
    private static final Pattern END = Pattern.compile("thumbnail(?:_[a-z0-9]+)? end");

    private ThumbnailReader() {
    }

    /**
     * Whether this comment, already lower-cased and trimmed, opens a thumbnail block.
     *
     * <p>Here rather than in {@link SliceInfoReader} so the fence is stated once: the capture there
     * has to skip exactly these blocks, because base64 padding makes {@code …AAAEs=} look like a
     * key-value to anything splitting on {@code =}.
     */
    static boolean opens(String lowerCasedComment) {
        return BEGIN.matcher(lowerCasedComment).matches();
    }

    /** The matching {@code … end}, in any of the labelled forms {@link #opens} accepts. */
    static boolean closes(String lowerCasedComment) {
        return END.matcher(lowerCasedComment).matches();
    }

    static Optional<Thumbnail> read(byte[] window) {
        var text = new String(window, StandardCharsets.UTF_8);
        var tokens = GTokenizer.INSTANCE.parse((CharSequence) text).iterator();
        Thumbnail best = null;
        Block open = null;
        while (tokens.hasNext()) {
            if (!(tokens.next() instanceof GComment comment)) {
                continue;
            }
            var line = comment.getString().trim();
            var lower = line.toLowerCase();
            var begin = BEGIN.matcher(lower);
            if (begin.matches()) {
                open = new Block(Integer.parseInt(begin.group(1)), Integer.parseInt(begin.group(2)));
            } else if (open != null && closes(lower)) {
                var decoded = open.decode();
                if (decoded != null && (best == null || area(decoded) > area(best))) {
                    best = decoded;
                }
                open = null;
            } else if (open != null) {
                open.base64.append(line);
            }
        }
        return Optional.ofNullable(best);
    }

    private static long area(Thumbnail thumbnail) {
        return (long) thumbnail.width() * thumbnail.height();
    }

    private static final class Block {
        final int width;
        final int height;
        final StringBuilder base64 = new StringBuilder();

        Block(int width, int height) {
            this.width = width;
            this.height = height;
        }

        Thumbnail decode() {
            byte[] data;
            try {
                data = Base64.getDecoder().decode(base64.toString());
            } catch (IllegalArgumentException notBase64) {
                return null;
            }
            var mediaType = mediaTypeOf(data);
            return mediaType == null ? null : new Thumbnail(mediaType, width, height, data);
        }
    }

    private static String mediaTypeOf(byte[] data) {
        if (startsWith(data, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return "image/png";
        }
        if (startsWith(data, 0xFF, 0xD8, 0xFF)) {
            return "image/jpeg";
        }
        return null;
    }

    private static boolean startsWith(byte[] data, int... magic) {
        if (data.length < magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if ((data[i] & 0xFF) != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
