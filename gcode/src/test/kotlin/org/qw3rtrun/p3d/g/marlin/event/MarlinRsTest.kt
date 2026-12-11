package org.qw3rtrun.p3d.g.marlin.event

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.qw3rtrun.p3d.g.protocol.ActionRs
import org.qw3rtrun.p3d.g.protocol.BaseRsDecoder
import org.qw3rtrun.p3d.g.protocol.BusyRs
import org.qw3rtrun.p3d.g.protocol.SimpleBusyRs
import org.qw3rtrun.p3d.g.protocol.GRs
import org.qw3rtrun.p3d.g.protocol.OkRs
import org.qw3rtrun.p3d.g.protocol.SimpleOkRs
import java.math.BigDecimal
import java.util.UUID

/**
 * Cover for the tier 1 Marlin reply events of todo 12.
 *
 * Four claims per event, the same ones [org.qw3rtrun.p3d.g.marlin.protocol.BaseRsTest] makes: the
 * shapes Marlin actually writes decode, the decoded value round-trips through `encode`, junk
 * decodes to absence rather than throwing, and no line is claimed by two decoders.
 *
 * The literals are taken from the firmware that writes them - `print_heater_state`,
 * `report_current_position`, `Endstops::report_states`, `M115.cpp`, `cardreader.cpp` - because
 * Marlin's G-code documentation covers only the request side of every command.
 */
class MarlinRsTest {

    private fun dec(s: String) = BigDecimal(s)

    @Nested
    inner class Temperature {

        @Test
        fun `the ordinary single-hotend report decodes`() {
            assertEquals(
                OkTemperatureRs(
                    hotend = HeaterReading(dec("210.00"), dec("210.00"), 127),
                    bed = HeaterReading(dec("60.00"), dec("60.00"), 80),
                ),
                TemperatureRsDecoder.decode("ok T:210.00 /210.00 B:60.00 /60.00 @:127 B@:80"),
            )
        }

        @Test
        fun `a report without the ok prefix carries the same payload in the other class`() {
            val report = TemperatureRsDecoder.decode("T:210.00 /210.00 B:60.00 /60.00 @:127 B@:80")
            assertEquals(false, report?.ok)
            assertEquals(HeaterReading(dec("210.00"), dec("210.00"), 127), report?.hotend)
            assertEquals(
                BareTemperatureRs(
                    hotend = HeaterReading(dec("210.00"), dec("210.00"), 127),
                    bed = HeaterReading(dec("60.00"), dec("60.00"), 80),
                ),
                report,
            )
        }

        @Test
        fun `only the ok-prefixed report is an acknowledgement`() {
            // The whole reason these are two classes. A host that frees a slot in its send window
            // per OkRs must not free one for an M155 auto-report the printer sent unbidden - it
            // would run ahead of a queue slot the printer never granted.
            val acked = TemperatureRsDecoder.decode("ok T:210.00 /210.00 @:127")!!
            val unbidden = TemperatureRsDecoder.decode("T:210.00 /210.00 @:127")!!

            assertTrue(acked is OkRs<*>)
            assertTrue(acked.ok)

            assertFalse(unbidden is OkRs<*>)
            assertFalse(unbidden.ok)

            // Same payload, different type - that is the only difference between them.
            assertEquals(unbidden.hotend, acked.hotend)
        }

        @Test
        fun `each class decodes only its own flavour`() {
            assertNull(BareTemperatureRs.decode("ok T:210.00 /210.00"))
            assertNull(OkTemperatureRs.decode("T:210.00 /210.00"))
            assertNotNull(BareTemperatureRs.decode("T:210.00 /210.00"))
            assertNotNull(OkTemperatureRs.decode("ok T:210.00 /210.00"))
        }

        @Test
        fun `a machine with no heated bed still reports`() {
            // The decoder this replaces required both T and B, so it read nothing at all here.
            val report = TemperatureRsDecoder.decode("ok T:24.31 /0.00 @:0")
            assertEquals(HeaterReading(dec("24.31"), dec("0.00"), 0), report?.hotend)
            assertNull(report?.bed)
        }

        @Test
        fun `multiple hotends are reported alongside the active one`() {
            val report = TemperatureRsDecoder.decode(
                "T:24.31 /0.00 B:23.87 /0.00 T0:24.31 /0.00 T1:25.02 /0.00 @:0 B@:0 @0:0 @1:0"
            )
            assertEquals(2, report?.hotends?.size)
            assertEquals(HeaterReading(dec("25.02"), dec("0.00"), 0), report?.hotends?.get(1))
        }

        @Test
        fun `every sensor letter Marlin writes is read`() {
            val report = TemperatureRsDecoder.decode(
                "T:200.00 /200.00 B:60.00 /60.00 C:40.00 /45.00 L:15.00 /10.00 " +
                    "P:23.50 /0.00 M:31.20 /0.00 R:199.80 /200.00 @:120 B@:70 C@:30"
            )
            assertEquals(dec("40.00"), report?.chamber?.current)
            assertEquals(30, report?.chamber?.power)
            assertEquals(dec("15.00"), report?.cooler?.current)
            assertEquals(dec("23.50"), report?.probe?.current)
            assertEquals(dec("31.20"), report?.board?.current)
            assertEquals(dec("199.80"), report?.redundant?.current)
        }

        @Test
        fun `a target-less report decodes, as the RepRap spec writes it`() {
            val report = TemperatureRsDecoder.decode("T:93.2 B:22.9")
            assertEquals(HeaterReading(dec("93.2")), report?.hotend)
            assertEquals(HeaterReading(dec("22.9")), report?.bed)
        }

        @Test
        fun `a temperature below absolute zero decodes, which is how absence is reported`() {
            assertEquals(dec("-280.00"), TemperatureRsDecoder.decode("T:-280.00 /0.00")?.hotend?.current)
        }

        @Test
        fun `every field of a full report is read`() {
            // This module's own model, and all of it: current, target and power per sensor. What a
            // host does with it is the host's business - the conversion to the application's
            // narrower view (one hotend, one bed, no nulls) lives in :backend:terminal, which is
            // the only layer that knows both models.
            val report = TemperatureRsDecoder.decode("ok T:210.00 /205.00 B:60.00 /55.00 @:127 B@:80")!!
            assertEquals(dec("210.00"), report.hotend?.current)
            assertEquals(dec("205.00"), report.hotend?.target)
            assertEquals(127, report.hotend?.power)
            assertEquals(dec("60.00"), report.bed?.current)
            assertEquals(dec("55.00"), report.bed?.target)
            assertEquals(80, report.bed?.power)
        }

        @Test
        fun `every shape round-trips`() {
            val lines = listOf(
                "ok T:210.00 /210.00 B:60.00 /60.00 @:127 B@:80",
                "T:24.31 /0.00 @:0",
                "T:24.31 /0.00 B:23.87 /0.00 T0:24.31 /0.00 T1:25.02 /0.00 @:0 B@:0 @0:0 @1:0",
                "T:93.2 B:22.9",
            )
            for (line in lines) {
                val report = TemperatureRsDecoder.decode(line)!!
                assertEquals(line, report.encode()) { "encode differs for: $line" }
                assertEquals(report, TemperatureRsDecoder.decode(report.encode()))
            }
        }

        // The scan is all-or-nothing, so a line that merely contains a `T:` is not a report.
        @ParameterizedTest
        @ValueSource(
            strings = [
                "//action:prompt_begin T:1", "echo:T:210", "ok", "wait",
                "X:0.00 Y:0.00 Z:0.00 E:0.00", "T:210.00 /210.00 nonsense",
                "T:", "T:210.00 /", "Cap:EEPROM:1", "", "   ",
            ]
        )
        fun `a line that is not a temperature report decodes to absence`(line: String) {
            assertNull(TemperatureRsDecoder.decode(line), "should not decode: $line")
        }

        @Test
        fun `a repeated field is malformed, not a silent overwrite`() {
            assertNull(TemperatureRsDecoder.decode("T:210.00 /210.00 T:220.00 /220.00"))
        }

        @Test
        fun `a power too wide for an Int yields absence and never throws`() {
            assertNull(TemperatureRsDecoder.decode("T:210.00 /210.00 @:99999999999"))
        }

        /**
         * Characterisation of the field grammar, written while it was still a regex.
         *
         * Two alternatives - a power field and a sensor field - under `CASE_INSENSITIVE`, with
         * power first because `B@` would otherwise start matching as sensor `B`. What none of it
         * had a test for: where blanks are allowed, that a sensor value may be signed or lead with
         * the point while a **power may not**, and what `ok` has to be followed by.
         */
        @Test
        fun `blanks are allowed after every colon and around the slash`() {
            val report = TemperatureRsDecoder.decode("T: 210.00 / 205.00 @: 127")!!
            assertEquals(dec("210.00"), report.hotend?.current)
            assertEquals(dec("205.00"), report.hotend?.target)
            assertEquals(127, report.hotend?.power)
        }

        @Test
        fun `a sensor value may be signed or lead with the point, and a power may not`() {
            assertEquals(dec("-5.0"), TemperatureRsDecoder.decode("T:-5.0")?.hotend?.current)
            assertEquals(dec("+5.0"), TemperatureRsDecoder.decode("T:+5.0")?.hotend?.current)
            assertEquals(dec(".5"), TemperatureRsDecoder.decode("T:.5")?.hotend?.current)

            // The power field is `[0-9]+` - unsigned, no point.
            assertNull(TemperatureRsDecoder.decode("T:1.0 @:-5"))
            assertNull(TemperatureRsDecoder.decode("T:1.0 @:1.5"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["T:12.", "T:.", "T:+", "T:1.0 /", "T:1.0 /x"])
        fun `an unfinished number is not a reading`(line: String) {
            assertNull(TemperatureRsDecoder.decode(line), "should not decode: $line")
        }

        @Test
        fun `the field letters fold and the bed power is told from the bed sensor`() {
            // `B@` is a power field and `B:` is a sensor; the two share a letter and are told apart
            // by what follows it.
            val report = TemperatureRsDecoder.decode("t:210.00 b@:80 b:60.00 /55.00")!!
            assertEquals(dec("210.00"), report.hotend?.current)
            assertEquals(dec("60.00"), report.bed?.current)
            assertEquals(dec("55.00"), report.bed?.target)
            assertEquals(80, report.bed?.power)
        }

        @Test
        fun `ok has to be the whole word`() {
            // `ok` is a prefix only when what follows it is not alphanumeric - otherwise `okay` and
            // `ok0` would be read as an acknowledged report of something.
            assertNull(TemperatureRsDecoder.decode("okay T:1.0"))
            assertNull(TemperatureRsDecoder.decode("ok0 T:1.0"))
            assertEquals(true, TemperatureRsDecoder.decode("ok T:1.0")?.ok)
            assertEquals(true, TemperatureRsDecoder.decode("ok\tT:1.0")?.ok)
        }

        @Test
        fun `a repeated power field is malformed too`() {
            assertNull(TemperatureRsDecoder.decode("T:1.0 @:1 @:2"))
        }
    }

    @Nested
    inner class Position {

        @Test
        fun `M114's answer decodes into position and stepper counts`() {
            val report = PositionRs.decode("X:0.00 Y:0.00 Z:0.00 E:0.00 Count X:0 Y:0 Z:0")!!
            assertEquals(4, report.axes.size)
            assertEquals(dec("0.00"), report.axes['X'])
            assertEquals(3, report.counts.size)
            assertEquals(0, report.counts['Z'])
        }

        @Test
        fun `a real position with counts that disagree decodes both halves`() {
            val report = PositionRs.decode("X:10.50 Y:-3.25 Z:0.30 E:120.40 Count X:840 Y:-260 Z:120")!!
            assertEquals(dec("-3.25"), report.axes['Y'])
            assertEquals(-260, report.counts['Y'])
        }

        @Test
        fun `extra axes decode`() {
            val report = PositionRs.decode("X:0.00 Y:0.00 Z:0.00 I:1.00 J:2.00 E:0.00")!!
            assertEquals(dec("1.00"), report.axes['I'])
            assertTrue(report.counts.isEmpty())
        }

        @Test
        fun `it round-trips`() {
            val line = "X:0.00 Y:0.00 Z:0.00 E:0.00 Count X:0 Y:0 Z:0"
            assertEquals(line, PositionRs.decode(line)!!.encode())
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "T:93.2 B:22.9", "ok T:210.00 /210.00", "Count X:0 Y:0",
                "X:0.00 Y:0.00 nonsense", "echo:X:1", "", "   ",
            ]
        )
        fun `a line that is not a position report decodes to absence`(line: String) {
            assertNull(PositionRs.decode(line), "should not decode: $line")
        }

        /**
         * Characterisation, written while the field was still a regex.
         *
         * `([XYZIJKUVWEABC]):[ \t]*([-+]?(?>[0-9]*\.)?[0-9]+)` is the one pattern in this module
         * **without** `CASE_INSENSITIVE`, and `Count` was matched with a case-sensitive
         * `startsWith`. Both matter: a position report is uppercase on every firmware that writes
         * one, and folding here would start claiming lines that merely look like fields.
         */
        @Test
        fun `axis letters and the Count marker are uppercase`() {
            assertNull(PositionRs.decode("x:0.00 y:0.00"))
            assertNull(PositionRs.decode("X:0.00 count X:0"))
        }

        @Test
        fun `a value may be signed, and may lead with the decimal point`() {
            // spec 3.1's number, as the pattern spelled it: an optional sign, optional digits
            // before the point, and at least one digit somewhere.
            assertEquals(dec("+1.5"), PositionRs.decode("X:+1.5")?.axes?.get('X'))
            assertEquals(dec("-1.5"), PositionRs.decode("X:-1.5")?.axes?.get('X'))
            assertEquals(dec(".5"), PositionRs.decode("X:.5")?.axes?.get('X'))
            assertEquals(dec("5"), PositionRs.decode("X: 5")?.axes?.get('X'))
        }

        @ParameterizedTest
        @ValueSource(strings = ["X:12.", "X:.", "X:+", "X:", "X 1.0", "X:1.2.3"])
        fun `a value that is not a number decodes to absence`(line: String) {
            assertNull(PositionRs.decode(line), "should not decode: $line")
        }

        @Test
        fun `a report must name X, and may not name an axis twice`() {
            // X is what tells a position report from any other colon-separated line.
            assertNull(PositionRs.decode("Y:1.0 Z:2.0"))
            assertNull(PositionRs.decode("X:1.0 X:2.0"))
            assertNull(PositionRs.decode("X:1.0 Count X:0 X:1"))
        }
    }

    @Nested
    inner class Endstops {

        @Test
        fun `the M119 block decodes one line at a time`() {
            assertEquals(EndstopReportHeader, EndstopRsDecoder.decode("Reporting endstop status"))
            assertEquals(EndstopStateRs("x_min", false), EndstopRsDecoder.decode("x_min: open"))
            assertEquals(EndstopStateRs("y_min", true), EndstopRsDecoder.decode("y_min: TRIGGERED"))
            assertEquals(EndstopStateRs("z_probe", false), EndstopRsDecoder.decode("z_probe: open"))
        }

        @Test
        fun `both line kinds are one family a host can match in one place`() {
            // The reason EndstopRs exists. One PrinterState arm is told about the whole M119 report
            // without enumerating the header and the state line separately.
            for (line in listOf("Reporting endstop status", "x_min: open")) {
                assertTrue(MarlinRsDecoder.decode(line) is EndstopRs<*>) { "not an EndstopRs: $line" }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["x_min", "x_max", "x2_min", "y2_max", "z3_min", "z_probe", "probe_en", "filament"])
        fun `every endstop name Marlin writes decodes`(name: String) {
            assertEquals(EndstopStateRs(name, false), EndstopStateRs.decode("$name: open"))
        }

        @Test
        fun `both states round-trip`() {
            for (state in listOf(EndstopStateRs("z_min", true), EndstopStateRs("z_min", false))) {
                assertEquals(state, EndstopStateRs.decode(state.encode()))
            }
        }

        /**
         * Characterisation, written while the name was still an alternation in a regex.
         *
         * `([a-z][a-z0-9]?_(?>min|max)|z_probe|probe_en|filament)` under `CASE_INSENSITIVE` decides
         * four things nothing pinned: the axis may carry **one** extra character, that character may
         * be a letter as well as a digit, the whole line folds, and the blanks are allowed after the
         * colon and nowhere else.
         */
        @Test
        fun `an axis name carries at most one character before the suffix`() {
            assertEquals(EndstopStateRs("x2_min", false), EndstopStateRs.decode("x2_min: open"))
            // A letter in that position is accepted too - the rule is "one character", not "a digit".
            assertEquals(EndstopStateRs("xy_min", false), EndstopStateRs.decode("xy_min: open"))
            // Two is not.
            assertNull(EndstopStateRs.decode("x22_min: open"))
        }

        @Test
        fun `the line folds, and the name keeps the case Marlin wrote`() {
            assertEquals(EndstopStateRs("X_MIN", true), EndstopStateRs.decode("X_MIN: TRIGGERED"))
            assertEquals(EndstopStateRs("x_min", true), EndstopStateRs.decode("x_min: triggered"))
            assertEquals(EndstopStateRs("x_min", false), EndstopStateRs.decode("x_min: OPEN"))
        }

        @Test
        fun `a blank is allowed after the colon and nowhere else`() {
            assertEquals(EndstopStateRs("x_min", false), EndstopStateRs.decode("x_min:open"))
            assertEquals(EndstopStateRs("x_min", false), EndstopStateRs.decode("x_min:\t open"))
            assertNull(EndstopStateRs.decode("x_min : open"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["filamentX: open", "z_probe: open extra", "_min: open", "x_mid: open"])
        fun `a name Marlin does not write decodes to absence`(line: String) {
            assertNull(EndstopStateRs.decode(line), "should not decode: $line")
        }

        // `<word>: <word>` is far too common a shape on this wire to claim loosely.
        @ParameterizedTest
        @ValueSource(strings = ["busy: processing", "Cap:EEPROM:1", "x_min: maybe", "nonsense: open"])
        fun `a line that is not an endstop state decodes to absence`(line: String) {
            assertNull(EndstopStateRs.decode(line), "should not decode: $line")
        }
    }

    @Nested
    inner class SdStatus {

        @Test
        fun `M27 C names the file the card is positioned on`() {
            // Captured from MarlinSim with an empty card: the firmware writes the words
            // "(no file)", and absence is modelled as null rather than that sentinel text.
            assertEquals(SdCurrentFile(null), SdStatusRsDecoder.decode("Current file: (no file)"))
            assertEquals(SdCurrentFile("jingle.gco"), SdStatusRsDecoder.decode("Current file: jingle.gco"))
            assertEquals("Current file: (no file)", SdCurrentFile(null).encode())
            assertEquals("Current file: jingle.gco", SdCurrentFile("jingle.gco").encode())
            assertNull(SdStatusRsDecoder.decode("Current file:"))
        }

        @Test
        fun `the name comes back in the card's own case and the decoder leaves it alone`() {
            // SdCurrentFileProbe, MarlinSim bugfix-2.1.x, 2026-12-10: the file was written with
            // `M28 cur.gco` and selected with `M23 cur.gco`, and `M27 C` answered `CUR.GCO`. The
            // upper case is the card's 8.3 name, which is what a host matches against - a decoder
            // that folded it would break that match.
            assertEquals(SdCurrentFile("CUR.GCO"), SdStatusRsDecoder.decode("Current file: CUR.GCO"))
            assertEquals("CUR.GCO", SdCurrentFile.decode("Current file: CUR.GCO")!!.file)
        }

        @Test
        fun `the named half round-trips byte for byte`() {
            val named = SdCurrentFile("CUR.GCO")
            assertEquals("Current file: CUR.GCO", named.encode())
            assertEquals(named, SdStatusRsDecoder.decode(named.encode()))
        }

        @Test
        fun `M27's two answers decode`() {
            assertEquals(SdPrinting(1234, 56789), SdStatusRsDecoder.decode("SD printing byte 1234/56789"))
            assertEquals(SdNotPrinting, SdStatusRsDecoder.decode("Not SD printing"))
        }

        @Test
        fun `a file larger than Int decodes`() {
            assertEquals(SdPrinting(3_000_000_000L, 4_000_000_000L),
                SdPrinting.decode("SD printing byte 3000000000/4000000000"))
        }

        @Test
        fun `both round-trip`() {
            for (status in listOf(SdPrinting(1234, 56789), SdNotPrinting)) {
                assertEquals(status, SdStatusRsDecoder.decode(status.encode()))
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["SD printing byte 1234", "SD printing byte a/b", "Not SD", "", "   "])
        fun `a malformed SD status decodes to absence`(line: String) {
            assertNull(SdStatusRsDecoder.decode(line), "should not decode: $line")
        }
    }

    @Nested
    inner class FirmwareAndCapabilities {

        private val m115 = "FIRMWARE_NAME:Marlin 2.1.2 SOURCE_CODE_URL:github.com/MarlinFirmware/Marlin " +
            "PROTOCOL_VERSION:1.0 MACHINE_TYPE:3D Printer EXTRUDER_COUNT:1 " +
            "UUID:cede2a2f-41a2-4748-9b12-c55c62f367ff"

        @Test
        fun `M115's first line decodes, values with spaces intact`() {
            val info = FirmwareInfoRs.decode(m115)!!
            assertEquals("Marlin 2.1.2", info.firmwareName())
            // The value runs to the next KEY:, so a machine type with a space survives.
            assertEquals("3D Printer", info.machineType())
            assertEquals("1.0", info.protocolVersion())
            assertEquals(1, info.extruderCount())
            assertEquals(UUID.fromString("cede2a2f-41a2-4748-9b12-c55c62f367ff"), info.uuid())
        }

        @Test
        fun `a missing or unreadable field reads as absent, not as a throw`() {
            val info = FirmwareInfoRs.decode("FIRMWARE_NAME:Marlin UUID:not-a-uuid")!!
            assertNull(info.uuid())
            assertNull(info.machineType())
            assertEquals(0, info.extruderCount())
        }

        @Test
        fun `it round-trips`() {
            assertEquals(m115, FirmwareInfoRs.decode(m115)!!.encode())
        }

        @ParameterizedTest
        @ValueSource(strings = ["Cap:EEPROM:1", "Cap:AUTOREPORT_TEMP:1", "Cap:AUTOREPORT_POS:1", "Cap: SDCARD:1"])
        fun `a capability line decodes as enabled`(line: String) {
            assertEquals(true, CapabilityRs.decode(line)?.enabled)
        }

        @Test
        fun `a disabled capability and the true-false spelling both decode`() {
            assertEquals(CapabilityRs("EEPROM", false), CapabilityRs.decode("Cap:EEPROM:0"))
            assertEquals(CapabilityRs("EEPROM", true), CapabilityRs.decode("Cap:EEPROM:true"))
        }

        @Test
        fun `a capability this code has never heard of still decodes`() {
            assertEquals(CapabilityRs("SOMETHING_NEW", true), CapabilityRs.decode("Cap:SOMETHING_NEW:1"))
        }

        /**
         * Characterisation of the key scan, written while it was still a regex.
         *
         * `([A-Z][A-Z_0-9]*):` is **uppercase only**, and the `FIRMWARE_NAME:` anchor was matched
         * case-sensitively while the rest of this module folds. Both are load-bearing: it is what
         * keeps a lowercase word inside a value - `MACHINE_TYPE:3D Printer rev:2` - from being read
         * as the start of the next field.
         */
        @Test
        fun `keys are uppercase, so a lowercase word is part of a value`() {
            assertNull(FirmwareInfoRs.decode("firmware_name:Marlin"))

            val info = FirmwareInfoRs.decode("FIRMWARE_NAME:Marlin machine_type:X")!!
            assertEquals("Marlin machine_type:X", info.firmwareName())
            assertNull(info.machineType())
        }

        @Test
        fun `a key carries digits and underscores after its first letter`() {
            val info = FirmwareInfoRs.decode("FIRMWARE_NAME:M EXTRUDER_COUNT:2 CAP_2:ok")!!
            assertEquals(2, info.extruderCount())
            assertEquals("ok", info.keyValues["CAP_2"])
        }

        @Test
        fun `a colon inside a value does not end it`() {
            val info = FirmwareInfoRs.decode(
                "FIRMWARE_NAME:M SOURCE_CODE_URL:github.com/x:y PROTOCOL_VERSION:1.0"
            )!!
            assertEquals("github.com/x:y", info.srcCodeUrl())
            assertEquals("1.0", info.protocolVersion())
        }

        @ParameterizedTest
        @ValueSource(strings = ["Cap:EEPROM", "Cap::1", "PROTOCOL_VERSION:1.0", "echo:Cap:EEPROM:1"])
        fun `a line that is not one of these decodes to absence`(line: String) {
            assertNull(CapabilityRs.decode(line), "should not decode as cap: $line")
            assertNull(FirmwareInfoRs.decode(line), "should not decode as firmware info: $line")
        }

        /**
         * Characterisation, written while the pattern was still a regex.
         *
         * `Pattern.CASE_INSENSITIVE` folded the `Cap:` prefix and the `true`/`false` words as well
         * as the name, and the blanks were allowed in exactly two places. None of that was pinned,
         * so a hand-written scan could have tightened or loosened any of it without a failure.
         */
        @Test
        fun `the prefix and the boolean words fold, and the name keeps its case`() {
            assertEquals(CapabilityRs("eeprom", true), CapabilityRs.decode("cap:eeprom:1"))
            assertEquals(CapabilityRs("EEPROM", true), CapabilityRs.decode("CAP:EEPROM:TRUE"))
            assertEquals(CapabilityRs("EEPROM", false), CapabilityRs.decode("Cap:EEPROM:False"))
        }

        @Test
        fun `blanks are allowed after each colon and nowhere else`() {
            assertEquals(CapabilityRs("SDCARD", true), CapabilityRs.decode("Cap: SDCARD:1"))
            assertEquals(CapabilityRs("SDCARD", true), CapabilityRs.decode("Cap:SDCARD:\t1"))
            assertEquals(CapabilityRs("SDCARD", true), CapabilityRs.decode("  Cap: SDCARD: 1  "))

            // Not before a colon: the name runs up to it.
            assertNull(CapabilityRs.decode("Cap:SDCARD :1"))
        }

        @ParameterizedTest
        @ValueSource(strings = ["Cap:1X:1", "Cap:X:1.5", "Cap:X:1 extra", "Cap:X:yes", "Cap:X:"])
        fun `a capability line the firmware would not write decodes to absence`(line: String) {
            assertNull(CapabilityRs.decode(line), "should not decode as cap: $line")
        }

        @Test
        fun `a flag too wide for an Int reads as disabled rather than throwing`() {
            // spec 9: malformed input off the wire is a value, not a crash. `toIntOrNull` answers
            // null and the flag falls to 0 - which is "not enabled", the safe reading of a number
            // nobody can interpret.
            assertEquals(CapabilityRs("X", false), CapabilityRs.decode("Cap:X:99999999999"))
        }
    }

    @Nested
    inner class Echo {

        @Test
        fun `an echo line decodes to its text`() {
            assertEquals(EchoMessage("Print time: 0s"), EchoRsDecoder.decode("echo:Print time: 0s"))
            assertEquals(EchoMessage("Settings Stored (632 bytes; crc 8907)"),
                EchoRsDecoder.decode("echo:Settings Stored (632 bytes; crc 8907)"))
        }

        @Test
        fun `an unknown command is split out from ordinary echo`() {
            assertEquals(UnknownCommand("M9999"), EchoRsDecoder.decode("echo:Unknown command: \"M9999\""))
            // The two partition the prefix, so nothing is claimed by both.
            assertNull(EchoMessage.decode("echo:Unknown command: \"M9999\""))
            assertNull(UnknownCommand.decode("echo:Print time: 0s"))
        }

        /**
         * Characterisation of the unknown-command line, written while it was still a regex.
         *
         * `^echo:[ \t]*Unknown command:[ \t]*"(.*)"[ \t]*$` under `CASE_INSENSITIVE` decides three
         * things nothing pinned: the whole line folds, blanks are allowed after each colon, and
         * `(.*)` is **greedy**, so a command containing quotes keeps them rather than ending at the
         * first one.
         */
        @Test
        fun `the unknown-command line folds and tolerates blanks after each colon`() {
            assertEquals(UnknownCommand("M1"), UnknownCommand.decode("ECHO:UNKNOWN COMMAND: \"M1\""))
            assertEquals(UnknownCommand("M1"), UnknownCommand.decode("echo:  Unknown command:  \"M1\"  "))
            assertEquals(UnknownCommand("M1"), UnknownCommand.decode("echo:Unknown command:\"M1\""))
        }

        @Test
        fun `the quoted command runs to the last quote, not the first`() {
            // `(.*)` is greedy. A firmware quoting something that itself contains quotes keeps
            // them, which is the right reading: the host wants the text the firmware rejected.
            assertEquals(
                UnknownCommand("a\" \"b"),
                UnknownCommand.decode("echo:Unknown command: \"a\" \"b\""),
            )
            assertEquals(UnknownCommand(""), UnknownCommand.decode("echo:Unknown command: \"\""))
        }

        @ParameterizedTest
        @ValueSource(strings = [
            "echo:Unknown command: M1",
            "echo:Unknown command: \"M1\" x",
            "echo:Unknown command:",
            "echo:\"M1\"",
            "Unknown command: \"M1\"",
        ])
        fun `an unknown-command line that is malformed decodes to absence`(line: String) {
            assertNull(UnknownCommand.decode(line), "should not decode: $line")
        }

        @Test
        fun `Marlin's busy keepalive is split out from ordinary echo`() {
            // Captured from MarlinSim while homing: host_keepalive() goes out through
            // SERIAL_ECHO_MSG, so the notice arrives with the echo prefix and the canonical
            // BusyRs - which reads the bare `busy: processing` the RepRap protocol describes -
            // never fires. It used to land as undifferentiated EchoMessage text.
            assertEquals(BusyNotice("processing"), EchoRsDecoder.decode("echo:busy: processing"))
            assertEquals(BusyNotice("paused for user"), EchoRsDecoder.decode("echo:busy: paused for user"))
            // Three-way partition: nothing is claimed by two.
            assertNull(EchoMessage.decode("echo:busy: processing"))
            assertNull(UnknownCommand.decode("echo:busy: processing"))
            assertNull(BusyNotice.decode("echo:Print time: 0s"))
        }

        @Test
        fun `the canonical variant is left alone and still reads the bare line`() {
            // The two spellings stay apart: this one is the protocol's and other firmwares send it.
            assertEquals(SimpleBusyRs("processing"), SimpleBusyRs.decode("busy: processing"))
            assertNull(BusyNotice.decode("busy: processing"))
            assertNull(SimpleBusyRs.decode("echo:busy: processing"))
        }

        @Test
        fun `both spellings are one type to a host that only wants to know it is busy`() {
            // The point of the BusyRs interface: a host asks "busy, and why?" without knowing
            // which firmware it is talking to, or which channel carried the notice.
            val bare: GRs<*>? = BaseRsDecoder.decode("busy: processing")
            val marlin: GRs<*>? = MarlinRsDecoder.decode("echo:busy: processing")

            for (busy in listOf(bare, marlin)) {
                assertTrue(busy is BusyRs<*>) { "not a BusyRs: $busy" }
                assertEquals(BusyRs.PROCESSING, (busy as BusyRs<*>).reason)
            }

            // Marlin's is an echo line as well - the two views are of one value, not two.
            assertTrue(marlin is EchoRs<*>) { "not an EchoRs: $marlin" }
            assertEquals(BusyNotice(BusyRs.PROCESSING), marlin)
            assertEquals(SimpleBusyRs(BusyRs.PROCESSING), bare)
        }

        @Test
        fun `each variant round-trips to its own spelling, not the other's`() {
            assertEquals("busy: processing", SimpleBusyRs("processing").encode())
            assertEquals("echo:busy: processing", BusyNotice("processing").encode())
        }

        @ParameterizedTest
        @ValueSource(strings = ["echo:busy", "echo:busy:", "echo:busy:   ", "echo:busybody"])
        fun `a busy echo without a reason stays ordinary prose`(line: String) {
            assertNull(BusyNotice.decode(line), "should not decode: $line")
            assertNotNull(EchoRsDecoder.decode(line))
        }

        @Test
        fun `M111's debug level decodes, flags and all`() {
            // Captured from MarlinSim: S0, S8, S38 and S247 in that order.
            assertEquals(DebugLevelRs(emptySet()), EchoRsDecoder.decode("echo:DEBUG:off"))
            assertEquals(DebugLevelRs(setOf("DRYRUN")), EchoRsDecoder.decode("echo:DEBUG:DRYRUN"))
            assertEquals(DebugLevelRs(setOf("INFO", "ERRORS")),
                EchoRsDecoder.decode("echo:DEBUG:INFO,ERRORS"))
            assertEquals(
                DebugLevelRs(setOf("ECHO", "INFO", "ERRORS", "COMMUNICATION")),
                EchoRsDecoder.decode("echo:DEBUG:ECHO,INFO,ERRORS,COMMUNICATION")
            )
        }

        @Test
        fun `no debug flags is off, and round-trips as off`() {
            // `echo:DEBUG:` with nothing after it is not a report; `off` is how the firmware
            // spells no flags, and an empty set has to encode back to that word.
            assertEquals("echo:DEBUG:off", DebugLevelRs(emptySet()).encode())
            assertNull(DebugLevelRs.decode("echo:DEBUG:"))
            assertNull(DebugLevelRs.decode("echo:DEBUG:   "))
        }

        @Test
        fun `M302's cold extrusion report decodes both states and the threshold`() {
            // Captured from MarlinSim after M302 P0, M302 P1 and M302 S0.
            assertEquals(ColdExtrusionRs(false, 170),
                EchoRsDecoder.decode("echo:Cold extrudes are disabled (min temp 170C)"))
            assertEquals(ColdExtrusionRs(true, 170),
                EchoRsDecoder.decode("echo:Cold extrudes are enabled (min temp 170C)"))
            assertEquals(ColdExtrusionRs(true, 0),
                EchoRsDecoder.decode("echo:Cold extrudes are enabled (min temp 0C)"))
        }

        @Test
        fun `a refused cold extrude is its own notice`() {
            // The command was acknowledged with an ok and then did nothing - an echo a host must
            // not treat as prose, for the same reason as UnknownCommand.
            //
            // Note the blank after the colon, which the M302 report does not have: the two
            // messages reach the line through different calls in the firmware. The first live
            // sweep read this as prose because the decoder did not cross it.
            assertEquals(ColdExtrusionPrevented, EchoRsDecoder.decode("echo: cold extrusion prevented"))
            assertEquals(ColdExtrusionPrevented, EchoRsDecoder.decode("echo:cold extrusion prevented"))
            assertNull(EchoMessage.decode("echo: cold extrusion prevented"))
        }

        @Test
        fun `a command naming a tool the machine lacks is its own notice`() {
            // Captured from MarlinSim: M104 T5 S100 and M104 T1 S205 on a one-extruder machine.
            assertEquals(InvalidExtruder("M104", 5), EchoRsDecoder.decode("echo:M104 Invalid extruder 5"))
            assertEquals(InvalidExtruder("M104", 1), EchoRsDecoder.decode("echo:M104 Invalid extruder 1"))
            assertEquals("echo:M104 Invalid extruder 5", InvalidExtruder("M104", 5).encode())
            assertNull(EchoMessage.decode("echo:M104 Invalid extruder 5"))
        }

        @ParameterizedTest
        @ValueSource(strings = [
            "echo: Invalid extruder 5",
            "echo:M104 Invalid extruder",
            "echo:M104 Invalid extruder x",
            "echo:M104 Invalid extruder 5 maybe",
        ])
        fun `an invalid-extruder line that is malformed decodes to absence`(line: String) {
            assertNull(InvalidExtruder.decode(line), "should not decode: $line")
        }

        @ParameterizedTest
        @ValueSource(strings = [
            "echo:Cold extrudes are enabled",
            "echo:Cold extrudes are sideways (min temp 170C)",
            "echo:Cold extrudes are enabled (min temp C)",
            "echo:Cold extrudes are enabled (min temp 170C) and then some",
        ])
        fun `a cold extrusion line that is not the report decodes to absence`(line: String) {
            assertNull(ColdExtrusionRs.decode(line), "should not decode: $line")
        }

        @Test
        fun `the switch into binary mode is its own notice`() {
            // #122. Captured off MarlinSim on 2026-11-16: `M28 B1` answers this line and then an
            // `ok`, so the echo is the only place the firmware says the mode has actually changed.
            // Undifferentiated prose until now, which left a host string-matching in its transport.
            assertEquals(BinaryModeSwitched, BinaryModeSwitched.decode("echo:Switching to Binary Protocol"))
            assertEquals(BinaryModeSwitched, EchoRsDecoder.decode("echo:Switching to Binary Protocol"))
            assertNull(EchoMessage.decode("echo:Switching to Binary Protocol"))
        }

        @Test
        fun `the registry answers the binary-mode notice with its own type, not prose`() {
            // The assertion the type exists for: EchoMessage is greedy over the prefix, so a
            // registry that reached it first would be green and useless.
            assertEquals(BinaryModeSwitched, MarlinRsDecoder.decode("echo:Switching to Binary Protocol"))
            assertEquals("echo:Switching to Binary Protocol", BinaryModeSwitched.encode())
            assertEquals(BinaryModeSwitched, MarlinRsDecoder.decode(BinaryModeSwitched.encode()))
        }

        @ParameterizedTest
        @ValueSource(strings = [
            "echo:Switching to ASCII Protocol",
            "Switching to Binary Protocol",
            "echo:Switching to Binary Protocol and back",
            "echo:",
            "",
        ])
        fun `a line that is not the binary-mode notice decodes to absence`(line: String) {
            assertNull(BinaryModeSwitched.decode(line), "should not decode: $line")
        }

        @Test
        fun `the echo specialisations still partition the prefix`() {
            val claimed = listOf(
                "echo:Unknown command: \"M9999\"",
                "echo:M104 Invalid extruder 5",
                "echo: cold extrusion prevented",
                "echo:busy: processing",
                "echo:DEBUG:INFO,ERRORS",
                "echo:Cold extrudes are enabled (min temp 170C)",
                "echo:cold extrusion prevented",
                "echo:Switching to Binary Protocol",
            )
            for (line in claimed) {
                assertNull(EchoMessage.decode(line)) { "EchoMessage should not claim: $line" }
                assertNotNull(EchoRsDecoder.decode(line)) { "nothing claimed: $line" }
            }
            // and ordinary prose is still ordinary prose
            assertEquals(EchoMessage("Print time: 0s"), EchoRsDecoder.decode("echo:Print time: 0s"))
        }

        @Test
        fun `all of them round-trip`() {
            for (echo in listOf(EchoMessage("Print time: 0s"), UnknownCommand("M9999"),
                                BusyNotice("processing"), DebugLevelRs(emptySet()),
                                DebugLevelRs(setOf("INFO", "ERRORS")), ColdExtrusionRs(true, 170),
                                ColdExtrusionRs(false, 0), ColdExtrusionPrevented,
                                InvalidExtruder("M104", 5), BinaryModeSwitched)) {
                assertEquals(echo, EchoRsDecoder.decode(echo.encode()))
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["busy: processing", "// comment", "ok", ""])
        fun `a line without the prefix decodes to absence`(line: String) {
            assertNull(EchoRsDecoder.decode(line), "should not decode: $line")
        }
    }

    @Nested
    inner class PidTune {

        /**
         * `M303 E0 C3 S200` off MarlinSim `Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)`,
         * `localhost:8099`, 2026-11-30 - 58,839 ms, three cycles. Every literal below is a line that
         * really arrived; `PidAutotuneProbe`'s javadoc holds the capture with its offsets.
         */
        private val gluedFirst =
            " bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3"

        private val gluedSecond =
            " bias: 22 d: 22 min: 199.63 max: 200.56//action:notification PID Cycles 2/3"

        private val lastCycle = " bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08"

        private val finished = "PID Autotune finished! Put the last Kp, Ki and Kd constants " +
            "from below into Configuration.h"

        @Test
        fun `every line of the measured C3 run decodes to its own type`() {
            assertEquals(PidTuneStarted, MarlinRsDecoder.decode("PID Autotune start"))
            assertEquals(
                PidTuneCycle(23, 23, dec("199.69"), dec("209.37"), cycle = 1, of = 3),
                MarlinRsDecoder.decode(gluedFirst),
            )
            assertEquals(
                PidTuneCycle(22, 22, dec("199.63"), dec("200.56"), cycle = 2, of = 3),
                MarlinRsDecoder.decode(gluedSecond),
            )
            assertEquals(
                PidTuneCycle(22, 22, dec("199.55"), dec("200.56"), dec("55.46"), dec("6.08")),
                MarlinRsDecoder.decode(lastCycle),
            )
            assertEquals(
                PidTuneResult(dec("33.28"), dec("10.95"), dec("25.29")),
                MarlinRsDecoder.decode(" Kp: 33.28 Ki: 10.95 Kd: 25.29"),
            )
            assertEquals(
                PidTuneFinished("Put the last Kp, Ki and Kd constants from below into Configuration.h"),
                MarlinRsDecoder.decode(finished),
            )
        }

        @Test
        fun `the glued action tail does not corrupt the maximum`() {
            // Trap 1. The notification is glued on with no newline, so `max` ends at the `/` of
            // `//` - a decoder reading to the end of the line gets `209.37//action:notification`.
            val first = PidTuneCycle.decode(gluedFirst)!!
            assertEquals(dec("209.37"), first.max)
            assertEquals(1, first.cycle)
            assertEquals(3, first.of)

            val second = PidTuneCycle.decode(gluedSecond)!!
            assertEquals(dec("200.56"), second.max)
            assertEquals(2, second.cycle)
            assertEquals(3, second.of)

            // And the glued line is not an action line to anyone else: ActionRs needs the `//` at
            // the front, which is why cycles 1 and 2 produce no ActionRs on this wire at all.
            assertNull(BaseRsDecoder.decode(gluedFirst))
        }

        @Test
        fun `the unglued cycle carries Ku and Tu and no cycle number`() {
            val cycle = PidTuneCycle.decode(lastCycle)!!
            assertEquals(dec("55.46"), cycle.ku)
            assertEquals(dec("6.08"), cycle.tu)
            assertNull(cycle.cycle)
            assertNull(cycle.of)

            // The glued form is the other way round.
            assertNull(PidTuneCycle.decode(gluedFirst)!!.ku)
            assertNull(PidTuneCycle.decode(gluedFirst)!!.tu)
        }

        @Test
        fun `a C10 run reports Ku, Tu and the constants from cycle 3 onward`() {
            // Measured: the Ku/Tu form is not the last cycle's privilege. 95,740 ms, cycle 3 of 10.
            assertEquals(
                PidTuneCycle(22, 22, dec("199.80"), dec("200.56"), dec("74.26"), dec("6.40")),
                MarlinRsDecoder.decode(" bias: 22 d: 22 min: 199.80 max: 200.56 Ku: 74.26 Tu: 6.40"),
            )
            assertEquals(
                PidTuneResult(dec("44.56"), dec("13.92"), dec("35.64")),
                MarlinRsDecoder.decode(" Kp: 44.56 Ki: 13.92 Kd: 35.64"),
            )
        }

        @Test
        fun `all three measured failures keep their reason verbatim`() {
            // Trap 3: `timeout` is lower case where the other two are capitalised, and the
            // //action: twin of the same failure says `Timeout.` - which is why the reason is a
            // string and not an enum.
            assertEquals(
                PidTuneFailed("Bad heater id"),
                MarlinRsDecoder.decode("PID Autotune failed! Bad heater id"),
            )
            assertEquals(
                PidTuneFailed("Temperature too high"),
                MarlinRsDecoder.decode("PID Autotune failed! Temperature too high"),
            )
            assertEquals(
                PidTuneFailed("timeout"),
                MarlinRsDecoder.decode("PID Autotune failed! timeout"),
            )
        }

        @Test
        fun `the completion notice keeps from below, which is not what Marlin's source says`() {
            // Trap 2. Marlin writes "from above"; this build writes "from below" and the constants
            // really are below it. Verbatim, so the wording survives.
            val message = PidTuneFinished.decode(finished)!!.message
            assertTrue(message.contains("from below")) { "lost the measured wording: $message" }
            assertEquals(finished, PidTuneFinished.decode(finished)!!.encode())
        }

        @Test
        fun `every type round-trips`() {
            val values = listOf(
                PidTuneStarted,
                PidTuneCycle(23, 23, dec("199.69"), dec("209.37"), cycle = 1, of = 3),
                PidTuneCycle(22, 22, dec("199.55"), dec("200.56"), dec("55.46"), dec("6.08")),
                PidTuneCycle(22, 22, dec("199.55"), dec("200.56")),
                PidTuneResult(dec("33.28"), dec("10.95"), dec("25.29")),
                PidTuneFinished("Put the last Kp, Ki and Kd constants from below into Configuration.h"),
                PidTuneFailed("Bad heater id"),
                PidTuneFailed("timeout"),
            )
            for (value in values) {
                assertEquals(value, MarlinRsDecoder.decode(value.encode())) {
                    "round trip failed for " + value.encode()
                }
            }
        }

        @Test
        fun `encode writes the bytes the firmware wrote`() {
            assertEquals(gluedFirst,
                PidTuneCycle(23, 23, dec("199.69"), dec("209.37"), cycle = 1, of = 3).encode())
            assertEquals(lastCycle,
                PidTuneCycle(22, 22, dec("199.55"), dec("200.56"), dec("55.46"), dec("6.08")).encode())
            assertEquals(" Kp: 33.28 Ki: 10.95 Kd: 25.29",
                PidTuneResult(dec("33.28"), dec("10.95"), dec("25.29")).encode())
            assertEquals("PID Autotune start", PidTuneStarted.encode())
            assertEquals("PID Autotune failed! timeout", PidTuneFailed("timeout").encode())
        }

        @Test
        fun `the two deliberate non-decodes stay undecoded`() {
            // ` Classic PID` names the tuning rule and has one observed value - Marlin's
            // ` No overshoot` alternative needs a bed or chamber this build has not got (#180).
            // The #define trio repeats the Kp: line verbatim: 33.28 / 10.95 / 25.29 in the C3 run
            // and the same three again at the end of the C10 run.
            for (line in listOf(" Classic PID", "#define DEFAULT_KP 33.28",
                                "#define DEFAULT_KI 10.95", "#define DEFAULT_KD 25.29")) {
                assertNull(PidTuneRsDecoder.decode(line)) { "should not decode: $line" }
                assertNull(MarlinRsDecoder.decode(line)) { "should not decode: $line" }
            }
        }

        @Test
        fun `the autotune's own heater-state line is still a temperature report`() {
            // ` bias:` and ` Kp:` share the leading blank of this line and nothing else. An
            // autotune drives the heater without setting a target, hence /0.00 throughout.
            val line = " T:200.00 /0.00 B:25.00 /0.00 @:0 B@:0"
            assertTrue(MarlinRsDecoder.decode(line) is BareTemperatureRs) {
                "not a temperature report: " + MarlinRsDecoder.decode(line)
            }
            assertNull(PidTuneRsDecoder.decode(line))
        }

        @Test
        fun `the neighbours of an autotune keep their own types`() {
            assertEquals(
                SettingsValue("M301", "M301 P22.20 I1.08 D114.00"),
                MarlinRsDecoder.decode("echo:  M301 P22.20 I1.08 D114.00"),
            )
            assertTrue(MarlinRsDecoder.decode("ok P15 B3") is OkRs<*>) {
                "not an ok: " + MarlinRsDecoder.decode("ok P15 B3")
            }
            assertNull(PidTuneRsDecoder.decode("echo:  M301 P22.20 I1.08 D114.00"))
            assertNull(PidTuneRsDecoder.decode("ok P15 B3"))
        }

        @ParameterizedTest
        @ValueSource(strings = [
            " bias: 23 d: 23 min: 199.69",
            " bias: 23 d: 23 min: 199.69 max: 209.37 Ku: 55.46",
            " bias: 23 d: 23 min: 199.69 max: 209.37 nonsense",
            " bias: 23 d: 23 min: 199.69 max: 209.37//action:notification Heating...",
            " bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1",
            " bias: x d: 23 min: 199.69 max: 209.37",
            " bias: 23 d: 23 min: 199. max: 209.37",
            " Kp: 33.28 Ki: 10.95",
            " Kp: 33.28 Ki: 10.95 Kd: 25.29 extra",
            "PID Autotune",
            "echo:PID Autotune start",
            "",
            "   ",
        ])
        fun `a line this family does not own decodes to absence and never throws`(line: String) {
            assertNull(PidTuneRsDecoder.decode(line), "should not decode: $line")
        }

        @Test
        fun `the leading blank is tolerated on the way in, measured on the way out`() {
            // The three prose lines were measured with no leading blank and the cycle, result and
            // ` Classic PID` lines with one, although Marlin's own language.h gives the whole family
            // a leading space. Both spellings read to the same value; encode writes what arrived.
            assertEquals(PidTuneStarted, PidTuneStarted.decode(" PID Autotune start"))
            assertEquals(PidTuneFailed("timeout"), PidTuneFailed.decode(" PID Autotune failed! timeout"))
            assertEquals(
                PidTuneResult(dec("33.28"), dec("10.95"), dec("25.29")),
                PidTuneResult.decode("Kp: 33.28 Ki: 10.95 Kd: 25.29"),
            )
            assertEquals("PID Autotune start", PidTuneStarted.decode(" PID Autotune start")!!.encode())
        }
    }

    @Nested
    inner class TheWholeSet {

        private val examples: Map<String, GRs<*>> = mapOf(
            "ok T:210.00 /210.00 B:60.00 /60.00 @:127 B@:80" to OkTemperatureRs(
                hotend = HeaterReading(BigDecimal("210.00"), BigDecimal("210.00"), 127),
                bed = HeaterReading(BigDecimal("60.00"), BigDecimal("60.00"), 80),
            ),
            "T:24.31 /0.00 @:0" to BareTemperatureRs(
                hotend = HeaterReading(BigDecimal("24.31"), BigDecimal("0.00"), 0),
            ),
            "X:0.00 Y:0.00 Z:0.00 E:0.00 Count X:0 Y:0 Z:0" to PositionRs(
                mapOf('X' to BigDecimal("0.00"), 'Y' to BigDecimal("0.00"),
                    'Z' to BigDecimal("0.00"), 'E' to BigDecimal("0.00")),
                mapOf('X' to 0, 'Y' to 0, 'Z' to 0),
            ),
            "Reporting endstop status" to EndstopReportHeader,
            "x_min: open" to EndstopStateRs("x_min", false),
            "SD printing byte 1234/56789" to SdPrinting(1234, 56789),
            "Not SD printing" to SdNotPrinting,
            "Begin file list" to SdFileListBegin,
            "End file list" to SdFileListEnd,
            "Cap:EEPROM:1" to CapabilityRs("EEPROM", true),
            "echo:Print time: 0s" to EchoMessage("Print time: 0s"),
            "echo:SD card ok" to SdCardOk,
            "Done saving file." to SdDoneSaving,
            "echo:Unknown command: \"M9999\"" to UnknownCommand("M9999"),
            "echo:Switching to Binary Protocol" to BinaryModeSwitched,
            "ok" to SimpleOkRs,
            "PID Autotune start" to PidTuneStarted,
            " bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3" to
                PidTuneCycle(23, 23, BigDecimal("199.69"), BigDecimal("209.37"), cycle = 1, of = 3),
            " bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08" to PidTuneCycle(
                22, 22, BigDecimal("199.55"), BigDecimal("200.56"),
                BigDecimal("55.46"), BigDecimal("6.08"),
            ),
            " Kp: 33.28 Ki: 10.95 Kd: 25.29" to
                PidTuneResult(BigDecimal("33.28"), BigDecimal("10.95"), BigDecimal("25.29")),
            "PID Autotune finished! Put the last Kp, Ki and Kd constants from below into Configuration.h" to
                PidTuneFinished("Put the last Kp, Ki and Kd constants from below into Configuration.h"),
            "PID Autotune failed! timeout" to PidTuneFailed("timeout"),
            // The unglued half of trap 1: the same notice on a line of its own is an ActionRs, and
            // the glued line above is not claimed by it.
            "//action:notification PID Cycles 3/3" to ActionRs("notification", "PID Cycles 3/3"),
        )

        @Test
        fun `the registry decodes every tier 1 reply and the base protocol below it`() {
            for ((line, expected) in examples) {
                assertEquals(expected, MarlinRsDecoder.decode(line)) { "failed for: $line" }
            }
        }

        @Test
        fun `no line is claimed by two decoders`() {
            for (line in examples.keys) {
                val claimants = MarlinRsDecoder.decoders.filter { it.match(line) }
                assertEquals(1, claimants.size) { "${claimants.size} decoders claim: $line" }
            }
        }

        @Test
        fun `every reply survives encode then decode through the registry`() {
            for (expected in examples.values) {
                assertEquals(expected, MarlinRsDecoder.decode(expected.encode())) {
                    "round trip failed for " + expected.encode()
                }
            }
        }

        // Tiers 2 to 4 are not implemented, so these are absence rather than a wrong answer.
        // `PID Autotune start` used to be on this list and is a PidTuneStarted now; the two lines
        // of an autotune that are still absent are here on purpose, not by omission - see
        // `PidTuneRs`' doc for the numbers that prove the #define trio is a duplicate.
        @ParameterizedTest
        @ValueSource(
            strings = [
                " Classic PID", "#define DEFAULT_KP 33.28", "Bilinear Leveling Grid:",
                "Marlin 2.1.2", "  Free Memory: 2048  PlannerBufferBytes: 1232", "", "   ",
            ]
        )
        fun `a reply outside tier 1 decodes to absence and never throws`(line: String) {
            assertNull(MarlinRsDecoder.decode(line), "should not decode: $line")
        }
    }
}
