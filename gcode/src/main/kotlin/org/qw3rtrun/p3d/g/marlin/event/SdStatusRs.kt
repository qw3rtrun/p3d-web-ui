package org.qw3rtrun.p3d.g.marlin.event

import org.qw3rtrun.p3d.g.protocol.GRsDecoder
import org.qw3rtrun.p3d.g.protocol.asciiTrim
import org.qw3rtrun.p3d.g.protocol.blanksEnd
import org.qw3rtrun.p3d.g.protocol.digitsEnd
import org.qw3rtrun.p3d.g.protocol.equalsAscii
import org.qw3rtrun.p3d.g.protocol.startsWithAscii

/**
 * `M27`'s answer: either the machine is printing from its card, or it is not.
 *
 * Two shapes for one question, so they share an interface the way the `ok` replies do. Decode with
 * [SdStatusRsDecoder] when you only want to know which, and with [SdCardRsDecoder] when you want
 * anything the card has to say.
 *
 * ```
 * SdStatusRsDecoder.decode("Not SD printing")   // SdNotPrinting
 * ```
 *
 * @see <a href="https://reprap.org/wiki/G-code#Replies_from_the_RepRap_machine_to_the_host_computer">RepRap G-code, replies</a>
 */
interface SdStatusRs<D : SdStatusRs<D>> : SdCardRs<D>

/**
 * `SD printing byte <position>/<size>` - how far into the file on the card the machine has read.
 *
 * Both numbers are `uint32_t` in the firmware, so they are [Long] here: a file over 2 GB is
 * unlikely but the type should not be the thing that decides. Spec 9: a digit run too wide even for
 * `Long` is malformed input off the wire, not a crash, so it does not match.
 *
 * Marlin answers this for a **paused** print too, with the position frozen, so the absence of this
 * reply does not mean "paused": after `M25`, five `M27`s over 7 s all read
 * `SD printing byte 164/269`, and `M24` moved it on to `250/269` (`SdCurrentFileProbe` against
 * MarlinSim `Marlin bugfix-2.1.x`, `localhost:8099`, 2026-12-10).
 *
 * ```
 * SdPrinting.decode("SD printing byte 1234/56789")   // SdPrinting(1234, 56789)
 * ```
 */
data class SdPrinting(val position: Long, val size: Long) : SdStatusRs<SdPrinting> {

    override fun encode(): String = "SD printing byte $position/$size"

    companion object : GRsDecoder<SdPrinting> {

        private const val PREFIX = "SD printing byte"

        /**
         * `SD printing byte <position>/<size>`, or null when the line is not one. Some builds write
         * no space after `byte` and some write one, so the blanks are optional in all three
         * positions. A count too wide for a `Long` is *absence*, not a throw.
         */
        override fun decode(line: String): SdPrinting? {
            val text = line.asciiTrim()
            if (!text.startsWithAscii(PREFIX)) return null

            var i = text.blanksEnd(PREFIX.length)
            val positionEnd = text.digitsEnd(i)
            if (positionEnd == i) return null
            val position = text.substring(i, positionEnd).toLongOrNull() ?: return null

            i = text.blanksEnd(positionEnd)
            if (i >= text.length || text[i] != '/') return null

            i = text.blanksEnd(i + 1)
            val sizeEnd = text.digitsEnd(i)
            if (sizeEnd == i || sizeEnd != text.length) return null
            val size = text.substring(i, sizeEnd).toLongOrNull() ?: return null

            return SdPrinting(position, size)
        }
    }
}

/**
 * `Not SD printing` - carries nothing, so it is its own decoder.
 *
 * ```
 * SdNotPrinting.decode("Not SD printing")   // SdNotPrinting
 * ```
 */
object SdNotPrinting : SdStatusRs<SdNotPrinting>, GRsDecoder<SdNotPrinting> {

    override fun encode(): String = "Not SD printing"

    override fun decode(line: String): SdNotPrinting? =
        if (line.equalsAscii("Not SD printing")) this else null
}

/**
 * `Current file: <name>` - `M27 C`'s answer, naming the file the card is positioned on.
 *
 * `M27` says how far through the machine is; `M27 C` says what it is reading, and **never both** -
 * this reply carries no byte position, so a host wanting progress and a name sends two blocks:
 *
 * ```
 * >> N27 M27 C*64   << Current file: CUR.GCO
 * >> N28 M27*44     << SD printing byte 0/269
 * ```
 *
 * The name is the **card's** spelling and not the host's: `M28 cur.gco` and `M23 cur.gco` echo the
 * lower case back (`echo:Now fresh file: cur.gco`), while `M27 C` answers `CUR.GCO`. This build
 * reports `Cap:LFN_WRITE:0` and refuses `M28 currentfile.gcode` outright, so a long name never
 * reaches the card at all - a host matching its own record must try the DOS 8.3 name too.
 *
 * [file] is null for the firmware's `(no file)`, so a caller branches on absence rather than on a
 * sentinel string. That one answer covers nothing selected, a select the card refused
 * (`M23 nosuch.gco`), a finished print and an aborted one alike: this reply does not tell them
 * apart. A file merely selected, and a paused one, are both named.
 *
 * **At the end of a print this can lead plain `M27` by one round trip**: `SD printing byte 250/269`
 * and then, one block later, `Current file: (no file)` - the file handle closes at EOF while the
 * last position reading is still the live one. A host holding both must not read that disagreement
 * as a fault.
 *
 * `SdCurrentFileProbe` against MarlinSim (`Marlin bugfix-2.1.x`, `MACHINE_TYPE:MarlinSim`,
 * `localhost:8099`), 2026-12-10; the `(no file)` half was also captured on an empty card.
 *
 * ```
 * SdCurrentFile.decode("Current file: (no file)")      // SdCurrentFile(null)
 * SdCurrentFile.decode("Current file: CUR.GCO")        // SdCurrentFile("CUR.GCO")
 * SdCurrentFile(null).encode()                         // "Current file: (no file)"
 * ```
 */
data class SdCurrentFile(val file: String?) : SdStatusRs<SdCurrentFile> {

    override fun encode(): String = PREFIX + (file ?: NO_FILE)

    companion object : GRsDecoder<SdCurrentFile> {

        private const val PREFIX = "Current file: "

        private const val NO_FILE = "(no file)"

        /** The filename behind the prefix, or null when the line is not this reply. */
        override fun decode(line: String): SdCurrentFile? {
            val text = line.asciiTrim()
            if (!text.startsWithAscii(PREFIX)) return null

            val name = text.substring(PREFIX.length).asciiTrim()
            if (name.isEmpty()) return null
            return SdCurrentFile(if (name == NO_FILE) null else name)
        }
    }
}

/**
 * Any of `M27`'s answers: how far through, not printing at all, or which file.
 *
 * ```
 * SdStatusRsDecoder.decode("SD printing byte 1234/56789")   // SdPrinting(1234, 56789)
 * SdStatusRsDecoder.decode("Current file: (no file)")       // SdCurrentFile(null)
 * ```
 */
object SdStatusRsDecoder : GRsDecoder<SdStatusRs<*>> {

    override fun decode(line: String): SdStatusRs<*>? =
        SdPrinting.decode(line) ?: SdCurrentFile.decode(line) ?: SdNotPrinting.decode(line)
}
