package org.qw3rtrun.p3d.frontend;

import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;

/**
 * Reads the name {@code POST /api-files} was given in {@code X-File-Name} (#218).
 *
 * <p>{@code X-File-Name-Encoding: uri} says the name is percent-encoded UTF-8, which is how
 * {@code client.ts} sends it, since a header cannot carry a character above U+00FF. Without the
 * marker the header is the name as it arrived, as it was for every caller before #218.
 *
 * <p>Percent-decoding only: {@code +} stays a plus, because {@code encodeURIComponent} writes a
 * space as {@code %20} and a plus as {@code %2B}, so a bare {@code +} in an encoded name was a
 * plus in the file's own.
 */
final class UploadNames {

    static final String URI = "uri";

    private UploadNames() {
    }

    /**
     * The file's name, or null when the caller said the name is encoded and it is not: a broken
     * escape, an escape that is not UTF-8, an unknown encoding, or a name that decodes to nothing.
     */
    static String decode(String header, String encoding) {
        if (encoding == null) {
            return header;
        }
        if (!URI.equalsIgnoreCase(encoding.strip())) {
            return null;
        }
        String decoded;
        try {
            decoded = UriUtils.decode(header, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
            return null;
        }
        // UriUtils replaces a byte sequence that is not UTF-8 with U+FFFD instead of throwing; a
        // name carrying one is not the name anybody picked.
        if (decoded.isBlank() || decoded.indexOf('�') >= 0) {
            return null;
        }
        return decoded;
    }
}
