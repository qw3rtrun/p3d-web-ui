package org.qw3rtrun.p3d.files.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The short name a stored file has on every card (issue #214). The shape is the one
 * {@code LongFileNameProbe} measured against MarlinSim (bugfix-2.1.x, compiled Nov 18 2026) on
 * 2026-11-21 as the only one {@code M28} opens: an 8.3 name of {@code A-Z0-9} - a generated one adds
 * VFAT's tilde - and anything else is echoed {@code open failed} with nothing written.
 */
class ShortNamesTest {

    /** A base that already fits keeps its spelling, upper case, with an extension {@code M20} lists. */
    @ParameterizedTest
    @CsvSource({
            "eightchr.gco,  EIGHTCHR.GCO",
            "benchy.gcode,  BENCHY.GCO",
            "cube.g,        CUBE.G",
            "Cube.GCO,      CUBE.GCO",
            "benchy,        BENCHY.GCO",
            "notes.txt,     NOTES.GCO",
    })
    void aBaseThatFitsKeepsItsSpelling(String name, String expected) {
        assertEquals(expected, ShortNames.candidate(name, 0));
    }

    /**
     * Each of these was measured as refused on that simulator, for a different reason:
     * {@code ninechars.gco} is one character over the base, {@code my file.gco} carries a space, and
     * {@code a_very_long_benchy_name.gco} is both long and full of underscores.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ninechars.gco", "my file.gco", "a_very_long_benchy_name.gco", "___.gcode", ""})
    void aNameTheFirmwareWouldRefuseIsGeneratedToFit(String name) {
        assertDos83(ShortNames.candidate(name, 0));
    }

    /** Deterministic: the same name always gives the same sequence, with no clock or counter in it. */
    @Test
    void theSameNameGivesTheSameCandidates() {
        for (int attempt = 0; attempt < 3; attempt++) {
            assertEquals(ShortNames.candidate("a_very_long_benchy_name.gco", attempt),
                    ShortNames.candidate("a_very_long_benchy_name.gco", attempt));
        }
    }

    /** Two names sharing the four-character prefix still differ - the fingerprint is for that. */
    @Test
    void twoNamesSharingAPrefixGetDifferentShortNames() {
        assertNotEquals(ShortNames.candidate("averylongname1.gco", 0),
                ShortNames.candidate("averylongname2.gco", 0));
    }

    /**
     * Later attempts are what lets two stored files with the same name hold different names on one
     * card. Every attempt is a valid 8.3 name, and the first few differ from each other - a fitting
     * base too, whose second attempt has to leave its own spelling to be anything else.
     */
    @ParameterizedTest
    @ValueSource(strings = {"benchy.gcode", "a_very_long_benchy_name.gco"})
    void laterAttemptsAreDistinctValidNames(String name) {
        var seen = new HashSet<String>();
        for (int attempt = 0; attempt < 8; attempt++) {
            var candidate = ShortNames.candidate(name, attempt);
            assertDos83(candidate);
            assertTrue(seen.add(candidate), "attempt " + attempt + " repeated " + candidate);
        }
    }

    private static void assertDos83(String name) {
        var dot = name.lastIndexOf('.');
        assertTrue(dot > 0, "a card name always has an extension: " + name);
        var base = name.substring(0, dot);
        var extension = name.substring(dot + 1);

        assertTrue(base.length() <= 8, "base too long for DOS 8.3: " + name);
        assertTrue(base.matches("[A-Z0-9]+|[A-Z0-9]{1,4}~[0-9A-F]{3}"),
                "a base is upper-case A-Z0-9, or a generated prefix, a tilde and a fingerprint: " + name);
        assertTrue(extension.equals("GCO") || extension.equals("G"),
                "the extension is one M20 lists: " + name);
    }
}
