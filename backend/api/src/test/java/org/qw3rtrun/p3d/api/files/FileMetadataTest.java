package org.qw3rtrun.p3d.api.files;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reading a slicer's settings back - the half of issue #186 that judges a value.
 *
 * <p>What the reader captures is lossless and what this record does with it is not: the table keeps
 * {@code nil} and {@code 215,215} as the slicer wrote them, and every refusal to treat one as a
 * number is here. The resolution rule for {@link FileMetadata#preheat()}, including the
 * at-least-one-above-zero condition, is the part another feature is written against.
 */
class FileMetadataTest {

    private static FileMetadata of(String... keysAndValues) {
        var values = new LinkedHashMap<String, String>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            values.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return new FileMetadata(values);
    }

    @Test
    void aKeyIsLowerCasedAndTrimmedAndOtherwiseVerbatim() {
        var metadata = of("  First_Layer_Temperature ", "240", "filament used [mm]", "1420.29");

        assertEquals("240", metadata.get("first_layer_temperature").orElseThrow());
        assertEquals("240", metadata.get("FIRST_LAYER_TEMPERATURE").orElseThrow(),
                "a lookup is lower-cased too, so no caller has to remember");
        assertEquals("1420.29", metadata.get("filament used [mm]").orElseThrow(),
                "the spaces and the bracketed unit are part of the key the slicer wrote");
    }

    @Test
    void theValuesMapIsImmutable() {
        var metadata = of("filament_type", "PET");

        assertThrows(UnsupportedOperationException.class, () -> metadata.values().put("a", "b"));
    }

    @Test
    void aNullMapIsAnEmptyOne() {
        assertTrue(new FileMetadata(null).isEmpty());
        assertTrue(FileMetadata.empty().isEmpty());
        assertTrue(FileMetadata.empty().get("first_layer_temperature").isEmpty());
    }

    // $read is how the store tells "read, and the file said nothing" from "never read". No caller
    // of this record ever sees it; anything that wants the dialect reads the row.
    @Test
    void theReservedMarkerIsStrippedAndNeverReachesACaller() {
        var metadata = of(FileMetadata.READ_MARKER, "prusaslicer", "filament_type", "PET");

        assertFalse(metadata.values().containsKey(FileMetadata.READ_MARKER));
        assertTrue(metadata.get(FileMetadata.READ_MARKER).isEmpty());
        assertEquals(Map.of("filament_type", "PET"), metadata.values());
        assertFalse(metadata.isEmpty(), "and the key beside it is still there");
    }

    @Test
    void aFileWhoseOnlyRowIsTheMarkerIsEmpty() {
        assertTrue(of(FileMetadata.READ_MARKER, "none").isEmpty());
    }

    @Test
    void aCommaListIsEveryToolsValueAndTheFirstIsToolZero() {
        var metadata = of("first_layer_temperature", "215,205");

        assertEquals(List.of(new BigDecimal("215"), new BigDecimal("205")),
                metadata.numbers("first_layer_temperature"));
        assertEquals(new BigDecimal("215"), metadata.number("first_layer_temperature").orElseThrow());
        assertEquals("215,205", metadata.get("first_layer_temperature").orElseThrow(),
                "and the string is still the whole list");
    }

    @Test
    void whatIsNotANumberIsDroppedRatherThanThrown() {
        var metadata = of("idle_temperature", "nil", "nozzle_diameter", "0.4,nil,0.6");

        assertEquals(List.of(), metadata.numbers("idle_temperature"));
        assertTrue(metadata.number("idle_temperature").isEmpty());
        assertEquals("nil", metadata.get("idle_temperature").orElseThrow(), "and it is kept as written");

        assertEquals(List.of(new BigDecimal("0.4"), new BigDecimal("0.6")),
                metadata.numbers("nozzle_diameter"), "the elements that do parse still count");
        assertEquals(List.of(), metadata.numbers("never_mentioned"));
    }

    @Test
    void bothFirstLayerTemperaturesTogetherAreAPreheat() {
        var preheat = of("first_layer_temperature", "240", "first_layer_bed_temperature", "75")
                .preheat().orElseThrow();

        assertEquals(new BigDecimal("240"), preheat.hotend());
        assertEquals(new BigDecimal("75"), preheat.bed());
    }

    @Test
    void aTwoExtruderSlicePreheatsToolZero() {
        var preheat = of("first_layer_temperature", "215,215",
                "first_layer_bed_temperature", "60,60").preheat().orElseThrow();

        assertEquals(new BigDecimal("215"), preheat.hotend());
        assertEquals(new BigDecimal("60"), preheat.bed());
    }

    // A real machine with no heated bed, and it has to keep working.
    @Test
    void aBedOfZeroIsStillAPreheat() {
        var preheat = of("first_layer_temperature", "240", "first_layer_bed_temperature", "0")
                .preheat().orElseThrow();

        assertEquals(new BigDecimal("0"), preheat.bed());
    }

    // Both at zero is a file that does not know, and offering to heat a printer to 0 C is absurd.
    @Test
    void neitherTemperatureAboveZeroIsNoPreheat() {
        assertTrue(of("first_layer_temperature", "0", "first_layer_bed_temperature", "0")
                .preheat().isEmpty());
    }

    @Test
    void oneTemperatureWithoutTheOtherIsNoPreheat() {
        assertTrue(of("first_layer_temperature", "240").preheat().isEmpty());
        assertTrue(of("first_layer_bed_temperature", "75").preheat().isEmpty());
        assertTrue(FileMetadata.empty().preheat().isEmpty());
    }

    @Test
    void aTemperatureThatIsNotANumberIsNoPreheat() {
        assertTrue(of("first_layer_temperature", "nil", "first_layer_bed_temperature", "75")
                .preheat().isEmpty());
    }

    // The two key strings live in this class and nowhere else in the farm; PREHEAT_KEYS is how a
    // listing loads them for every file at once without spelling either of them.
    @Test
    void thePreheatKeysAreTheOnesPreheatResolvesFrom() {
        var values = new HashMap<String, String>();
        FileMetadata.PREHEAT_KEYS.forEach(key -> values.put(key, "100"));

        assertEquals(2, FileMetadata.PREHEAT_KEYS.size());
        assertTrue(new FileMetadata(values).preheat().isPresent());
    }
}
