package org.qw3rtrun.p3d.g.code.core.strict

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.qw3rtrun.p3d.g.code.core.block.Crc16CheckSum
import org.qw3rtrun.p3d.g.code.core.block.GFramedBlock
import org.qw3rtrun.p3d.g.code.core.command.GBlockDraft
import org.qw3rtrun.p3d.g.code.core.command.GCommand
import org.qw3rtrun.p3d.g.code.core.command.GCommentPart
import org.qw3rtrun.p3d.g.code.core.command.GFlagWord
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord
import org.qw3rtrun.p3d.g.code.core.command.GUnnamedStr
import org.qw3rtrun.p3d.g.code.core.command.GWord
import org.qw3rtrun.p3d.g.code.core.token.GFloat
import org.qw3rtrun.p3d.g.code.core.token.GInlineComment
import org.qw3rtrun.p3d.g.code.core.token.GInt
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GRawExpression
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GUnquotedString
import org.qw3rtrun.p3d.g.code.core.token.GWhitespace

/**
 * The strict dialect's writer (issue #203): single spaces by default, none at all with
 * `noWhitespace`, and a refusal for anything the dialect cannot carry.
 */
class GStrictWriterTest {

    private val spaced = GStrictWriter()
    private val compact = GStrictWriter(noWhitespace = true)
    private val spacedOneLine = GStrictWriter(oneCommandPerLine = false)
    private val compactOneLine = GStrictWriter(noWhitespace = true, oneCommandPerLine = false)

    private fun cmd(letter: Char, number: Int, vararg params: GWord) =
        GCommand(GLetter(letter), GInt(number), params.toList())

    private fun p(letter: Char, value: Int) = GParameterWord(GLetter(letter), GInt(value))

    private fun flag(letter: Char) = GFlagWord(GLetter(letter))

    private fun str(text: String) = GUnnamedStr(GQuotedString(text))

    private val g1 = cmd('G', 1, p('X', 10), GParameterWord(GLetter('Y'), GFloat("-2.5")), p('F', 300))

    @Nested
    inner class Commands {

        @Test
        fun `words are separated by one space by default`() {
            assertEquals("G1 X10 Y-2.5 F300", spaced.encode(g1))
        }

        @Test
        fun `without whitespace the words are adjacent`() {
            assertEquals("G1X10Y-2.5F300", compact.encode(g1))
        }

        @Test
        fun `flags are adjacent letters`() {
            assertEquals("G28XY", compact.encode(cmd('G', 28, flag('X'), flag('Y'))))
        }

        @Test
        fun `an unnamed string follows the command word`() {
            assertEquals("M117 \"Hello World\"", spaced.encode(cmd('M', 117, str("Hello World"))))
            assertEquals("M117\"Hello World\"", compact.encode(cmd('M', 117, str("Hello World"))))
        }

        @Test
        fun `a parameter may carry a quoted string`() {
            val m587 = cmd(
                'M', 587,
                GParameterWord(GLetter('S'), GQuotedString("net")),
                GParameterWord(GLetter('P'), GQuotedString("pa ss;word")),
            )

            assertEquals("M587S\"net\"P\"pa ss;word\"", compact.encode(m587))
        }

        @Test
        fun `a subcode stays on the command number`() {
            assertEquals("G29.1X1", compact.encode(GCommand(GParameterWord(GLetter('G'), GFloat("29.1")), listOf(p('X', 1)))))
        }
    }

    @Nested
    inner class Framing {

        @Test
        fun `a spaced frame is the general dialect's`() {
            assertEquals("N1 G28*18", spaced.frame(1, cmd('G', 28)))
        }

        @Test
        fun `a compact frame has no space after the line number`() {
            assertEquals("N1G28*50", compact.frame(1, cmd('G', 28)))
            assertEquals("N1G1X10Y-2.5F300*120", compact.frame(1, g1))
        }

        @Test
        fun `the checksum algorithm is the caller's`() {
            assertInstanceOf(
                GFramedBlock::class.java,
                GStrictReader.blocks(compact.frame(1, cmd('G', 28), Crc16CheckSum())).single(),
            )
        }

        @Test
        fun `a payload is framed verbatim`() {
            assertEquals("N7M117\"Hi\"*34", compact.frame(7, "M117\"Hi\""))
        }

        @Test
        fun `a trailing comment goes after the checksum`() {
            val draft = GBlockDraft(cmd('G', 28), GCommentPart(GTailComment(" home")))

            assertEquals("N1 G28*18 ; home", spaced.frame(1, draft))
            assertEquals("N1G28*50; home", compact.frame(1, draft))
        }

        @Test
        fun `a block of only a comment is not framed`() {
            assertEquals("; only", compact.frame(1, GBlockDraft(GCommentPart(GTailComment(" only")))))
        }

        @Test
        fun `several commands share one frame when they share a line`() {
            assertEquals("N1G53G0X0*33", compactOneLine.frame(1, GBlockDraft(cmd('G', 53), cmd('G', 0, p('X', 0)))))
        }
    }

    @Nested
    inner class OneCommandPerLine {

        private val twoCommands = GBlockDraft(cmd('G', 28), cmd('M', 105))

        @Test
        fun `is the default`() {
            assertEquals(true, GStrictWriter().oneCommandPerLine)
        }

        @Test
        fun `each command goes on its own line`() {
            assertEquals("G28\nM105", spaced.encode(twoCommands))
            assertEquals("G28\nM105", compact.encode(twoCommands))
        }

        @Test
        fun `each line is framed with the next line number`() {
            assertEquals("N1 G28*18\nN2 M105*37", spaced.frame(1, twoCommands))
            assertEquals("N1G28*50\nN2M105*5", compact.frame(1, twoCommands))
        }

        @Test
        fun `a trailing comment goes on the last line, after its checksum`() {
            val draft = GBlockDraft(cmd('G', 28), cmd('M', 105), GCommentPart(GTailComment(" c")))

            assertEquals("N1G28*50\nN2M105*5; c", compact.frame(1, draft))
            assertEquals("G28\nM105 ; c", spaced.encode(draft))
        }

        @Test
        fun `a T command on its own line is a command`() {
            assertEquals("N1 G28*18\nN2 T0*56", spaced.frame(1, GBlockDraft(cmd('G', 28), cmd('T', 0))))
        }

        @Test
        fun `every line reads back as a verified block, numbered in order`() {
            val blocks = GStrictReader.blocks(compact.frame(1, GBlockDraft(cmd('G', 53), cmd('G', 0, p('X', 0))))).toList()

            assertEquals(listOf(1, 2), blocks.map { (it as GFramedBlock).number.int })
        }

        @Test
        fun `every line uses the caller's checksum algorithm`() {
            val text = compact.frame(1, twoCommands, Crc16CheckSum())
            val blocks = GStrictReader.blocks(text).toList()

            assertEquals(listOf(5, 5), blocks.map { (it as GFramedBlock).checksum.lexeme.length }, text)
        }

        @Test
        fun `off, the commands share one line`() {
            assertEquals("G28 M105", spacedOneLine.encode(twoCommands))
            assertEquals("G28M105", compactOneLine.encode(twoCommands))
        }
    }

    @Nested
    inner class Refusals {

        @Test
        fun `a bare string`() {
            assertThrows<IllegalArgumentException> { spaced.encode(cmd('M', 117, GUnnamedStr(GUnquotedString("Hi")))) }
        }

        @Test
        fun `a bare string as a parameter value`() {
            assertThrows<IllegalArgumentException> {
                spaced.encode(cmd('M', 23, GParameterWord(GLetter('S'), GUnquotedString("f"))))
            }
        }

        @Test
        fun `an expression`() {
            assertThrows<IllegalArgumentException> {
                spaced.encode(cmd('G', 1, GParameterWord(GLetter('X'), GRawExpression("{1+1}"))))
            }
        }

        @Test
        fun `a string that holds a character the dialect cannot quote`() {
            for (bad in listOf("a\"b", "a\\b", "a\nb", "a\rb")) {
                assertThrows<IllegalArgumentException>(bad) { compact.encode(cmd('M', 117, str(bad))) }
            }
        }

        @Test
        fun `a flag directly before an unnamed string, which would read back as its value`() {
            assertThrows<IllegalArgumentException> { spaced.encode(cmd('M', 32, flag('P'), str("f.gco"))) }
        }

        @Test
        fun `an inline comment`() {
            assertThrows<IllegalArgumentException> {
                spaced.encode(GBlockDraft(cmd('G', 28), GCommentPart(GInlineComment("c"))))
            }
        }

        @Test
        fun `a tail comment that is not last`() {
            assertThrows<IllegalArgumentException> {
                spaced.frame(1, GBlockDraft(GCommentPart(GTailComment("c")), cmd('G', 28)))
            }
        }

        @Test
        fun `a tail comment with a line break or another marker`() {
            assertThrows<IllegalArgumentException> {
                spaced.encode(GBlockDraft(cmd('G', 28), GCommentPart(GTailComment("a\nG1"))))
            }
            assertThrows<IllegalArgumentException> {
                spaced.encode(GBlockDraft(cmd('G', 28), GCommentPart(GTailComment("c", "//"))))
            }
        }

        @Test
        fun `a T command after another on the same line, which would read back as a parameter`() {
            assertThrows<IllegalArgumentException> { compactOneLine.encode(GBlockDraft(cmd('G', 28), cmd('T', 0))) }
        }
    }

    @Nested
    inner class RoundTrip {

        private val drafts = listOf(
            GBlockDraft(g1),
            GBlockDraft(cmd('G', 28, flag('X'), flag('Y'))),
            GBlockDraft(cmd('M', 117, str("Hello; *World*"))),
            GBlockDraft(cmd('M', 118, p('P', 1), str("ello"))),
            GBlockDraft(cmd('T', 0)),
            GBlockDraft(cmd('M', 104, p('T', 0), p('S', 200))),
            GBlockDraft(cmd('G', 53), cmd('G', 0, p('X', 0))),
            GBlockDraft(cmd('G', 1, p('X', 1), p('E', 5)), GCommentPart(GTailComment(" extrude"))),
        )

        private val writers = listOf(spaced, compact, spacedOneLine, compactOneLine)

        @Test
        fun `every setting frames blocks that verify`() {
            for (draft in drafts) for (writer in writers) {
                val text = writer.frame(42, draft)
                for (block in GStrictReader.blocks(text)) assertInstanceOf(GFramedBlock::class.java, block, text)
            }
        }

        @Test
        fun `whitespace is the only difference between the two whitespace settings`() {
            for (draft in drafts) for (pair in listOf(spaced to compact, spacedOneLine to compactOneLine)) {
                val a = GStrictReader.tokens(pair.first.encode(draft)).filter { it !is GWhitespace }.toList()
                val b = GStrictReader.tokens(pair.second.encode(draft)).filter { it !is GWhitespace }.toList()
                assertEquals(a, b, pair.second.encode(draft))
            }
        }
    }
}
