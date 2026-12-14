package org.qw3rtrun.p3d.g.code.core.strict

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.qw3rtrun.p3d.g.code.core.block.GFramedBlock
import org.qw3rtrun.p3d.g.code.core.block.GPlainBlock
import org.qw3rtrun.p3d.g.code.core.command.GCommand
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord
import org.qw3rtrun.p3d.g.code.core.command.GUnnamedStr
import org.qw3rtrun.p3d.g.code.core.command.GWordReader
import org.qw3rtrun.p3d.g.code.core.token.GChecksum
import org.qw3rtrun.p3d.g.code.core.token.GFloat
import org.qw3rtrun.p3d.g.code.core.token.GInt
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GLineBreak
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GSpace
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GUnknown

/**
 * The strict dialect's reader (issue #203): the general lexer's token model, minus everything stock
 * Marlin does not read, with a quoted string that needs no lookahead to end.
 */
class GStrictReaderTest {

    private fun tokens(text: String) = GStrictReader.tokens(text).toList()

    @Nested
    inner class Whitespace {

        @Test
        fun `fields need no separator`() {
            assertEquals(
                listOf(
                    GLetter('N'), GInt(1), GLetter('G'), GInt(1), GLetter('X'), GInt(10),
                    GLetter('Y'), GFloat("-2.5"), GLetter('F'), GInt(300), GChecksum, GInt(120),
                ),
                tokens("N1G1X10Y-2.5F300*120"),
            )
        }

        @Test
        fun `a separator is kept as a token where it was written`() {
            assertEquals(listOf(GLetter('G'), GInt(1), GSpace, GLetter('X'), GInt(10)), tokens("G1 X10"))
        }

        @Test
        fun `a letter after a letter leaves the first one a flag`() {
            val block = GStrictReader.blocks("G28XY").single()

            assertEquals("[G28 X Y]", GWordReader.parse(block).map { render(it) }.toString())
        }
    }

    @Nested
    inner class QuotedStrings {

        @Test
        fun `a string is everything between two quotes`() {
            assertEquals(
                listOf(GLetter('M'), GInt(117), GSpace, GQuotedString("Hello World")),
                tokens("M117 \"Hello World\""),
            )
        }

        @Test
        fun `a string needs no space in front of it`() {
            assertEquals(listOf(GLetter('M'), GInt(117), GQuotedString("Hi")), tokens("M117\"Hi\""))
        }

        @Test
        fun `a semicolon and a star inside a string are content`() {
            assertEquals(listOf(GQuotedString("a;b*c")), tokens("\"a;b*c\""))
        }

        @Test
        fun `a doubled quote is two strings, not an escape`() {
            // The second quote closes the first string without looking at the third character.
            assertEquals(listOf(GQuotedString("a"), GQuotedString("b")), tokens("\"a\"\"b\""))
        }

        @Test
        fun `an empty string is a string`() {
            assertEquals(listOf(GQuotedString("")), tokens("\"\""))
        }

        @Test
        fun `a backslash makes the string a lexical error up to its closing quote`() {
            assertEquals(listOf(GUnknown("\"a\\b\""), GLetter('X')), tokens("\"a\\b\"X"))
        }

        @Test
        fun `an unterminated string stops before the line break`() {
            assertEquals(
                listOf(GLetter('M'), GInt(117), GSpace, GUnknown("\"abc"), GLineBreak(), GLetter('G'), GInt(28)),
                tokens("M117 \"abc\nG28"),
            )
        }

        @Test
        fun `an unterminated string stops before a CRLF`() {
            assertEquals(listOf(GUnknown("\"abc"), GLineBreak("\r\n"), GLetter('G')), tokens("\"abc\r\nG"))
        }

        @Test
        fun `an unterminated string at the end of input is a lexical error`() {
            assertEquals(listOf(GUnknown("\"abc")), tokens("\"abc"))
        }
    }

    @Nested
    inner class WhatTheDialectLeavesOut {

        @Test
        fun `a parenthesis opens no comment`() {
            assertEquals(
                listOf(GLetter('G'), GInt(28), GUnknown('('), GLetter('c'), GUnknown(')')),
                tokens("G28(c)"),
            )
        }

        @Test
        fun `a brace opens no expression`() {
            assertEquals(listOf(GLetter('X'), GUnknown('{'), GInt(1), GUnknown('}')), tokens("X{1}"))
        }
    }

    @Nested
    inner class Comments {

        @Test
        fun `a tail comment runs to the line break and leaves it`() {
            assertEquals(
                listOf(GLetter('G'), GInt(28), GTailComment(" home"), GLineBreak(), GLetter('M'), GInt(105)),
                tokens("G28; home\nM105"),
            )
        }
    }

    @Nested
    inner class Blocks {

        @Test
        fun `a compact framed block verifies`() {
            val block = GStrictReader.blocks("N1G28*50\n").single()

            assertInstanceOf(GFramedBlock::class.java, block)
            assertEquals(1, (block as GFramedBlock).number.int)
        }

        @Test
        fun `a comment after the checksum is outside it`() {
            assertInstanceOf(GFramedBlock::class.java, GStrictReader.blocks("N1G28*50; home").single())
        }

        @Test
        fun `a quoted string in a framed block is covered by the checksum`() {
            assertInstanceOf(GFramedBlock::class.java, GStrictReader.blocks("N7M117\"Hi\"*34").single())
        }

        @Test
        fun `a block with no frame is plain`() {
            assertInstanceOf(GPlainBlock::class.java, GStrictReader.blocks("G1X10").single())
        }
    }

    @Nested
    inner class OneCommandPerLine {

        private fun commands(text: String) =
            GStrictReader.blocks(text).map { b -> GStrictReader.line(b)?.let { GStrictWriter().encode(it) } }.toList()

        @Test
        fun `T heads a command only as the first field`() {
            assertEquals(listOf("T0", "M104 T0 S200", "T1"), commands("T0\nM104T0S200\nN3T1*24"))
        }

        @Test
        fun `a later G or M word is a parameter of the first`() {
            val line = GStrictReader.line(GStrictReader.blocks("G28 G0 M105").single())!!

            assertEquals(null, line.chained)
            assertEquals(listOf("G0", "M105"), line.command.params.map { (it as GParameterWord<*>).raw.joinToString("") { t -> t.rawText() } })
        }

        @Test
        fun `an N after the first field is a parameter`() {
            assertEquals(listOf("M110 N7"), commands("N1M110N7*123"))
        }

        @Test
        fun `a quoted string with no letter is an unnamed string`() {
            val line = GStrictReader.line(GStrictReader.blocks("M117 \"Hi; there\" ; c").single())

            assertEquals(GUnnamedStr(GQuotedString("Hi; there")), line!!.command.params.single())
        }

        @Test
        fun `a line whose first field is not a command word has none`() {
            assertEquals(listOf(null, null, null, null), commands("X10\nG\nG-1\n\"Hi\" G28"))
        }

        @Test
        fun `a line with nothing in it has no command`() {
            assertEquals(listOf(null, null), commands("; just a comment\n\n"))
        }

        @Test
        fun `a line holding anything a command cannot has none`() {
            assertEquals(listOf(null, null, null), commands("G1 X10 ?\nG1 5\nG28 *"))
        }
    }

    @Nested
    inner class G53Chain {

        private fun line(text: String) = GStrictReader.line(GStrictReader.blocks(text).single())

        private val g53 = GCommand(GLetter('G'), GInt(53))

        @Test
        fun `G53 alone is a line with no chained command`() {
            assertEquals(GStrictLine(g53), line("G53"))
            assertEquals(GStrictLine(g53), line("N1G53*62"))
        }

        @Test
        fun `a command word after G53 starts the chained command`() {
            val g0 = GCommand(GLetter('G'), GInt(0), listOf(GParameterWord(GLetter('X'), GInt(0))))

            assertEquals(GStrictLine(g53, g0), line("G53 G0 X0"))
            assertEquals(GStrictLine(g53, g0), line("N1 G53 G0 X0*1"))
        }

        @Test
        fun `the chained command keeps its own parameters`() {
            val g1 = GCommand(
                GLetter('G'), GInt(1),
                listOf(GParameterWord(GLetter('X'), GInt(20)), GParameterWord(GLetter('F'), GInt(300))),
            )

            assertEquals(GStrictLine(g53, g1), line("N1G53G1X20F300*103"))
        }

        @Test
        fun `any command word chains, as Marlin's chain() does not filter`() {
            assertEquals(GStrictLine(g53, GCommand(GLetter('T'), GInt(0))), line("G53 T0"))
            assertEquals(GStrictLine(g53, GCommand(GLetter('M'), GInt(105))), line("G53M105"))
        }

        @Test
        fun `a later command word in the chained command is its parameter`() {
            val g0 = GCommand(GLetter('G'), GInt(0), listOf(GParameterWord(GLetter('T'), GInt(1))))

            assertEquals(GStrictLine(g53, g0), line("G53 G0 T1"))
        }

        @Test
        fun `only G53 chains`() {
            assertEquals(null, line("G28 G0 X0")!!.chained)
            assertEquals(null, line("G54 G0 X0")!!.chained)
        }

        @Test
        fun `a chain is one level deep`() {
            assertEquals(null, line("G53 G53 G0 X0"))
        }

        @Test
        fun `G53 has no parameters - chain() parses whatever follows it as the next command`() {
            assertEquals(null, line("G53 X1 G0"))
            assertEquals(null, line("G53 \"x\""))
        }
    }

    @Nested
    inner class Robustness {

        @ParameterizedTest
        @ValueSource(
            strings = [
                "N1G1X10Y-2.5F300*120; move\n",
                "M117 \"Hello; World\"\r\n",
                "M117\"a\"\"b\"",
                "\"a\\\"b\"",
                "\"unterminated\nG28\n",
                "G28 (c) {x} ) }",
                "X1.2.3 +- . \r G1",
                "GЯ1 ;µ",
                "",
                "\n\n",
            ]
        )
        fun `tokens re-print the input byte for byte`(text: String) {
            assertEquals(text, tokens(text).joinToString("") { it.rawText() })
        }

        @Test
        fun `every printable ASCII character lexes without throwing`() {
            val text = StringBuilder()
            for (c in 0 until 128) text.append(c.toChar())
            val all = text.toString()

            assertEquals(all, tokens(all).joinToString("") { it.rawText() })
        }

        @Test
        fun `the reader is re-iterable`() {
            val tokens = GStrictReader.tokens("G28 X")

            assertEquals(tokens.toList(), tokens.toList())
        }
    }

    private fun render(command: GCommand): String =
        GStrictWriter().encode(command)
}
