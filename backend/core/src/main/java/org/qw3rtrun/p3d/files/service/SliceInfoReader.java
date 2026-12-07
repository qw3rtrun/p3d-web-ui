package org.qw3rtrun.p3d.files.service;

import lombok.extern.slf4j.Slf4j;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.g.code.core.token.GComment;
import org.qw3rtrun.p3d.g.code.core.token.GTokenizer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the slicer said, read out of the file's comments - the four summary values, and every key of
 * the settings fence it ends with.
 *
 * <p>Comments are found by {@code :gcode}'s tokenizer, not a pattern of this module's own (plan item
 * C1's third done-when condition) - "a comment" is a surprisingly deep question (a {@code ;} inside
 * a parenthesised comment does not open a new one, a {@code (} inside a tail comment is text), and a
 * second reader of G-code text is exactly what {@code :backend:terminal} spent a change removing.
 * What happens here is the other half, and it is not parsing G-code: once the tokenizer hands over a
 * comment's text, reading {@code TIME:3661} out of it is one slicer's convention with no standard
 * behind it - Cura writes {@code ;TIME:3661}, PrusaSlicer
 * {@code ; estimated printing time (normal mode) = 1h 2m 3s} - so the two programs' habits are a
 * table here, nowhere near {@code :gcode}.
 *
 * <p>Everything is optional; a value that does not parse is simply not taken, and a slicer nothing
 * here has heard of yields {@link SliceInfo#unknown()} - a fact, not a failure.
 *
 * <h2>The capture is fenced - a three-state pass over the comments</h2>
 *
 * <p>{@link #capture} is a second entry point over the same windows, and it is a state machine
 * rather than a filter because <strong>base64 padding makes {@code …AAAEs=} look like a key-value to
 * anything splitting on {@code =}</strong>, and a file with four thumbnail sizes carries hundreds of
 * such lines. The picture has its own table and must not arrive in this one in pieces.
 *
 * <ul>
 *   <li><strong>in a thumbnail</strong> - entered on the {@code thumbnail begin} form
 *       {@link ThumbnailReader#opens} keys on, left on its {@code end}. Nothing is captured.</li>
 *   <li><strong>in the settings fence</strong> - entered on {@code prusaslicer_config = begin}
 *       (and the {@code slic3r}/{@code orcaslicer}/{@code bambustudio} spellings, which write
 *       PrusaSlicer's format). Every {@code key = value} is captured; the markers themselves are
 *       not.</li>
 *   <li><strong>outside both</strong> - a {@code key separator value} comment is captured only when
 *       the key is at most {@value #LOOSE_KEY_LIMIT} characters. That bound is what keeps a stray
 *       base64 line outside any fence from becoming a key, and it comfortably admits every measured
 *       one ({@code total filament used for wipe tower [g]} is 37).</li>
 * </ul>
 *
 * <p>In every state: keys lower-cased and trimmed, values trimmed and otherwise verbatim (so
 * {@code start_gcode} keeps its {@code ;}, its Cyrillic and its two-character {@code \n} escapes),
 * an empty value skipped - there is nothing to keep - and the first value seen for a key winning,
 * which is the same head-before-tail precedence {@link #read} has.
 *
 * <p><strong>Measured, PrusaSlicer 2.9.6, a 351,592-byte file:</strong> the fence runs from byte
 * 339,067 to EOF - 12,525 bytes, 376 keys - and the tail window
 * {@link GcodeBlobStore#headAndTail} hands over is 65,536, so everything needed is already being
 * read and was being thrown away. {@code first_layer_temperature} sits 7,683 bytes from the end,
 * {@code first_layer_bed_temperature} 7,872, {@code bed_temperature} 12,089. <strong>The keys are
 * strictly alphabetical</strong>, {@code arc_fitting} to {@code z_offset}, so a fence that outgrew
 * the window would lose {@code b} before {@code f} - a wrong answer with no symptom, which is why a
 * {@code = end} seen without its {@code = begin} is logged at WARN against the content hash.
 *
 * <p>The six shapes a real fence contains that break a reader written from documentation, one line
 * each: a {@code ;} inside a value ({@code start_gcode}, with Cyrillic and literal {@code \n}); a
 * value that <em>begins</em> with {@code ;}
 * ({@code compatible_printers_condition_cummulative}); {@code nil} where a number belongs
 * ({@code idle_temperature} - kept verbatim, since it is reading it as a number that must decline);
 * an empty value ({@code printer_model = }, no row); a comma list per extruder
 * ({@code first_layer_temperature = 215,215} - kept whole); and the alphabetical ordering above.
 */
@Slf4j
final class SliceInfoReader {

    /**
     * The longest key accepted outside any fence. A settings key is bounded by this and a base64
     * line usually is not - the rest of the defence against one is the fencing itself.
     */
    private static final int LOOSE_KEY_LIMIT = 48;

    /**
     * The keys whose {@code = begin}/{@code = end} open and close a settings fence. OrcaSlicer and
     * SuperSlicer write PrusaSlicer's format, which is why {@link ThumbnailReader} works for all of
     * them and why one capture covers all of them too.
     */
    private static final Set<String> CONFIG_FENCES = Set.of(
            "prusaslicer_config", "slic3r_config", "orcaslicer_config", "bambustudio_config");

    /** What {@link #capture} found: the keys it took, and the convention it recognised. */
    record Capture(Map<String, String> values, String dialect) {
    }

    private SliceInfoReader() {
    }

    /**
     * Every key of the file's settings fence, plus the summary lines around it, from the same
     * windows {@link #read} is given. The content hash is for the one thing that can go wrong
     * silently - see the class note on truncation.
     */
    static Capture capture(String contentHash, byte[]... windows) {
        var values = new LinkedHashMap<String, String>();
        String dialect = null;
        boolean inThumbnail = false;
        boolean inConfig = false;
        boolean sawConfigBegin = false;
        boolean truncatedFence = false;

        for (byte[] window : windows) {
            var text = new String(window, StandardCharsets.UTF_8);
            var tokens = GTokenizer.INSTANCE.parse((CharSequence) text).iterator();
            while (tokens.hasNext()) {
                if (!(tokens.next() instanceof GComment comment)) {
                    continue;
                }
                var line = comment.getString().trim();
                // Locale.ROOT, and the key lower-cased from the original rather than read out of
                // this: a Turkish locale's toLowerCase can change a string's length, which would
                // shift the separator's index.
                var lower = line.toLowerCase(Locale.ROOT);

                if (inThumbnail) {
                    inThumbnail = !ThumbnailReader.closes(lower);
                    continue;
                }
                if (ThumbnailReader.opens(lower)) {
                    inThumbnail = true;
                    continue;
                }
                if (lower.startsWith("generated with ") || lower.startsWith("generated by ")) {
                    dialect = dialect != null ? dialect : dialectOf(lower);
                    continue;
                }

                int split = separator(line);
                if (split < 0) {
                    continue;
                }
                var key = line.substring(0, split).trim().toLowerCase(Locale.ROOT);
                var value = line.substring(split + 1).trim();

                if (CONFIG_FENCES.contains(key)) {
                    if ("begin".equals(value)) {
                        inConfig = true;
                        sawConfigBegin = true;
                    } else if ("end".equals(value)) {
                        truncatedFence |= !sawConfigBegin;
                        inConfig = false;
                    }
                    continue;
                }
                if (key.isEmpty() || value.isEmpty()) {
                    continue;
                }
                if (!inConfig && key.length() > LOOSE_KEY_LIMIT) {
                    continue;
                }
                values.putIfAbsent(key, value);
            }
        }

        if (truncatedFence) {
            log.warn("the settings fence of {} ends outside the window the farm reads, so the keys"
                    + " before it were lost - they are alphabetical, so bed_temperature goes before"
                    + " first_layer_temperature does", contentHash);
        }
        return new Capture(Collections.unmodifiableMap(values),
                dialect == null ? "none" : dialect);
    }

    /** The two conventions this host recognises by name; anything else is read anyway, unnamed. */
    private static String dialectOf(String lowerCasedProse) {
        if (lowerCasedProse.contains("prusaslicer")) {
            return "prusaslicer";
        }
        return lowerCasedProse.contains("cura") ? "cura" : null;
    }

    /**
     * Reads what it can from one or more windows of a file.
     *
     * <p>Several windows because slicers disagree about where the summary goes - Cura puts it at
     * the top, PrusaSlicer repeats much of its configuration at the bottom - and because reading
     * the whole file would mean tokenizing every motion command in it to find four numbers. The
     * first value found for a field wins, so the head window takes precedence over the tail.
     */
    static SliceInfo read(byte[]... windows) {
        var found = new Found();
        for (byte[] window : windows) {
            var text = new String(window, StandardCharsets.UTF_8);
            var tokens = GTokenizer.INSTANCE.parse((CharSequence) text).iterator();
            while (tokens.hasNext()) {
                if (tokens.next() instanceof GComment comment) {
                    found.offer(comment.getString());
                }
            }
        }
        return found.toSliceInfo();
    }

    /** The first value seen for each field, because the head window is read before the tail. */
    private static final class Found {
        String slicer;
        Long estimatedSeconds;
        BigDecimal filamentMillimetres;
        BigDecimal layerHeight;

        void offer(String comment) {
            var text = comment.trim();
            var lower = text.toLowerCase();

            // The slicer names itself in prose rather than as a key-value, in both dialects.
            if (slicer == null && lower.startsWith("generated with ")) {
                slicer = text.substring("generated with ".length()).trim();
                return;
            }
            if (slicer == null && lower.startsWith("generated by ")) {
                slicer = firstTwoWords(text.substring("generated by ".length()).trim());
                return;
            }

            int split = separator(text);
            if (split < 0) {
                return;
            }
            var key = normalise(text.substring(0, split));
            var value = text.substring(split + 1).trim();
            if (value.isEmpty()) {
                return;
            }

            switch (key) {
                // Cura: ;TIME:3661 - already seconds.
                case "time" -> estimatedSeconds = orKeep(estimatedSeconds, wholeNumber(value));
                // PrusaSlicer: ; estimated printing time (normal mode) = 1h 2m 3s
                case "estimatedprintingtimenormalmode", "estimatedprintingtime" ->
                        estimatedSeconds = orKeep(estimatedSeconds, duration(value));
                // Cura writes metres, PrusaSlicer millimetres, and both call it "filament used".
                case "filamentused" -> filamentMillimetres = orKeep(filamentMillimetres, length(value));
                case "filamentusedmm" -> filamentMillimetres = orKeep(filamentMillimetres, decimal(value));
                case "filamentusedm" -> filamentMillimetres =
                        orKeep(filamentMillimetres, scale(decimal(value), 1000));
                case "layerheight", "layer_height" -> layerHeight = orKeep(layerHeight, decimal(value));
                default -> {
                    // A comment this host has no use for, which is almost all of them.
                }
            }
        }

        SliceInfo toSliceInfo() {
            return new SliceInfo(slicer, estimatedSeconds, filamentMillimetres, layerHeight);
        }
    }

    private static <T> T orKeep(T existing, T candidate) {
        return existing != null ? existing : candidate;
    }

    /**
     * Where the key ends: the first {@code :} or {@code =}, whichever comes first.
     *
     * <p>Both dialects are represented - Cura uses a colon, PrusaSlicer an equals - and a comment
     * with neither is prose rather than a key-value.
     */
    private static int separator(String text) {
        int colon = text.indexOf(':');
        int equals = text.indexOf('=');
        if (colon < 0) {
            return equals;
        }
        if (equals < 0) {
            return colon;
        }
        return Math.min(colon, equals);
    }

    /**
     * Lower-case letters and digits only.
     *
     * <p>So that {@code Layer height}, {@code layer_height} and {@code LAYER_HEIGHT} are one key,
     * and the bracketed units PrusaSlicer writes - {@code filament used [mm]} - fold into the key
     * rather than needing a case of their own.
     */
    private static String normalise(String key) {
        var sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = Character.toLowerCase(key.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** The first two words, which is as much of "PrusaSlicer 2.6.0 on 2026-01-01" as names it. */
    private static String firstTwoWords(String text) {
        var parts = text.split("\\s+");
        if (parts.length <= 1) {
            return text;
        }
        return parts[0] + " " + parts[1];
    }

    /** A value with a unit suffix Cura writes inline: {@code 1.2345m} is metres. */
    private static BigDecimal length(String value) {
        if (value.endsWith("mm")) {
            return decimal(value.substring(0, value.length() - 2).trim());
        }
        if (value.endsWith("m")) {
            return scale(decimal(value.substring(0, value.length() - 1).trim()), 1000);
        }
        return decimal(value);
    }

    private static BigDecimal scale(BigDecimal value, int by) {
        return value == null ? null : value.multiply(BigDecimal.valueOf(by));
    }

    /**
     * {@code 2d 1h 2m 3s} as seconds, in any subset and any order.
     *
     * <p>Written out rather than matched, because the shape varies with the length of the print -
     * a ten-minute job has no hours in it - and a pattern that covered every subset would be less
     * readable than the loop.
     */
    private static Long duration(String value) {
        long total = 0;
        long current = 0;
        boolean sawDigit = false;
        boolean sawUnit = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '0' && c <= '9') {
                current = current * 10 + (c - '0');
                sawDigit = true;
                continue;
            }
            int multiplier = switch (Character.toLowerCase(c)) {
                case 'd' -> 86400;
                case 'h' -> 3600;
                case 'm' -> 60;
                case 's' -> 1;
                default -> 0;
            };
            if (multiplier > 0 && sawDigit) {
                total += current * multiplier;
                current = 0;
                sawDigit = false;
                sawUnit = true;
            }
        }
        return sawUnit ? total : null;
    }

    private static Long wholeNumber(String value) {
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static BigDecimal decimal(String value) {
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
