package org.qw3rtrun.p3d.g.marlin.event

import org.qw3rtrun.p3d.g.protocol.GEventRs
import org.qw3rtrun.p3d.g.protocol.asciiTrim
import java.math.BigDecimal

/**
 * A bed leveling mesh as the firmware printed it - the grid a probing `G29` measured, or the one
 * `M420 V1` reports from memory. **UNMEASURED on this farm's wire**: MarlinSim answers both with
 * `echo:Unknown command`, so the shape is Marlin's source (`print_2d_array` in
 * `Marlin/src/feature/bedlevel/bedlevel.cpp`, `2.1.x`), not a capture:
 *
 * ```
 * Bilinear Leveling Grid:
 *       0      1      2
 *  0 +0.050 +0.012 -0.025
 *  1 +0.010 -0.003 =====
 *  2 -0.040 -0.061 -0.090
 *
 * ```
 *
 * A heading, a line of column indices, one line per row - its index, then one cell per column -
 * and a blank line. A cell is a signed decimal (`+` is written for zero and up) or a run of `=` for
 * a point that was never probed (Marlin's NaN). **Row `y` is printed first from `0`**, and Marlin
 * indexes the array `[x][y]` from the front-left probe point, so `rows[0]` is the front of the bed
 * and `rows[0][0]` its front-left corner.
 *
 * Two headings open one, for the two builds that print through `print_2d_array`:
 * `Bilinear Leveling Grid:` (bilinear ABL, the BLTouch default) and `Measured points:` (mesh bed
 * leveling, whose `report_mesh` writes the column indices on the heading's own line, with no line
 * break between). **UBL is not read**: its `Bed Topography Report` is a different picture. Nor is a
 * bilinear build's second, `Subdivided with CATMULL ROM Leveling Grid:` - an interpolation of the
 * first, not a measurement.
 *
 * Not a decoder in [MarlinRsDecoder]'s registry, for the reason [SdFileListReader] gives: a row
 * (` 0 +0.050 -0.025`) and an index line (`      0      1`) are far too plain a shape to claim on a
 * wire where they could mean anything. [BedMeshReader] reads them because it knows a grid is open.
 *
 * ```
 * BedMeshReport(listOf(listOf(BigDecimal("0.050"), null))).encode()
 * // Bilinear Leveling Grid:
 * //       0      1
 * //  0 +0.050 =====
 * ```
 *
 * @property rows `rows[y][x]` in millimetres, front row first; null for a point never probed. Every
 *                row has the same length
 */
data class BedMeshReport(val rows: List<List<BigDecimal?>>) : GEventRs<BedMeshReport> {

    override fun encode(): String {
        val width = rows.firstOrNull()?.size ?: 0
        val out = StringBuilder(BILINEAR)
        out.append('\n')
        for (x in 0 until width) out.append(" ".repeat(if (x < 10) 6 else 5)).append(x)
        for ((y, row) in rows.withIndex()) {
            out.append('\n')
            if (y < 10) out.append(' ')
            out.append(y)
            for (cell in row) {
                out.append(' ')
                when {
                    cell == null -> out.append("=====")
                    cell.signum() >= 0 -> out.append('+').append(cell.toPlainString())
                    else -> out.append(cell.toPlainString())
                }
            }
        }
        return out.toString()
    }

    internal companion object {
        const val BILINEAR = "Bilinear Leveling Grid:"
        const val MESH = "Measured points:"
    }
}

/**
 * Folds the lines of one mesh printout into a [BedMeshReport], working on **raw lines**, as
 * [SdFileListReader] does - see [BedMeshReport] for why no line of it is a claimable reply.
 *
 * ```
 * val reader = BedMeshReader()
 * reader.read("Bilinear Leveling Grid:")   // null - opened
 * reader.read("      0      1")            // null - two columns
 * reader.read(" 0 +0.050 -0.012")          // null - a row
 * reader.read("")                          // BedMeshReport([[0.050, -0.012]])
 * ```
 *
 * **The blank line is the only terminator**, because nothing says in advance how many rows there
 * are. **Anything else that is not the next row abandons the grid** rather than reporting the rows
 * so far - the strict reading [SdFileListReader] takes, since a mesh cut short is wrong rather than
 * merely partial, and an operator levelling against it would be levelling against half a bed. So
 * is a row out of sequence or with the wrong number of cells. The abandoning line is not consumed:
 * [read] answers null for it, and the caller decodes it as it would any other line.
 *
 * **One reader per connection, every call on the owner's thread** - plain fields, as
 * [EndstopReportReader] states.
 */
class BedMeshReader {

    private var columns = -1

    private var open = false

    private val rows = ArrayList<List<BigDecimal?>>()

    /**
     * Offers one raw line, answering the whole report when this line completes one and null
     * otherwise - including for a line that has nothing to do with a mesh.
     */
    fun read(line: String): BedMeshReport? {
        val text = line.asciiTrim()
        val heading = heading(text)
        if (heading != null) {
            // A second heading without the blank line starts over, as a second Begin file list does.
            open = true
            rows.clear()
            columns = if (heading.isEmpty()) -1 else indices(heading)
            if (heading.isNotEmpty() && columns < 0) open = false
            return null
        }
        if (!open) return null

        if (columns < 0) {
            columns = indices(text)
            if (columns < 0) abandon()
            return null
        }
        if (text.isEmpty()) {
            val report = if (rows.isEmpty()) null else BedMeshReport(ArrayList(rows))
            abandon()
            return report
        }
        val row = row(text, rows.size, columns)
        if (row == null) {
            abandon()
            return null
        }
        rows.add(row)
        return null
    }

    /** Whether a grid is open - a line arriving now is a row, or ends it. */
    fun isReading(): Boolean = open

    private fun abandon() {
        open = false
        columns = -1
        rows.clear()
    }

    private companion object {

        /** What follows a heading on its own line - "" for bilinear's - or null for no heading. */
        fun heading(text: String): String? {
            val bare = if (text.startsWith("echo:")) text.substring(5).asciiTrim() else text
            return when {
                bare == BedMeshReport.BILINEAR -> ""
                bare.startsWith(BedMeshReport.MESH) -> bare.substring(BedMeshReport.MESH.length).asciiTrim()
                else -> null
            }
        }

        /** `0 1 2 ...` in order from zero: the column count, or -1 when [text] is not that line. */
        fun indices(text: String): Int {
            val words = words(text)
            if (words.isEmpty()) return -1
            for ((i, word) in words.withIndex()) {
                if (word != i.toString()) return -1
            }
            return words.size
        }

        /** Row [index] with exactly [columns] cells, or null when [text] is not it. */
        fun row(text: String, index: Int, columns: Int): List<BigDecimal?>? {
            val words = words(text)
            if (words.size != columns + 1 || words[0] != index.toString()) return null
            val cells = ArrayList<BigDecimal?>(columns)
            for (word in words.subList(1, words.size)) {
                cells.add(cell(word) ?: if (word.all { it == '=' }) null else return null)
            }
            return cells
        }

        /** `+0.050` or `-0.025` - always signed, which is what keeps a stray integer from passing. */
        fun cell(word: String): BigDecimal? {
            if (word.length < 2 || (word[0] != '+' && word[0] != '-')) return null
            if (!word.substring(1).all { it.isDigit() || it == '.' }) return null
            return word.toBigDecimalOrNull()
        }

        fun words(text: String): List<String> = text.split(' ', '\t').filter { it.isNotEmpty() }
    }
}
