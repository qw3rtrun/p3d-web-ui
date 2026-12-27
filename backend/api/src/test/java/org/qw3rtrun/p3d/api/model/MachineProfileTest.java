package org.qw3rtrun.p3d.api.model;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a machine turned out to be, as the pages ask it.
 *
 * <p>Two different questions the Storage tab is rendered from: {@link MachineProfile#hasSdCard()}
 * says whether the firmware has a card reader, {@link MachineProfile#isKnown()} says whether
 * anything has ever asked - collapsing them would say "no SD card support" to an unplugged machine.
 */
class MachineProfileTest {

    private static MachineProfile reported(Map<String, Boolean> capabilities) {
        return new MachineProfile(Map.of(), capabilities, LocalDateTime.now());
    }

    @Test
    void aFirmwareReportingACardReaderHasOne() {
        assertTrue(reported(Map.of("SDCARD", true)).hasSdCard());
    }

    @Test
    void aFirmwareReportingNoCardReaderHasNone() {
        assertFalse(reported(Map.of("SDCARD", false)).hasSdCard());
    }

    /**
     * A machine that has reported but never mentioned the capability has none, as far as this
     * goes - mainline Marlin always writes the line, so offering a card tab here is worse than not.
     */
    @Test
    void anUnmentionedCapabilityIsNotACardReader() {
        assertFalse(reported(Map.of("EEPROM", true)).hasSdCard());
    }

    /**
     * A machine nothing has ever reached has no card reader <em>and</em> is not known, which is the
     * distinction the tab's two tooltips are built on.
     */
    @Test
    void aMachineNothingHasAskedIsNotKnownAndHasNoCard() {
        var unknown = MachineProfile.unknown();

        assertFalse(unknown.hasSdCard());
        assertFalse(unknown.isKnown(), "the page must be able to say 'not reported yet' instead");
    }

    /**
     * Reported-with-no-reader and never-reported are both "no card", told apart by
     * {@code isKnown} - the whole of the three-state rule {@code monitor.html}'s tooltip is built on.
     */
    @Test
    void theTwoReasonsForNoCardAreToldApartByWhetherAnythingReported() {
        var noReader = reported(Map.of("SDCARD", false));
        var neverAsked = MachineProfile.unknown();

        assertFalse(noReader.hasSdCard());
        assertFalse(neverAsked.hasSdCard());

        assertTrue(noReader.isKnown(), "this machine answered, and the answer was no");
        assertFalse(neverAsked.isKnown(), "this one never answered at all");
    }

    // ------------------------------------------------------------------------------ the EEPROM

    /**
     * The capability is spelled {@code EEPROM} on the wire - the whole point of this test. Issue
     * #88's checklist calls it {@code EEPROM_SETTINGS}, Marlin's build macro, which never leaves
     * the compiler; what a machine writes is {@code Cap:EEPROM:1}, measured off MarlinSim among
     * its 38 {@code Cap:} lines and cross-checked against
     * {@code Marlin/src/gcode/host/M115.cpp} on {@code 2.1.x}.
     */
    @Test
    void aFirmwareReportingAnEepromHasOne() {
        assertTrue(reported(Map.of("EEPROM", true)).hasEeprom());
    }

    @Test
    void aFirmwareReportingNoEepromHasNone() {
        assertFalse(reported(Map.of("EEPROM", false)).hasEeprom());
    }

    /** The build macro is not the capability, so a profile carrying only it answers no. */
    @Test
    void theBuildMacroNameIsNotTheCapability() {
        assertFalse(reported(Map.of("EEPROM_SETTINGS", true)).hasEeprom(),
                "EEPROM_SETTINGS is the compile-time flag; Cap:EEPROM is what reaches the wire");
    }

    /** An EEPROM and a card reader are separate questions, so neither answers for the other. */
    @Test
    void theEepromAndTheCardAreSeparateCapabilities() {
        var cardOnly = reported(Map.of("SDCARD", true));
        var eepromOnly = reported(Map.of("EEPROM", true));

        assertFalse(cardOnly.hasEeprom());
        assertFalse(eepromOnly.hasSdCard());
    }

    /**
     * A machine nothing has ever reached has no EEPROM <em>and</em> is not known - the same
     * three-state rule the Storage tab keeps, now for the Settings tab.
     */
    @Test
    void aMachineNothingHasAskedIsNotKnownAndHasNoEeprom() {
        var unknown = MachineProfile.unknown();

        assertFalse(unknown.hasEeprom());
        assertFalse(unknown.isKnown(), "the page must be able to say 'not reported yet' instead");
    }

    // ------------------------------------------------------------- the binary file transfer

    /**
     * {@code Cap:BINARY_FILE_TRANSFER:1} is what a build with Marlin's Binary Protocol writes -
     * measured off MarlinSim ({@code Marlin bugfix-2.1.x}, compiled Oct 29 2026) on 2026-11-16,
     * among its 40 {@code Cap:} lines and beside {@code Cap:SDCARD:1} and {@code Cap:SD_WRITE:1}.
     */
    @Test
    void aFirmwareReportingTheBinaryProtocolHasIt() {
        assertTrue(reported(Map.of("BINARY_FILE_TRANSFER", true)).hasBinaryFileTransfer());
    }

    @Test
    void aFirmwareReportingNoBinaryProtocolHasNone() {
        assertFalse(reported(Map.of("BINARY_FILE_TRANSFER", false)).hasBinaryFileTransfer());
    }

    /**
     * A card reader is not the binary protocol. Most builds have the first and not the second, so
     * a machine answering the Storage tab's question must not be assumed to answer this one.
     */
    @Test
    void theCardAndTheBinaryProtocolAreSeparateCapabilities() {
        assertFalse(reported(Map.of("SDCARD", true, "SD_WRITE", true)).hasBinaryFileTransfer());
        assertFalse(reported(Map.of("BINARY_FILE_TRANSFER", true)).hasSdCard());
    }

    /** Never reported and "firmware does not know the capability" are both false; {@code isKnown} tells them apart. */
    @Test
    void aMachineNothingHasAskedIsNotKnownAndHasNoBinaryFileTransfer() {
        var unknown = MachineProfile.unknown();

        assertFalse(unknown.hasBinaryFileTransfer());
        assertFalse(unknown.isKnown(), "the checkbox must be able to say 'not reported yet' instead");
    }

    // ------------------------------------------------------- the long-filename write

    /**
     * {@code Cap:LFN_WRITE:1} is what a build with {@code LONG_FILENAME_WRITE_SUPPORT} writes.
     * Measured the other way round: {@code LongFileNameProbe} against MarlinSim
     * ({@code Marlin bugfix-2.1.x}, compiled Nov 18 2026) on 2026-11-21 reported
     * {@code Cap:LFN_WRITE:0}, and on that machine {@code M28 ninechars.gco} answered
     * {@code open failed, File: ninechars.gco.} while still answering {@code ok}.
     */
    @Test
    void aFirmwareReportingTheLongFilenameWriteHasIt() {
        assertTrue(reported(Map.of("LFN_WRITE", true)).hasLongFilenameWrite());
    }

    @Test
    void aFirmwareReportingNoLongFilenameWriteHasNone() {
        assertFalse(reported(Map.of("LFN_WRITE", false)).hasLongFilenameWrite());
    }

    /**
     * {@code Cap:LONG_FILENAME} and {@code Cap:LFN_WRITE} are two capabilities and only the second
     * governs what {@code M28} will accept - {@code Marlin/src/gcode/host/M115.cpp} reports the
     * first from {@code LONG_FILENAME_HOST_SUPPORT} (reading and listing long names) and the second
     * from {@code LONG_FILENAME_WRITE_SUPPORT}. A host gated on the wrong one would shorten a name
     * a capable machine would have taken, or send one an incapable machine silently drops.
     */
    @Test
    void readingLongNamesIsNotWritingThem() {
        assertFalse(reported(Map.of("LONG_FILENAME", true)).hasLongFilenameWrite(),
                "LONG_FILENAME is host-side reading support; LFN_WRITE is what M28 obeys");
    }

    /** Never reported and "firmware does not know the capability" are both false; {@code isKnown} tells them apart. */
    @Test
    void aMachineNothingHasAskedIsNotKnownAndCannotWriteALongName() {
        var unknown = MachineProfile.unknown();

        assertFalse(unknown.hasLongFilenameWrite());
        assertFalse(unknown.isKnown(), "the upload must be able to say 'not reported yet' instead");
    }

    /** A BLTouch on a bilinear build: a probe, and a probing {@code G29} to drive it. */
    @Test
    void aFirmwareReportingAProbeAndAutoLevelingCanLevelItsBed() {
        assertTrue(reported(Map.of("Z_PROBE", true, "AUTOLEVEL", true)).hasAutoBedLeveling());
    }

    /**
     * Either one alone is not enough. A probe with no automatic leveling built has no unattended
     * {@code G29}; {@code AUTOLEVEL} without a probe cannot happen in mainline Marlin, but a fork's
     * roster is not this host's to trust, and offering a pass that would probe with nothing is worse
     * than not offering it.
     */
    @Test
    void aProbeAloneOrAutoLevelingAloneIsNotEnough() {
        assertFalse(reported(Map.of("Z_PROBE", true, "AUTOLEVEL", false)).hasAutoBedLeveling());
        assertFalse(reported(Map.of("Z_PROBE", true)).hasAutoBedLeveling());
        assertFalse(reported(Map.of("Z_PROBE", false, "AUTOLEVEL", true)).hasAutoBedLeveling());
    }

    /** Never reported and "firmware does not know the capability" are both false; {@code isKnown} tells them apart. */
    @Test
    void aMachineNothingHasAskedIsNotKnownAndCannotLevelItsBed() {
        var unknown = MachineProfile.unknown();

        assertFalse(unknown.hasAutoBedLeveling());
        assertFalse(unknown.isKnown());
    }

    /** The capability map is the firmware's own, so an unusual key is carried rather than dropped. */
    @Test
    void theCapabilityMapIsKeptAsReported() {
        var capabilities = new LinkedHashMap<String, Boolean>();
        capabilities.put("SDCARD", true);
        capabilities.put("SOMETHING_NEW", true);

        var profile = reported(capabilities);

        assertTrue(profile.hasSdCard());
        assertEquals(2, profile.capabilities().size());
    }
}
