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
     * escape, an escape that is not UTF-8, an unknown encoding, a name that decodes to nothing, or
     * one that decodes to something no picked file is called.
     *
     * <p>The last is what decoding opened up: a raw header cannot carry CR, LF or NUL, but
     * {@code %0D%0A} and {@code %00} decode to them, and the stored name then travels into the
     * download's {@code Content-Disposition}, the card's short name and the page. A path separator
     * is refused for the same reason: {@code File.name} in a browser never holds one, so a name
     * with one did not come from a file picker.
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
        if (decoded.isBlank() || decoded.indexOf('�') >= 0 || !pickable(decoded)) {
            return null;
        }
        return decoded;
    }

    // No control character (C0, DEL, C1) and no path separator.
    private static boolean pickable(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || c == '/' || c == '\\') {
                return false;
            }
        }
        return true;
    }

    /**
     * The {@code Content-Disposition} a download of {@code name} carries (RFC 6266).
     *
     * <p>A name that is printable ASCII goes out as {@code attachment; filename="name"}, exactly as
     * before #218. Any other name has no safe spelling in a header's quoted string - Netty writes a
     * character above U+00FF as {@code ?} - so it goes out twice: an ASCII stand-in in
     * {@code filename} for a client that knows nothing else, and the real name as UTF-8 in
     * {@code filename*}, which every current browser prefers.
     *
     * <p>Hand-written rather than Spring's {@code ContentDisposition}, whose UTF-8 form writes the
     * plain {@code filename} as an RFC 2047 encoded-word - a spelling RFC 6266 section 4.3 says
     * not to use.
     */
    static String attachment(String name) {
        StringBuilder fallback = new StringBuilder(name.length());
        boolean plain = true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean printableAscii = c >= 0x20 && c < 0x7F;
            if (printableAscii && c != '"' && c != '\\') {
                fallback.append(c);
            } else {
                // A quote has always been dropped from this header rather than escaped; keep that.
                plain &= c == '"';
                if (!printableAscii) {
                    fallback.append('_');
                }
            }
        }
        String header = "attachment; filename=\"" + fallback + "\"";
        if (plain) {
            return header;
        }
        return header + "; filename*=UTF-8''" + UriUtils.encode(name, StandardCharsets.UTF_8);
    }
}
