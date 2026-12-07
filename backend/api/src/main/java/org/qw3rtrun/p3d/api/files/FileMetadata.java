package org.qw3rtrun.p3d.api.files;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Every key the farm read out of one file's comments, and the rules for reading one back.
 *
 * <p><strong>Keys are the slicer's own, lower-cased and trimmed and verbatim otherwise</strong> -
 * {@code first_layer_temperature}, {@code filament used [mm]}. Lower-cased because slicers differ in
 * case but not in spelling; verbatim otherwise because the whole value of keeping all 376 of them is
 * that a question nobody has asked yet can be answered without re-reading two hundred megabytes of
 * blob. {@link #get} lower-cases what it is asked for too, so a caller never has to.
 *
 * <p><strong>Storage is lossless; reading is where a value is judged.</strong> The table keeps
 * {@code idle_temperature = nil} as the string {@code nil} and
 * {@code first_layer_temperature = 215,215} as the whole list - throwing tool 1's value away would
 * make this a worse record than the file. {@link #numbers} is the one that declines: it splits on
 * {@code ,}, parses each element and <em>drops</em> whatever is not a number, so {@code nil} yields
 * an empty list and {@code 215,215} yields two. It never throws. {@link #number} is its first
 * element, which is tool 0.
 *
 * <p><strong>{@link #preheat()} resolves only when both {@code first_layer_temperature} and
 * {@code first_layer_bed_temperature} are present, both parse as numbers, and at least one of them
 * is above zero.</strong> That last condition is not pedantry: a fence saying
 * {@code first_layer_temperature = 0} is a file that does not know, and offering to bring a printer
 * up to 0 °C is absurd - while {@code hotend=240, bed=0} is an ordinary machine with no heated bed
 * and has to keep working. Those two key strings are spelled here and nowhere else in the farm;
 * {@link #PREHEAT_KEYS} is what a listing loads so it can answer for every file in one query.
 *
 * <p><strong>{@link #READ_MARKER} is a reserved key this record always strips.</strong> A
 * row-per-key table has no way to tell "read, and the file said nothing" from "never read" - a file
 * with no metadata has no rows - so the store writes one row under {@code $read} whose value is the
 * convention the file was recognised under ({@code prusaslicer}, {@code cura} or {@code none}). It
 * is the marker and a useful fact in one row, and {@code $} cannot begin a slicer's own key: every
 * measured key is {@code [a-z0-9_]} or a bracketed-unit form. No caller of this record ever sees it;
 * anything that wants the dialect reads the row.
 */
public record FileMetadata(Map<String, String> values) {

    /**
     * The reserved key that records a file has been read at all - never part of {@link #values}.
     */
    public static final String READ_MARKER = "$read";

    private static final String FIRST_LAYER_HOTEND = "first_layer_temperature";
    private static final String FIRST_LAYER_BED = "first_layer_bed_temperature";

    /** What {@link #preheat()} resolves from, for a caller loading two keys across every file. */
    public static final List<String> PREHEAT_KEYS = List.of(FIRST_LAYER_HOTEND, FIRST_LAYER_BED);

    public FileMetadata {
        values = immutableCopy(values);
    }

    /** A file that was read and said nothing - and the answer for one that has no record at all. */
    public static FileMetadata empty() {
        return new FileMetadata(Map.of());
    }

    public boolean isEmpty() {
        return values.isEmpty();
    }

    public Optional<String> get(String key) {
        return key == null ? Optional.empty() : Optional.ofNullable(values.get(normalise(key)));
    }

    /** Every element of a comma list that is a number, in the slicer's order. Never throws. */
    public List<BigDecimal> numbers(String key) {
        return get(key).stream()
                .flatMap(value -> List.of(value.split(",")).stream())
                .map(FileMetadata::decimalOrNull)
                .filter(Objects::nonNull)
                .toList();
    }

    /** Tool 0's value: the first element of {@link #numbers} that parsed. */
    public Optional<BigDecimal> number(String key) {
        return numbers(key).stream().findFirst();
    }

    /** The first-layer targets, when the file named both and at least one is above zero. */
    public Optional<Preheat> preheat() {
        var hotend = number(FIRST_LAYER_HOTEND);
        var bed = number(FIRST_LAYER_BED);
        if (hotend.isEmpty() || bed.isEmpty()) {
            return Optional.empty();
        }
        if (hotend.get().signum() <= 0 && bed.get().signum() <= 0) {
            return Optional.empty();
        }
        return Optional.of(new Preheat(hotend.get(), bed.get()));
    }

    // A LinkedHashMap rather than Map.copyOf so the slicer's own order survives into the endpoint's
    // JSON - the fence is alphabetical, which is how a person reads 376 keys.
    private static Map<String, String> immutableCopy(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        var copy = new LinkedHashMap<String, String>();
        values.forEach((key, value) -> {
            if (key != null && value != null && !READ_MARKER.equals(key)) {
                copy.put(normalise(key), value);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static String normalise(String key) {
        // Locale.ROOT: a Turkish locale's toLowerCase would map I to the dotless i, so a key the
        // store holds would never match the one a caller asks for.
        return key.trim().toLowerCase(Locale.ROOT);
    }

    private static BigDecimal decimalOrNull(String value) {
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
