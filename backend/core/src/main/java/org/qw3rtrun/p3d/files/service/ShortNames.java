package org.qw3rtrun.p3d.files.service;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The DOS-8.3 name a stored file goes by on every card (issue #214). Generated once, when the file
 * lands, and saved in {@code gcode_file.short_name}; every {@code M28} opens the file under it.
 *
 * <p><strong>Why every card and not only the ones without {@code Cap:LFN_WRITE}</strong>: the listing
 * is a bare {@code M20}, and a bare {@code M20} reports 8.3 names. A long name written to a card that
 * can hold one comes back as FAT's own alias ({@code AVERYL~1.GCO}), which this server never chose
 * and so cannot match to the file. Writing the 8.3 name ourselves is what makes the listing name a
 * file the database knows.
 *
 * <p>The shape is the one {@code LongFileNameProbe} measured as the only one MarlinSim opens: at most
 * eight base characters and three of extension, {@code A-Z0-9} - plus the {@code ~} of VFAT's own
 * short names, which the generated form uses. A base that already fits keeps its own spelling,
 * upper-cased, the way {@code M20} lists it back ({@code eightchr.gco} lists as {@code EIGHTCHR.GCO},
 * and {@code cube.gcode} becomes {@code CUBE.GCO}). Anything else, and any later attempt, becomes up
 * to four characters of the base, a tilde, and a three-hex-digit fingerprint of the whole name.
 *
 * <p>The extension is always one {@code M20} lists - {@code GCO} or {@code G} - since a file with any
 * other extension opens under {@code M23} but is invisible to every listing.
 *
 * <p>Pure. Uniqueness is the caller's: {@link #candidate} takes an attempt number, and
 * {@link GcodeFileServiceImpl} asks for the next attempt while the database already holds the name.
 */
public final class ShortNames {

    /** How many attempts a caller should make before giving up: 4096 fingerprints per prefix. */
    public static final int ATTEMPTS = 64;

    private ShortNames() {
    }

    /**
     * The {@code attempt}-th short name for a stored file named {@code name}. Attempt 0 is the name's
     * own base when that already fits 8.3, with a listable extension; every attempt is deterministic,
     * and each later one fingerprints the name together with the attempt number, so two files that
     * share a name walk different-looking but reproducible sequences.
     */
    public static String candidate(String name, int attempt) {
        var trimmed = name == null ? "" : name.trim();
        var dot = trimmed.lastIndexOf('.');
        var base = dot < 0 ? trimmed : trimmed.substring(0, dot);
        var ext = dot < 0 ? "" : trimmed.substring(dot + 1);
        var cardExt = listableExtension(ext);

        if (attempt == 0 && isDos83Safe(base, 8)) {
            return (base + "." + cardExt).toUpperCase(Locale.ROOT);
        }

        var stripped = stripToDos83(base).toUpperCase(Locale.ROOT);
        var prefix = stripped.isEmpty() ? "FILE" : stripped.substring(0, Math.min(4, stripped.length()));
        var seed = attempt == 0 ? trimmed : trimmed + "#" + attempt;
        return prefix + "~" + fingerprint(seed) + "." + cardExt;
    }

    /** {@code GCODE} and {@code GCO} become {@code GCO}, {@code G} stays, and anything else is {@code GCO}. */
    private static String listableExtension(String ext) {
        return "g".equalsIgnoreCase(ext) ? "G" : "GCO";
    }

    /** One part of a DOS 8.3 name: non-empty, within {@code maxLength}, and alphanumeric throughout. */
    private static boolean isDos83Safe(String part, int maxLength) {
        if (part.isEmpty() || part.length() > maxLength) {
            return false;
        }
        for (int i = 0; i < part.length(); i++) {
            if (!isAlphanumeric(part.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Everything outside {@code A-Za-z0-9}, dropped rather than substituted. */
    private static String stripToDos83(String s) {
        var out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isAlphanumeric(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isAlphanumeric(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    /** A 3-hex-digit (12-bit), deterministic fingerprint - the same function #148 put on cards. */
    private static String fingerprint(String s) {
        int h = 0;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h = (h * 31 + (b & 0xFF)) & 0xFFF;
        }
        return String.format("%03X", h);
    }
}
