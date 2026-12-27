package org.qw3rtrun.p3d.g.marlin.event

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Cover for a leveling mesh read off the wire as one value. The lines are what Marlin's
 * `print_2d_array` writes (bedlevel.cpp, 2.1.x) - from the source, not a capture: no machine here
 * has a probe. A 3x3 bilinear grid at precision 3, with one point never probed.
 */
class BedMeshReaderTest {

    private val bilinear = listOf(
        "Bilinear Leveling Grid:",
        "      0      1      2",
        " 0 +0.050 +0.012 -0.025",
        " 1 +0.010 -0.003 =====",
        " 2 -0.040 -0.061 -0.090",
    )

    private fun d(text: String) = BigDecimal(text)

    private fun feed(reader: BedMeshReader, lines: List<String>): List<BedMeshReport> =
        lines.mapNotNull { reader.read(it) }

    @Test
    fun `a bilinear grid folds into one report, front row first, on the blank line`() {
        val reader = BedMeshReader()

        assertEquals(listOf<BedMeshReport>(), feed(reader, bilinear))
        assertTrue(reader.isReading())

        assertEquals(BedMeshReport(listOf(
            listOf(d("0.050"), d("0.012"), d("-0.025")),
            listOf(d("0.010"), d("-0.003"), null),
            listOf(d("-0.040"), d("-0.061"), d("-0.090")),
        )), reader.read(""))
        assertFalse(reader.isReading())
    }

    @Test
    fun `nothing is read outside a grid`() {
        val reader = BedMeshReader()

        assertNull(reader.read(" 0 +0.050 +0.012"))
        assertNull(reader.read(""))
        assertNull(reader.read("ok"))
        assertFalse(reader.isReading())
    }

    /** Mesh bed leveling writes the indices on the heading's own line, with no break between. */
    @Test
    fun `a mesh-bed-leveling heading carries its column indices`() {
        val reader = BedMeshReader()
        reader.read("Measured points:        0        1")
        reader.read(" 0 +0.00000 -0.12500")
        reader.read(" 1 +0.25000 +0.00000")

        assertEquals(BedMeshReport(listOf(
            listOf(d("0.00000"), d("-0.12500")),
            listOf(d("0.25000"), d("0.00000")),
        )), reader.read(""))
    }

    @Test
    fun `an echo-prefixed heading is the same heading`() {
        val reader = BedMeshReader()
        feed(reader, listOf("echo:Bilinear Leveling Grid:", "      0", " 0 +0.100"))

        assertEquals(BedMeshReport(listOf(listOf(d("0.100")))), reader.read(""))
    }

    /** A mesh cut short is half a bed, which is worse than no mesh. The line itself is not consumed. */
    @Test
    fun `a grid interrupted by anything else is abandoned, not reported short`() {
        val reader = BedMeshReader()
        feed(reader, bilinear.take(3))

        assertNull(reader.read("ok"))
        assertFalse(reader.isReading())
        assertNull(reader.read(""))
    }

    @Test
    fun `a row out of sequence or with the wrong width abandons the grid`() {
        val skipped = BedMeshReader()
        feed(skipped, bilinear.take(3) + " 2 -0.040 -0.061 -0.090")
        assertFalse(skipped.isReading())

        val narrow = BedMeshReader()
        feed(narrow, bilinear.take(2) + " 0 +0.050 +0.012")
        assertFalse(narrow.isReading())
    }

    /** Signs are always written, so an unsigned number in a cell is not a cell. */
    @Test
    fun `an unsigned cell is not a cell`() {
        val reader = BedMeshReader()
        feed(reader, bilinear.take(2) + " 0 0.050 +0.012 -0.025")

        assertFalse(reader.isReading())
    }

    @Test
    fun `a heading with no rows behind it reports nothing`() {
        val reader = BedMeshReader()
        feed(reader, bilinear.take(2))

        assertNull(reader.read(""))
    }

    @Test
    fun `a second heading starts over`() {
        val reader = BedMeshReader()
        feed(reader, bilinear.take(3) + bilinear.take(2) + " 0 +0.100 +0.200 +0.300")

        assertEquals(BedMeshReport(listOf(listOf(d("0.100"), d("0.200"), d("0.300")))), reader.read(""))
    }

    @Test
    fun `encode writes the grid back in Marlin's shape and reads back the same`() {
        val report = BedMeshReport(listOf(
            listOf(d("0.050"), null),
            listOf(d("-0.040"), d("0.000")),
        ))
        val text = report.encode()

        assertEquals("Bilinear Leveling Grid:\n      0      1\n 0 +0.050 =====\n 1 -0.040 +0.000", text)
        val reader = BedMeshReader()
        feed(reader, text.split('\n'))
        assertEquals(report, reader.read(""))
    }
}
