package org.qw3rtrun.p3d.frontend.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.qw3rtrun.p3d.g.code.core.GEncoder;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a request body becomes on the wire.
 *
 * <p>The one translation left in the application: {@code api} used to carry a command record for
 * each of these with a translating switch in {@code core}, a hand-maintained mirror of the protocol.
 * The runtime now takes {@code GRq} directly, so this is the whole of the mapping, asserted as the
 * G-code that comes out rather than the command object - the bytes are what a printer sees. The
 * other half, that the aggregate sends what it is handed, is {@code PrinterStateMotionTest} in
 * {@code :backend:core}.
 */
class PrinterCommandTranslationTest {

    private static List<String> wire(PrinterCommand command) {
        return command.toMarlin().stream()
                .map(c -> GEncoder.INSTANCE.encode(c.encode()))
                .toList();
    }

    /** One command, for the requests that are only ever one. */
    private static String one(PrinterCommand command) {
        var lines = wire(command);
        assertEquals(1, lines.size(), () -> command + " became " + lines);
        return lines.getFirst();
    }

    // ---------------------------------------------------------- temperatures

    @Test
    void aHotendTargetBecomesM104WithItsTool() {
        assertEquals("M104 S60.0 T0", one(new SetHotendTarget(0, new BigDecimal("60.0"))));
        assertEquals("M104 S210.5 T1", one(new SetHotendTarget(1, new BigDecimal("210.5"))));
    }

    // The browser can leave index out; defaulting here rather than letting a null travel keeps the
    // aggregate's extruder-count check meaningful.
    @Test
    void aHotendTargetWithNoToolMeansTheFirst() {
        assertEquals("M104 S60.0 T0", one(new SetHotendTarget(null, new BigDecimal("60.0"))));
    }

    @Test
    void aBedTargetBecomesM140() {
        assertEquals("M140 S60.0", one(new SetBedTarget(new BigDecimal("60.0"))));
    }

    @Test
    void aTemperatureRequestBecomesM105() {
        assertEquals("M105", one(new RequestTemperatureReport(null)));
        assertEquals("M105 T2", one(new RequestTemperatureReport(2)));
    }

    // It did not, before these records existed: the endpoint bound `:gcode`'s generated class
    // whose property is `seconds`, so `period` matched nothing and every request silently asked
    // for the firmware's default - the reason this package survived the rest of the mirror deleted.
    @Test
    void autoReportingCarriesThePeriod() {
        assertEquals("M155 S1", one(new SetTemperatureAutoReport(1)));
        assertEquals("M155 S0", one(new SetTemperatureAutoReport(0)));
        assertEquals("M155", one(new SetTemperatureAutoReport(null)));
    }

    // ---------------------------------------------------------------- homing

    // A bare G28 is Marlin's "home everything", what naming no axis means.
    @Test
    void homingNothingInParticularHomesEverything() {
        assertEquals("G28", one(new HomeAxes(null, null, null)));
    }

    @Test
    void homingNamedAxesSendsOnlyThose() {
        assertEquals("G28 X Z", one(new HomeAxes(true, false, true)));
    }

    // G28 X0 is a legal line meaning something subtly different in some firmwares - an axis is a
    // flag here, not a value, and emitting one would go unnoticed until a machine homed the wrong way.
    @Test
    void anAxisIsAFlagWithNoValue() {
        var line = one(new HomeAxes(true, true, true));
        assertEquals("G28 X Y Z", line);
        assertFalse(line.contains("X0"), line);
    }

    // ---------------------------------------------------------------- moving

    @Test
    void anAbsoluteMoveIsOneCommand() {
        assertEquals("G1 X10 Y20 F3000",
                one(new MoveAxes(new BigDecimal("10"), new BigDecimal("20"), null, null,
                        new BigDecimal("3000"), false)));
    }

    // G91 is modal - the machine stays in relative mode until told otherwise - so forgetting the
    // trailing G90 would leave every later absolute move, including a print's, offset from wherever
    // the toolhead happened to be.
    @Test
    void aRelativeMoveRestoresAbsoluteModeAfterwards() {
        assertEquals(
                List.of("G91", "G1 X10", "G90"),
                wire(new MoveAxes(new BigDecimal("10"), null, null, null, null, true)));
    }

    @Test
    void aMoveCarriesTheExtruderAndTheFeedrate() {
        assertEquals("G1 Z0.2 E5 F1200",
                one(new MoveAxes(null, null, new BigDecimal("0.2"), new BigDecimal("5"),
                        new BigDecimal("1200"), false)));
    }

    // ------------------------------------------------- levelling a bed corner

    // The order is the whole safety property: hop to a travel height, cross the bed, then descend
    // to the check height. Any other order drags the nozzle across the bed at 0.2mm.
    @Test
    void aBedCornerIsHopThenTravelThenDescend() {
        assertEquals(
                List.of("G1 Z5 F600", "G1 X30 Y30 F3000", "G1 Z0.2 F600"),
                wire(corner(new BigDecimal("30"), new BigDecimal("30"),
                        new BigDecimal("5"), new BigDecimal("0.2"))));
    }

    // No mode switch around any of the three: the machine's resting mode is absolute, which is why
    // MoveAxes returns a bare G1 when it is not relative. A stray G91 here would make the second
    // corner a relative offset from the first and send the toolhead off the bed.
    @Test
    void aBedCornerSendsNoModeSwitch() {
        var lines = wire(corner(new BigDecimal("30"), new BigDecimal("30"),
                new BigDecimal("5"), new BigDecimal("0.2")));
        assertFalse(lines.contains("G91"), () -> "a relative corner would leave the bed: " + lines);
        assertFalse(lines.contains("G90"), () -> "nothing switched mode, so nothing restores it: " + lines);
    }

    // The browser omits the hop when the nozzle is already clear - a second corner in a sequence,
    // where only the XY and the descend are new. Omitted, not zero: G1 Z0 is a move to the bed.
    @Test
    void aCornerWithNoTravelHeightStartsWithTheTravel() {
        assertEquals(
                List.of("G1 X30 Y30 F3000", "G1 Z0.2 F600"),
                wire(corner(new BigDecimal("30"), new BigDecimal("30"),
                        null, new BigDecimal("0.2"))));
    }

    // And with no check height it ends with the travel, which is how an operator parks the nozzle
    // over a corner without lowering it onto the screw.
    @Test
    void aCornerWithNoCheckHeightEndsWithTheTravel() {
        assertEquals(
                List.of("G1 Z5 F600", "G1 X30 Y30 F3000"),
                wire(corner(new BigDecimal("30"), new BigDecimal("30"),
                        new BigDecimal("5"), null)));
    }

    // Both axes absent means the corner is only a change of height - checking the same corner again
    // after turning its screw.
    @Test
    void aCornerWithNoAxesIsTheTwoHeightMovesAlone() {
        assertEquals(
                List.of("G1 Z5 F600", "G1 Z0.2 F600"),
                wire(corner(null, null, new BigDecimal("5"), new BigDecimal("0.2"))));
    }

    // One axis is still a travel, carrying only that axis - an unmentioned Y must not become Y0,
    // which on an absolute move is the front edge of the bed rather than "leave it alone".
    @Test
    void aCornerWithOneAxisTravelsOnThatAxisAlone() {
        var lines = wire(corner(null, new BigDecimal("30"),
                new BigDecimal("5"), new BigDecimal("0.2")));
        assertEquals(List.of("G1 Z5 F600", "G1 Y30 F3000", "G1 Z0.2 F600"), lines);
        assertFalse(lines.get(1).contains("X"), () -> "an unmentioned axis must not travel: " + lines);
    }

    // A null feed rate leaves the machine's own, exactly as MoveAxes does - the F word is left out
    // rather than sent as zero, which would be a move that never finishes.
    @Test
    void aCornerWithNoFeedRatesOmitsF() {
        var lines = wire(new MoveToBedCorner(new BigDecimal("30"), new BigDecimal("30"),
                new BigDecimal("5"), new BigDecimal("0.2"), null, null));
        assertEquals(List.of("G1 Z5", "G1 X30 Y30", "G1 Z0.2"), lines);
        assertFalse(String.join(" ", lines).contains("F"), () -> "no feed rate was asked for: " + lines);
    }

    /** A corner at the feed rates the wizard uses: 3000 mm/min across, 600 mm/min up and down. */
    private static MoveToBedCorner corner(BigDecimal x, BigDecimal y,
                                          BigDecimal travelZ, BigDecimal checkZ) {
        return new MoveToBedCorner(x, y, travelZ, checkZ,
                new BigDecimal("3000"), new BigDecimal("600"));
    }

    // ------------------------------------------------------- bed leveling

    /**
     * A bare {@code G29} and nothing in front of it. No word, because every {@code G29} word means
     * something different in each leveling build and none says which one a machine has; no
     * {@code G28}, because the aggregate refuses per command and a home bundled here would still be
     * sent when the {@code G29} behind it was refused - during a card print, for one.
     */
    @Test
    void aLevelingPassIsABareG29() {
        assertEquals(List.of("G29"), wire(new LevelBed()));
    }

    /** {@code V1} alone: the other {@code M420} words change leveling, and this is a read. */
    @Test
    void readingTheMeshIsM420V1AndNothingElse() {
        assertEquals("M420 V1", one(new ReadBedMesh()));
    }

    // ------------------------------------------------------- the PID autotune (#178)

    /** The run the probe captured end to end: three cycles at 200 C, one command, nothing else. */
    @Test
    void anAutotuneIsOneM303WithTheOperatorsFigures() {
        assertEquals("M303 E0 C3 S200",
                one(new StartPidAutotune(0, new BigDecimal("200"), 3)));
        assertEquals("M303 E0 C8 S240",
                one(new StartPidAutotune(0, new BigDecimal("240"), 8)));
    }

    /**
     * No {@code C} word rather than {@code C0} or a hardcoded five: Marlin's own default is five and
     * omitting the word is how a request asks for it, so a browser that leaves the field out gets the
     * firmware's behaviour instead of this host's opinion of it.
     */
    @Test
    void anAutotuneWithNoCycleCountOmitsC() {
        var line = one(new StartPidAutotune(0, new BigDecimal("200"), null));

        assertEquals("M303 E0 S200", line);
        assertFalse(line.contains("C"), () -> "a cycle count nobody asked for: " + line);
    }

    /** As SetHotendTarget does, so the aggregate's extruder-count check has a number to work with. */
    @Test
    void anAutotuneWithNoHeaterMeansTheFirst() {
        assertEquals("M303 E0 C3 S200",
                one(new StartPidAutotune(null, new BigDecimal("200"), 3)));
    }

    /**
     * <strong>No {@code M303} may ever carry a {@code U} word.</strong> {@code U1} is Marlin's "apply
     * what you measure" flag - measured, it <em>does</em> store - and the review is the whole feature,
     * because a thermal loop written with nobody looking at it is how a heater runs away. There is no
     * field on the record that can produce the word, and this asserts that across every shape a
     * request can take rather than on one example.
     */
    @Test
    void noAutotuneRequestCanCarryTheAutoApplyFlag() {
        var requests = List.of(
                new StartPidAutotune(0, new BigDecimal("200"), 3),
                new StartPidAutotune(0, new BigDecimal("200"), null),
                new StartPidAutotune(null, null, null),
                new StartPidAutotune(1, new BigDecimal("240"), 10));

        for (var request : requests) {
            for (var line : wire(request)) {
                assertFalse(line.contains("U"),
                        () -> "an M303 asking the firmware to apply its own result: " + line);
            }
        }
    }

    /**
     * Apply is exactly two commands, in that order and adjacent - the second is the point. Without
     * the {@code M500} the constants are lost at the next power cycle, which is the quietest failure
     * available: the machine prints correctly until it is switched off. One list because the runtime
     * applies a list as one task, so nothing can land between the write and the save.
     */
    @Test
    void applyingConstantsWritesThemAndThenSavesThem() {
        assertEquals(
                List.of("M301 E0 P33.28 I10.95 D25.29", "M500"),
                wire(new ApplyPidConstants(new BigDecimal("33.28"), new BigDecimal("10.95"),
                        new BigDecimal("25.29"))));
    }

    /**
     * A partial set reaches no machine at all. {@code PidTuneResult} carries all three gains on one
     * line because the firmware writes all three at once, so there is no half-measurement to apply -
     * and an {@code M301} with a word missing is not "leave that gain alone", it is a request nothing
     * here has measured. An empty list rather than a throw, because the record binds from an HTTP
     * body.
     */
    @Test
    void applyingAnIncompleteSetSendsNothing() {
        assertEquals(List.of(), wire(new ApplyPidConstants(
                new BigDecimal("33.28"), null, new BigDecimal("25.29"))));
        assertEquals(List.of(), wire(new ApplyPidConstants(null, null, null)));
    }

    /** The scale the operator was shown is the scale that reaches the wire - no rounding, no padding. */
    @Test
    void theConstantsReachTheWireExactlyAsMeasured() {
        assertEquals(
                List.of("M301 E0 P22.2 I1.08 D114", "M500"),
                wire(new ApplyPidConstants(new BigDecimal("22.2"), new BigDecimal("1.08"),
                        new BigDecimal("114"))));
    }

    // --------------------------------------------------------------- the fan

    @Test
    void aFanSpeedIsSentOnTheMarlinPwmScale() {
        assertEquals("M106 S128", one(new SetFanSpeed(null, 128)));
    }

    // Marlin's docs list both I and P as "index" and the generated class carries both, but P is
    // what mainline firmware reads as the fan number, matching M107.
    @Test
    void aNamedFanTravelsInP() {
        assertEquals("M106 S200 P1", one(new SetFanSpeed(1, 200)));
    }

    // Zero is M107, the documented "off", rather than M106 S0.
    @Test
    void zeroSpeedTurnsTheFanOff() {
        assertEquals("M107", one(new SetFanSpeed(null, 0)));
        assertEquals("M107", one(new SetFanSpeed(null, null)));
    }

    // ------------------------------------------------- settings and position

    @Test
    void storingSettingsIsM500() {
        assertEquals("M500", one(new StoreSettings()));
    }

    @Test
    void askingWhereTheToolheadIsIsM114() {
        assertEquals("M114", one(new RequestPosition()));
    }

    // M119 takes no parameters at all, so there is nothing here that could drift - the assertion is
    // that the one request this records makes is still the one command.
    @Test
    void askingForTheEndstopsIsM119() {
        assertEquals("M119", one(new ReadEndstops()));
    }

    // M503 is asserted bare, not with S or C: S0 drops the section headings the Settings tab groups
    // by, and C compares against compiled defaults instead of what is live - a flag slipped in here
    // would be invisible on this side and show up as an ungrouped tab.
    @Test
    void theFourSettingsOperationsAreBareMCodes() {
        assertEquals("M503", one(new ReadSettings()));
        assertEquals("M501", one(new RevertSettings()));
        assertEquals("M502", one(new ResetSettingsToDefaults()));
        assertEquals("M504", one(new ValidateSettings()));
    }

    // ------------------------------------------------- changing a setting

    // Every assertion below is the exact wire text, because the generated classes' parameter names
    // name a different letter than they write: SetAxisStepsPerUnit's first is `steps` and writes X,
    // SetStartingAcceleration's is `accel` and writes P, SetHomeOffsets' is `offset` and writes P
    // rather than X - only the string would catch M206 P-0.1 (select a tool) replacing M206 Z-0.1
    // (lower a nozzle).

    @Test
    void stepsPerUnitIsM92WithTheAxesItWasGiven() {
        assertEquals("M92 X80 Y80 Z400 E500",
                one(new SetStepsPerUnit(new BigDecimal("80"), new BigDecimal("80"),
                        new BigDecimal("400"), new BigDecimal("500"))));
    }

    // Not zero: an axis with no steps per millimetre cannot move, so "leave it alone" and "set it
    // to nothing" must not be the same request - the same rule holds for every setter in this group.
    @Test
    void anUnnamedAxisIsLeftOutRatherThanZeroed() {
        var line = one(new SetStepsPerUnit(new BigDecimal("81"), null, null, null));
        assertEquals("M92 X81", line);
        assertFalse(line.contains("Y"), line);
        assertFalse(line.contains("E0"), line);
    }

    @Test
    void maxFeedratesAreM203() {
        assertEquals("M203 X300 Y300 Z5 E25",
                one(new SetMaxFeedrates(new BigDecimal("300"), new BigDecimal("300"),
                        new BigDecimal("5"), new BigDecimal("25"))));
        assertEquals("M203 X250", one(new SetMaxFeedrates(new BigDecimal("250"), null, null, null)));
    }

    // M201, whose first generated parameter is called `accel` and writes X.
    @Test
    void maxAccelerationsAreM201AndTheFirstWordIsX() {
        assertEquals("M201 X2500 Y2500 Z100 E5000",
                one(new SetMaxAccelerations(new BigDecimal("2500"), new BigDecimal("2500"),
                        new BigDecimal("100"), new BigDecimal("5000"))));
        assertEquals("M201 X2500",
                one(new SetMaxAccelerations(new BigDecimal("2500"), null, null, null)));
    }

    // The generated class also carries S, a legacy spelling of print acceleration that mainline
    // Marlin still reads; it stays out, since two words for one setting is two answers to one
    // question, and the assertion that S is absent is what keeps it out.
    @Test
    void accelerationsAreM204InPrintRetractTravelOrder() {
        var line = one(new SetAccelerations(new BigDecimal("2000"), new BigDecimal("3000"),
                new BigDecimal("4000")));
        assertEquals("M204 P2000 R3000 T4000", line);
        assertFalse(line.contains("S"), "the legacy S spelling must not be sent beside P: " + line);

        assertEquals("M204 P2000",
                one(new SetAccelerations(new BigDecimal("2000"), null, null)));
    }

    // B is an integer, the rest decimals (the firmware's own split). J (junction deviation) writes
    // from a generated parameter called `deviation`; the four jerk parameters ahead of it (first
    // called `jerk`, writing X) are left null, since a junction-deviation build ignores a jerk word
    // while appearing to take it.
    @Test
    void advancedMotionIsM205WithNoJerkWords() {
        var line = one(new SetAdvancedMotion(20000, new BigDecimal("0"), new BigDecimal("0"),
                new BigDecimal("0.013")));
        assertEquals("M205 B20000 S0 T0 J0.013", line);
        assertFalse(line.contains("X"), "a jerk word would be ignored and look applied: " + line);

        assertEquals("M205 J0.02",
                one(new SetAdvancedMotion(null, null, null, new BigDecimal("0.02"))));
    }

    // Real damage would follow from the generated name here: SetHomeOffsets' first parameter is
    // called `offset` and writes P, the tool index on a per-tool-offset build - binding a Z offset
    // to it would send M206 P-0.1, selecting a tool rather than lowering a nozzle.
    @Test
    void aHomeOffsetIsM206AndNeverCarriesP() {
        var line = one(new SetHomeOffset(null, null, new BigDecimal("-0.1")));
        assertEquals("M206 Z-0.1", line);
        assertFalse(line.contains("P"), "P is the tool index, not an offset: " + line);

        assertEquals("M206 X0 Y0 Z-0.1",
                one(new SetHomeOffset(new BigDecimal("0"), new BigDecimal("0"),
                        new BigDecimal("-0.1"))));
    }

    // BigDecimal keeps 80.00 and 80 apart and the encoder writes what it is handed, so nothing in
    // this chain invents a precision - which matters since the firmware's own report comes back at
    // two decimal places and normalising to that would be making up digits.
    @Test
    void nothingInTheChainInventsAScale() {
        assertEquals("M92 X81", one(new SetStepsPerUnit(new BigDecimal("81"), null, null, null)));
        assertEquals("M92 X81.00",
                one(new SetStepsPerUnit(new BigDecimal("81.00"), null, null, null)));
    }

    // ------------------------------------------------- the card

    @Test
    void mountingAndReleasingTheCardAreM21AndM22() {
        assertEquals("M21", one(new MountCard()));
        assertEquals("M22", one(new ReleaseCard()));
    }

    // Cap:LONG_FILENAME:0 on this firmware, so L would ask for something it cannot give - a flag
    // one machine ignores and another honours is two different answers to one request.
    @Test
    void listingTheCardIsABareM20() {
        assertEquals("M20", one(new ListFiles()));
    }

    @Test
    void deletingAFileIsM30WithItsName() {
        assertEquals("M30 BENCHY.GCO", one(new DeleteFile("BENCHY.GCO")));
    }

    // Sent as a unit by PrinterControl.send. One M32 is expressible (#37) and is not what a print
    // takes: M32 parses its line for parameters, so a `p` in the filename means "call as a
    // subroutine" and a second file prints after this one. #109, and PrintFile carries the capture.
    @Test
    void printingAFileIsSelectThenStart() {
        assertEquals(List.of("M23 BENCHY.GCO", "M24"), wire(new PrintFile("BENCHY.GCO")));
    }

    // Trimmed because a trailing blank would reach the card as part of the name: the firmware takes
    // everything to the end of the line, so "M30 a.gco " and "M30 a.gco" are not the same request.
    @Test
    void aNameIsTrimmedBeforeItTravels() {
        assertEquals("M30 A.GCO", one(new DeleteFile("  A.GCO  ")));
    }

    // The newline case is the one that matters: a filename is a bare rest-of-line string the
    // transport frames without parsing, so "a.gco\nM112" is a delete *and* an emergency stop. The
    // others are quieter - `;` opens a comment that swallows the checksum, `*` is the checksum
    // delimiter itself.
    @ParameterizedTest
    @ValueSource(strings = {
            "a.gco\nM112",
            "a.gco\r\nM112",
            "a.gco;M112",
            "a.gco*42",
            "café.gco",
            "",
            "   ",
    })
    void aFilenameThatWouldChangeTheBlockIsRefused(String name) {
        assertThrows(IllegalArgumentException.class, () -> new DeleteFile(name));
        assertThrows(IllegalArgumentException.class, () -> new PrintFile(name));
    }

    @Test
    void aMissingFilenameIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new DeleteFile(null));
    }

    // Spec 1.3: Marlin's line buffer is 96 bytes including the N word and checksum, and a line past
    // it is truncated and executed - so an over-long name would delete or print the wrong file. The
    // budget is taken at a six-digit line number, which an upload reaches on its own, so a name is
    // not accepted early in a session and refused later in it.
    @Test
    void aNameTooLongForABlockIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new DeleteFile("x".repeat(200)));
        // and one that fits is not
        assertEquals("M30 " + "x".repeat(60), one(new DeleteFile("x".repeat(60))));
    }
}
