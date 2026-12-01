package org.qw3rtrun.p3d.g.marlin.event

import java.math.BigDecimal
import org.qw3rtrun.p3d.g.protocol.GEventRs
import org.qw3rtrun.p3d.g.protocol.GRsDecoder
import org.qw3rtrun.p3d.g.protocol.blanksEnd
import org.qw3rtrun.p3d.g.protocol.digitsEnd
import org.qw3rtrun.p3d.g.protocol.edgeStart
import org.qw3rtrun.p3d.g.protocol.equalsAscii
import org.qw3rtrun.p3d.g.protocol.numberEnd
import org.qw3rtrun.p3d.g.protocol.startsWithAscii

/**
 * `M303`'s PID-autotune reply family: the run starting, one line per tuning cycle, the constants it
 * arrived at, the completion notice, and every way it can be refused. One interface over the whole
 * family, as [SettingsRs] does it, so a caller matching `PidTuneRs<*>` is told about a whole autotune
 * in one subscription.
 *
 * **A line is an event here, and nothing needs assembling.** Unlike `M503` and `M119`, every fact an
 * autotune reports arrives complete on one line - [PidTuneResult] carries `Kp`, `Ki` and `Kd`
 * together, [PidTuneCycle] carries its own cycle number - so there is no reader folding a burst and
 * no partial value to hold. What a host must still do for itself is apply the result with `M301`: a
 * completed autotune stores nothing, measured as `echo:  M301 P22.20 I1.08 D114.00` before and after.
 *
 * Captured by `PidAutotuneProbe` off MarlinSim `Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)`,
 * `MACHINE_TYPE:MarlinSim`, `localhost:8099`, 2026-11-30. A completed `M303 E0 C3 S200`, 58,839 ms,
 * progress streaming live and the `ok` last:
 *
 * ```
 * >> M303 E0 C3 S200
 * << //action:notification PID Autotune                      ActionRs - not this family
 * << PID Autotune start                                      PidTuneStarted
 * <<  T:175.56 /0.00 B:25.00 /0.00 @:127 B@:0                 BareTemperatureRs, every ~2 s
 * <<  bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3    PidTuneCycle
 * <<  bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08                     PidTuneCycle
 * <<  Classic PID                                            not decoded, see below
 * <<  Kp: 33.28 Ki: 10.95 Kd: 25.29                           PidTuneResult
 * << PID Autotune finished! Put the last Kp, Ki and Kd constants from below into Configuration.h
 * << #define DEFAULT_KP 33.28                                 not decoded, see below
 * << ok P15 B3                                                AdvancedOkRs
 * ```
 *
 * A `C10` run of 95,740 ms showed that **from cycle 3 onward every cycle emits the `Ku:`/`Tu:` form,
 * a ` Classic PID` and a ` Kp:` line**, not only the last one, and that the constants converge -
 * `Kp` went 44.56, 40.03, 36.34, 33.28 and then held. So a host reading the *last* [PidTuneResult]
 * of a run agrees with the `#define` lines behind it, which is what the completion notice instructs.
 *
 * **Three byte-level traps, each measured and each load-bearing.**
 *
 * 1. **Cycles 1 and 2 arrive with an `//action:notification` glued on with no newline** -
 *    ` bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3` is *one* framed
 *    line. So `max`'s number ends at the `/` of `//`, and the notice is not an `ActionRs` on this
 *    wire at all. [PidTuneCycle] reads both forms and the glued tail into [PidTuneCycle.cycle] and
 *    [PidTuneCycle.of].
 * 2. **The completion notice says "from below", not Marlin's own "from above"** - and the three
 *    `#define` lines genuinely are below it. The message is kept verbatim, so this build's wording
 *    survives rather than being corrected into documentation nobody measured.
 * 3. **`PID Autotune failed! timeout` is lower case** where `Temperature too high` and
 *    `Bad heater id` are capitalised, and the `//action:` twin of the same failure says
 *    `Autotune failed! Timeout.` with a capital and a full stop. The reason is therefore a verbatim
 *    string and not an enum - the decision [EepromReport] records for `M504`, for the same reason:
 *    more reasons exist in the firmware than have been on this wire.
 *
 * **Two lines are deliberately not decoded.**
 *
 * - **`#define DEFAULT_KP 33.28` / `KI` / `KD`.** They duplicate the final [PidTuneResult]:
 *   33.28 / 10.95 / 25.29 on both lines in the C3 run, and 33.28 / 10.95 / 25.29 again at the end of
 *   the C10 run, whose `Kp:` line said the same. Marlin prints one `tune_pid` struct to both. A type
 *   for them would be a second path to a fact that already arrives complete on one line, and a
 *   three-line assembled one at that.
 * - **` Classic PID`.** A one-word marker naming the tuning rule. Marlin writes ` No overshoot`
 *   instead for a bed or a chamber, and this build has neither, so the alternative has never been
 *   seen here and a type with one observed value would be inventing the other.
 *
 * Both fall through to no decoder and are dropped with a traffic debug line, which is the house
 * behaviour for an unclaimed line.
 *
 * **Refusals, all measured, and the shape differs per reason:**
 *
 * ```
 * M303 E-1 / E-2 / E5      PID Autotune failed! Bad heater id          no //action: line at all
 * M303 E0 S500 at 190 C    PID Autotune failed! Temperature too high   no PID Autotune start line
 * M303 E0 C5 S200          PID Autotune failed! timeout                lower case
 * ```
 *
 * `Bad heater id` is announced *once*, as prose with no notification of any kind, which is why this
 * family exists rather than a host reading `//action:` traffic: for a bad heater index there is
 * nothing on that channel to read.
 *
 * **UNMEASURED**
 *
 * - A bed or chamber autotune and its ` No overshoot` marker. This build answers `M303 E-1` with
 *   `Bad heater id` and has no `M304` at all, so the whole bed row is deferred to issue #180.
 * - `M303`'s `U1` (store the result) and `D` flags. Neither has ever been written to this wire.
 * - `C1` and `C2` runs. Whether a run shorter than three cycles emits a ` Kp:` line at all is
 *   unknown, since every measured `Kp:` came from cycle 3 or later.
 * - Whether a cycle line can carry `Ku:`/`Tu:` *and* a glued notification. [PidTuneCycle] accepts the
 *   combination because its scan is linear, but no line has shown both.
 * - The leading blank on the three prose lines. ` bias:`, ` Kp:`, ` Classic PID` and the heater-state
 *   lines were measured with one; `PID Autotune start`, `finished!` and `failed!` were measured with
 *   none, although Marlin's own `language.h` gives that family a leading space throughout. Every
 *   decoder here tolerates leading blanks, so both spellings read to the same value; `encode` writes
 *   what was measured.
 *
 * @see <a href="https://marlinfw.org/docs/gcode/M303.html">Marlin M303</a>
 */
interface PidTuneRs<T : PidTuneRs<T>> : GEventRs<T>

/**
 * `PID Autotune start` - the run has entered the tuning routine.
 *
 * Carries nothing, because the line is the whole event. It is also the only thing that tells two
 * different guards apart behind one refusal wording: a `Temperature too high` that printed this line
 * first was refused for its *current* temperature, and one that did not was refused for the target it
 * was asked for.
 *
 * ```
 * PidTuneStarted.decode("PID Autotune start")   // PidTuneStarted
 * PidTuneStarted.encode()                       // "PID Autotune start"
 * ```
 */
object PidTuneStarted : PidTuneRs<PidTuneStarted>, GRsDecoder<PidTuneStarted> {

    private const val LINE = "PID Autotune start"

    override fun encode(): String = LINE

    override fun decode(line: String): PidTuneStarted? = if (line.equalsAscii(LINE)) this else null
}

/**
 * One tuning cycle's measurements: the drive it settled on and the temperature band it swung through.
 *
 * [bias] and [d] are the PWM drive and its half-swing, whole numbers on every line of both measured
 * runs - the same reading `HeaterReading.power` takes of `@:127`. [min] and [max] are temperatures
 * and decimal. [ku] and [tu] are the ultimate gain and period Marlin derives the constants from and
 * are null on the early cycles that omit them. [cycle] and [of] come from the glued notification tail
 * and are null when the line does not carry one - so they are **not** a progress count a host can
 * rely on, since cycle 3 onward reports its number on a separate `ActionRs` line instead.
 *
 * ```
 * PidTuneCycle.decode(" bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08")
 * // PidTuneCycle(22, 22, 199.55, 200.56, ku = 55.46, tu = 6.08)
 * PidTuneCycle.decode(" bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3")
 * // PidTuneCycle(23, 23, 199.69, 209.37, cycle = 1, of = 3)
 * ```
 *
 * @property bias the PWM bias the cycle settled on
 * @property d half the PWM swing around [bias]
 * @property min the lowest temperature of the cycle
 * @property max the highest temperature of the cycle
 * @property ku the ultimate gain, or null on a cycle that did not report one
 * @property tu the ultimate period in seconds, or null on a cycle that did not report one
 * @property cycle this cycle's number, from a glued notification, or null when there was none
 * @property of how many cycles the run was asked for, from the same tail
 */
data class PidTuneCycle(
    val bias: Int,
    val d: Int,
    val min: BigDecimal,
    val max: BigDecimal,
    val ku: BigDecimal? = null,
    val tu: BigDecimal? = null,
    val cycle: Int? = null,
    val of: Int? = null,
) : PidTuneRs<PidTuneCycle> {

    override fun encode(): String {
        val out = StringBuilder()
        out.append(' ').append(BIAS).append(' ').append(bias)
        out.append(' ').append(D).append(' ').append(d)
        out.append(' ').append(MIN).append(' ').append(min.toPlainString())
        out.append(' ').append(MAX).append(' ').append(max.toPlainString())
        val gain = ku
        val period = tu
        if (gain != null && period != null) {
            out.append(' ').append(KU).append(' ').append(gain.toPlainString())
            out.append(' ').append(TU).append(' ').append(period.toPlainString())
        }
        val at = cycle
        val total = of
        if (at != null && total != null) {
            out.append(CYCLES).append(' ').append(at).append('/').append(total)
        }
        return out.toString()
    }

    companion object : GRsDecoder<PidTuneCycle> {

        private const val BIAS = "bias:"

        private const val D = "d:"

        private const val MIN = "min:"

        private const val MAX = "max:"

        private const val KU = "Ku:"

        private const val TU = "Tu:"

        private const val CYCLES = "//action:notification PID Cycles"

        /**
         * One walk down the raw line: four required fields, then two optional tails, then the end.
         *
         * The whole line or nothing, as `TemperatureFields.scan` is: a tail this does not recognise
         * makes the line not decode rather than being dropped silently, since a caller told
         * `bias: 23 d: 23` would never learn that the rest went on the floor.
         *
         * `max`'s number stopping at the `/` of a glued `//action:` is `numberEnd`'s own rule
         * (spec 3.1) and not a special case here - which is the whole reason the glued form reads
         * correctly. A `Ku:` with no `Tu:` behind it does not decode: the two have only ever arrived
         * as a pair.
         *
         * ```
         * PidTuneCycle.decode(" bias: 23 d: 23 min: 199.69 max: 209.37//action:notification PID Cycles 1/3")?.max
         * // 209.37 - and not a number carrying //action: in it
         * PidTuneCycle.decode(" T:190.00 /0.00 B:25.00 /0.00 @:127 B@:0")   // null
         * ```
         */
        override fun decode(line: String): PidTuneCycle? {
            val end = line.edgeStart()

            var from = labelEnd(line, 0, BIAS)
            if (from < 0) return null
            var to = line.digitsEnd(from)
            if (to == from) return null
            val bias = line.substring(from, to).toIntOrNull() ?: return null

            from = labelEnd(line, to, D)
            if (from < 0) return null
            to = line.digitsEnd(from)
            if (to == from) return null
            val d = line.substring(from, to).toIntOrNull() ?: return null

            from = labelEnd(line, to, MIN)
            if (from < 0) return null
            to = line.numberEnd(from)
            if (to < 0) return null
            val min = line.substring(from, to).toBigDecimalOrNull() ?: return null

            from = labelEnd(line, to, MAX)
            if (from < 0) return null
            to = line.numberEnd(from)
            if (to < 0) return null
            val max = line.substring(from, to).toBigDecimalOrNull() ?: return null

            var ku: BigDecimal? = null
            var tu: BigDecimal? = null
            from = labelEnd(line, to, KU)
            if (from >= 0) {
                to = line.numberEnd(from)
                if (to < 0) return null
                ku = line.substring(from, to).toBigDecimalOrNull() ?: return null

                from = labelEnd(line, to, TU)
                if (from < 0) return null
                to = line.numberEnd(from)
                if (to < 0) return null
                tu = line.substring(from, to).toBigDecimalOrNull() ?: return null
            }

            var cycle: Int? = null
            var of: Int? = null
            from = labelEnd(line, to, CYCLES)
            if (from >= 0) {
                to = line.digitsEnd(from)
                if (to == from) return null
                cycle = line.substring(from, to).toIntOrNull() ?: return null

                if (to >= end || line[to] != '/') return null
                from = to + 1
                to = line.digitsEnd(from)
                if (to == from) return null
                of = line.substring(from, to).toIntOrNull() ?: return null
            }

            if (line.blanksEnd(to) < end) return null
            return PidTuneCycle(bias, d, min, max, ku, tu, cycle, of)
        }
    }
}

/**
 * ` Kp: 33.28 Ki: 10.95 Kd: 25.29` - the constants one cycle arrived at.
 *
 * Complete on its own: all three gains are on the one line, so nothing assembles this and a host that
 * keeps the last one of a run has what the completion notice tells it to copy out. They are what
 * `M301 E0 P33.28 I10.95 D25.29` then applies, since a completed autotune stores nothing by itself.
 *
 * ```
 * PidTuneResult.decode(" Kp: 33.28 Ki: 10.95 Kd: 25.29")   // PidTuneResult(33.28, 10.95, 25.29)
 * PidTuneResult(BigDecimal("33.28"), BigDecimal("10.95"), BigDecimal("25.29")).encode()
 * // " Kp: 33.28 Ki: 10.95 Kd: 25.29"
 * ```
 *
 * @property kp the proportional gain
 * @property ki the integral gain
 * @property kd the derivative gain
 */
data class PidTuneResult(
    val kp: BigDecimal,
    val ki: BigDecimal,
    val kd: BigDecimal,
) : PidTuneRs<PidTuneResult> {

    override fun encode(): String {
        val out = StringBuilder()
        out.append(' ').append(KP).append(' ').append(kp.toPlainString())
        out.append(' ').append(KI).append(' ').append(ki.toPlainString())
        out.append(' ').append(KD).append(' ').append(kd.toPlainString())
        return out.toString()
    }

    companion object : GRsDecoder<PidTuneResult> {

        private const val KP = "Kp:"

        private const val KI = "Ki:"

        private const val KD = "Kd:"

        /**
         * All three gains or nothing - the three are written by one call in the firmware and a line
         * carrying two of them is not a shape this wire produces.
         *
         * ```
         * PidTuneResult.decode(" Kp: 33.28 Ki: 10.95")        // null
         * PidTuneResult.decode("#define DEFAULT_KP 33.28")    // null - deliberately not this family
         * ```
         */
        override fun decode(line: String): PidTuneResult? {
            val end = line.edgeStart()

            var from = labelEnd(line, 0, KP)
            if (from < 0) return null
            var to = line.numberEnd(from)
            if (to < 0) return null
            val kp = line.substring(from, to).toBigDecimalOrNull() ?: return null

            from = labelEnd(line, to, KI)
            if (from < 0) return null
            to = line.numberEnd(from)
            if (to < 0) return null
            val ki = line.substring(from, to).toBigDecimalOrNull() ?: return null

            from = labelEnd(line, to, KD)
            if (from < 0) return null
            to = line.numberEnd(from)
            if (to < 0) return null
            val kd = line.substring(from, to).toBigDecimalOrNull() ?: return null

            if (line.blanksEnd(to) < end) return null
            return PidTuneResult(kp, ki, kd)
        }
    }
}

/**
 * `PID Autotune finished! <message>` - the run is over and the constants above it are the ones to
 * apply.
 *
 * **The message is kept verbatim**: this build says `...constants from below into Configuration.h`
 * where Marlin's own source says *above*, and below is where they actually are. Correcting it to
 * match the documentation would mean re-encoding a line this firmware never wrote.
 *
 * ```
 * PidTuneFinished.decode("PID Autotune finished! Put the last Kp, Ki and Kd constants from below into Configuration.h")
 * // PidTuneFinished("Put the last Kp, Ki and Kd constants from below into Configuration.h")
 * ```
 *
 * @property message what the firmware said about it, as it wrote it, empty when it said nothing
 */
data class PidTuneFinished(val message: String) : PidTuneRs<PidTuneFinished> {

    override fun encode(): String = if (message.isEmpty()) BODY else BODY + " " + message

    companion object : GRsDecoder<PidTuneFinished> {

        private const val BODY = "PID Autotune finished!"

        /** The text behind `finished!`, which may be empty, or null when the line is not one. */
        override fun decode(line: String): PidTuneFinished? {
            val end = line.edgeStart()
            val from = labelEnd(line, 0, BODY)
            if (from < 0) return null
            return PidTuneFinished(if (from >= end) "" else line.substring(from, end))
        }
    }
}

/**
 * `PID Autotune failed! <reason>` - the run was refused or gave up.
 *
 * **The reason is a verbatim string and not an enum.** Three were measured - `Bad heater id`,
 * `Temperature too high` and the lower-case `timeout` - the firmware holds more, and the same
 * wording covers two different guards (see [PidTuneStarted]). A host shows what it was told.
 *
 * ```
 * PidTuneFailed.decode("PID Autotune failed! timeout")        // PidTuneFailed("timeout")
 * PidTuneFailed.decode("PID Autotune failed! Bad heater id")  // PidTuneFailed("Bad heater id")
 * ```
 *
 * @property reason why it failed, exactly as the firmware spelled it, case included
 */
data class PidTuneFailed(val reason: String) : PidTuneRs<PidTuneFailed> {

    override fun encode(): String = if (reason.isEmpty()) BODY else BODY + " " + reason

    companion object : GRsDecoder<PidTuneFailed> {

        private const val BODY = "PID Autotune failed!"

        /** The reason behind `failed!`, which may be empty, or null when the line is not one. */
        override fun decode(line: String): PidTuneFailed? {
            val end = line.edgeStart()
            val from = labelEnd(line, 0, BODY)
            if (from < 0) return null
            return PidTuneFailed(if (from >= end) "" else line.substring(from, end))
        }
    }
}

/**
 * Any line of an autotune, tried most specific first.
 *
 * The five are disjoint by construction - each opens with its own keyword - so the order is belt and
 * braces rather than load-bearing. Registered in `MarlinRsDecoder`, where `MarlinRsTest` pins that
 * nothing in this family is claimed by a second decoder: ` bias:` and ` Kp:` share the leading blank
 * of a bare heater-state line and nothing else, and none of these lines carries an `echo:` prefix,
 * since Marlin writes them with `SERIAL_ECHOLNPGM`.
 *
 * ```
 * PidTuneRsDecoder.decode("PID Autotune start")              // PidTuneStarted
 * PidTuneRsDecoder.decode(" Kp: 33.28 Ki: 10.95 Kd: 25.29")  // PidTuneResult(33.28, 10.95, 25.29)
 * PidTuneRsDecoder.decode(" Classic PID")                    // null - deliberately not decoded
 * ```
 */
object PidTuneRsDecoder : GRsDecoder<PidTuneRs<*>> {

    private val decoders: List<GRsDecoder<PidTuneRs<*>>> = listOf(
        PidTuneStarted,
        PidTuneFinished,
        PidTuneFailed,
        PidTuneCycle,
        PidTuneResult,
    )

    override fun decode(line: String): PidTuneRs<*>? = decoders.firstNotNullOfOrNull { it.decode(line) }
}

/**
 * Where the value behind [label] starts: blanks, the label, blanks - or -1 when [label] is not there.
 *
 * The one scanning primitive this family needs, since every field it reads is `<label><blanks><value>`
 * and the labels are what tell these lines from everything else on the wire. Leading blanks are
 * skipped rather than trimmed away first, so one walk reads the line the firmware sent.
 */
private fun labelEnd(line: String, at: Int, label: String): Int {
    val from = line.blanksEnd(at)
    if (!line.startsWithAscii(label, from)) return -1
    return line.blanksEnd(from + label.length)
}
