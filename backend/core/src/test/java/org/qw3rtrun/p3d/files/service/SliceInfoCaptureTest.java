package org.qw3rtrun.p3d.files.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fenced capture of a slicer's settings - issue #186's reading half, at the reader.
 *
 * <p>Every shape here is quoted from a real file: PrusaSlicer 2.9.6, 351,592 bytes, whose trailing
 * {@code prusaslicer_config} fence holds 376 keys in strict alphabetical order. They are the six
 * that break a parser written from documentation, and this is where the parsing itself is pinned -
 * {@code GcodeFileIntegrationTest} in {@code :app} proves the same values survive a row and an HTTP
 * round trip, which is a different claim.
 */
class SliceInfoCaptureTest {

    private static final String HASH = "a".repeat(64);

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static SliceInfoReader.Capture capture(String... text) {
        var windows = new byte[text.length][];
        for (int i = 0; i < text.length; i++) {
            windows[i] = bytes(text[i]);
        }
        return SliceInfoReader.capture(HASH, windows);
    }

    /** The fence as PrusaSlicer writes it, with every awkward shape the real one contains. */
    private static final String FENCE = """
            ; objects_info = {"objects":[]}
            ; filament used [mm] = 1420.29
            ; estimated printing time (normal mode) = 12m 26s

            ; prusaslicer_config = begin
            ; arc_fitting = emit_center
            ; bed_temperature = 75
            ; compatible_printers_condition_cummulative = ;"printer_notes!~/.*NO_TEMPLATES.*/ and printer_notes!~/.*TRILAB.*/"
            ; filament_type = PET
            ; first_layer_bed_temperature = 75
            ; first_layer_height = 0.3
            ; first_layer_temperature = 240
            ; idle_temperature = nil
            ; layer_height = 0.2
            ; nozzle_diameter = 0.4
            ; printer_model =
            ; start_gcode = M104 S{first_layer_temperature[0]} ;начать нагрев хотэнда\\nM140 S{first_layer_bed_temperature[0]}\\nG28
            ; temperature = 230
            ; prusaslicer_config = end
            """;

    @Test
    void itCapturesTheWholeFenceByTheSlicersOwnKeyNames() {
        var values = capture(FENCE).values();

        assertEquals("240", values.get("first_layer_temperature"));
        assertEquals("75", values.get("first_layer_bed_temperature"));
        assertEquals("PET", values.get("filament_type"));
        assertEquals("0.4", values.get("nozzle_diameter"));
        assertEquals("0.3", values.get("first_layer_height"));
        assertEquals("emit_center", values.get("arc_fitting"));
        // captured and not acted on: these are the other-layer temperatures.
        assertEquals("230", values.get("temperature"));
        assertEquals("75", values.get("bed_temperature"));
        // and the summary lines above the fence, which are outside it
        assertEquals("1420.29", values.get("filament used [mm]"));
        assertEquals("12m 26s", values.get("estimated printing time (normal mode)"));
        assertEquals("{\"objects\":[]}", values.get("objects_info"),
                "the '=' comes before the JSON's own ':', so the whole object is the value");
    }

    /**
     * Trap 1: the whole line is already one comment, so the {@code ;} in the middle of
     * {@code start_gcode} is text. A reader that splits on {@code ;} again truncates it here, and
     * the {@code \\n} escapes are two characters the slicer means literally.
     */
    @Test
    void aSemicolonInsideAValueIsNotASecondComment() {
        var start = capture(FENCE).values().get("start_gcode");

        assertTrue(start.startsWith("M104 S{first_layer_temperature[0]}"), start);
        assertTrue(start.contains(";начать нагрев хотэнда"),
                "the ';' and the Cyrillic after it belong to the value: " + start);
        assertTrue(start.contains("\\nM140 S{first_layer_bed_temperature[0]}\\nG28"),
                "backslash-n, two characters, not a line break: " + start);
    }

    /** Trap 2: a value may begin with the comment character and still be the whole value. */
    @Test
    void aValueThatBeginsWithASemicolonIsKept() {
        var condition = capture(FENCE).values().get("compatible_printers_condition_cummulative");

        assertTrue(condition.startsWith(";\"printer_notes"), condition);
        assertTrue(condition.endsWith("\""), "and it is not cut short either: " + condition);
    }

    /** Trap 3: storage is lossless. It is reading {@code nil} as a number that must decline. */
    @Test
    void aNonNumericPlaceholderIsKeptVerbatim() {
        assertEquals("nil", capture(FENCE).values().get("idle_temperature"));
    }

    /** Trap 4: there is nothing to keep, so there is no row. */
    @Test
    void anEmptyValueIsSkippedAltogether() {
        assertFalse(capture(FENCE).values().containsKey("printer_model"),
                "a key with nothing after the '=' gets no row");
    }

    /** Trap 5: tool 1's value is part of the record. Only interpretation picks tool 0. */
    @Test
    void aPerExtruderValueIsKeptAsTheWholeList() {
        var values = capture("""
                ; prusaslicer_config = begin
                ; first_layer_temperature = 215,215
                ; first_layer_bed_temperature = 60,60
                ; filament_type = PLA,PLA
                ; prusaslicer_config = end
                """).values();

        assertEquals("215,215", values.get("first_layer_temperature"));
        assertEquals("60,60", values.get("first_layer_bed_temperature"));
        assertEquals("PLA,PLA", values.get("filament_type"));
    }

    /**
     * Trap 6, and the reason the capture is a state machine rather than a filter: base64 padding
     * makes {@code …AAAEs=} look like a key-value, and a file with four thumbnail sizes carries
     * hundreds of such lines. The picture has its own table.
     */
    @Test
    void aThumbnailsBase64NeverBecomesAKey() {
        var base64 = "iVBORw0KGgoAAAANSUhEUgAAASwAAAEs=";
        var values = capture("; thumbnail begin 300x300 44\n"
                + "; " + base64 + "\n"
                + "; thumbnail end\n"
                + "; thumbnail_JPG begin 16x16 44\n"
                + "; " + base64 + "\n"
                + "; thumbnail_JPG end\n"
                + "; filament_type = PET\n").values();

        assertEquals(1, values.size(), "only the one real key: " + values.keySet());
        assertEquals("PET", values.get("filament_type"));
    }

    // Outside any fence the key is bounded, which is what keeps a stray base64 line that is not in
    // a thumbnail block from becoming a key. 48 characters admits every measured settings key.
    @Test
    void aKeyLongerThanASettingsKeyIsNotCapturedOutsideAFence() {
        var values = capture("; " + "x".repeat(49) + " = loose\n"
                + "; " + "y".repeat(48) + " = admitted\n").values();

        assertFalse(values.containsKey("x".repeat(49)), "48 characters is the bound: " + values.keySet());
        assertEquals("admitted", values.get("y".repeat(48)));
    }

    // Inside the fence there is no such bound: the fence is the slicer's own and a long key in it
    // is a settings key.
    @Test
    void aLongKeyInsideTheFenceIsStillASettingsKey() {
        var key = "z".repeat(60);
        var values = capture("; prusaslicer_config = begin\n; " + key + " = 1\n"
                + "; prusaslicer_config = end\n").values();

        assertEquals("1", values.get(key));
    }

    @Test
    void theFenceMarkersThemselvesAreNotRows() {
        var values = capture(FENCE).values();

        assertFalse(values.containsKey("prusaslicer_config"),
                "begin and end are the fence, not a setting: " + values.keySet());
    }

    // OrcaSlicer, SuperSlicer and Bambu Studio write PrusaSlicer's format under their own fence
    // name, which is why one capture covers all of them.
    @Test
    void theOtherSlicersFenceNamesOpenTheSameFence() {
        for (var name : new String[]{"slic3r_config", "orcaslicer_config", "bambustudio_config"}) {
            var values = capture("; " + name + " = begin\n; " + "q".repeat(60) + " = 1\n"
                    + "; " + name + " = end\n").values();

            assertEquals("1", values.get("q".repeat(60)), name + " did not open a fence");
        }
    }

    @Test
    void theDialectComesFromTheSlicersOwnProseLine() {
        assertEquals("prusaslicer", capture(FENCE.replace("; objects_info",
                "; generated by PrusaSlicer 2.9.6 on 2026-12-03 at 20:31:39 UTC\n; objects_info"))
                .dialect());
        assertEquals("cura", capture(";Generated with Cura_SteamEngine 5.2.1\n").dialect());
        assertEquals("none", capture("; generated by SomethingElse 1.0\n").dialect());
        assertEquals("none", capture("G28\n").dialect());
    }

    // The prose line carries a time, so it has a ':' in it - and must not become a key either.
    @Test
    void theProseLineThatNamesTheSlicerIsNotAKey() {
        var values = capture("; generated by PrusaSlicer 2.9.6 on 2026-12-03 at 20:31:39 UTC\n")
                .values();

        assertTrue(values.isEmpty(), "prose is not a key-value: " + values.keySet());
    }

    /**
     * A fence cut off by the edge of the window: the {@code = end} arrives without its
     * {@code = begin}, which is logged against the content hash because the keys are alphabetical -
     * so {@code bed_temperature} (12,089 bytes from EOF) is lost before
     * {@code first_layer_temperature} (7,683) is. What survived is still captured, by the loose rule.
     */
    @Test
    void aFenceWhoseBeginningFellOutsideTheWindowStillCapturesWhatSurvived() {
        var values = capture("""
                ; first_layer_temperature = 240
                ; prusaslicer_config = end
                """).values();

        assertEquals("240", values.get("first_layer_temperature"));
        assertFalse(values.containsKey("prusaslicer_config"), "and the stray marker is not a row");
    }

    // The head window is read before the tail, and the summary PrusaSlicer repeats at the bottom
    // must not overwrite what the top said.
    @Test
    void theFirstValueSeenForAKeyWins() {
        var values = capture("; layer_height = 0.2\n", "; layer_height = 0.3\n").values();

        assertEquals("0.2", values.get("layer_height"));
    }

    @Test
    void aFileWithNoCommentsCapturesNothing() {
        var captured = capture("G21\nG90\nG28\nG1 X10 Y10 E0\n");

        assertTrue(captured.values().isEmpty());
        assertEquals("none", captured.dialect());
    }

    @Test
    void theCapturedMapIsImmutable() {
        var values = capture(FENCE).values();

        assertThrows(UnsupportedOperationException.class, () -> values.put("a", "b"));
    }
}
