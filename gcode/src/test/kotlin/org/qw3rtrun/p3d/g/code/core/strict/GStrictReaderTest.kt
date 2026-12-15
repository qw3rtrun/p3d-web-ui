package org.qw3rtrun.p3d.g.code.core.strict

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.qw3rtrun.p3d.g.code.core.block.GBlockReader
import org.qw3rtrun.p3d.g.code.core.block.GFramedBlock
import org.qw3rtrun.p3d.g.code.core.block.GMalformedChecksum
import org.qw3rtrun.p3d.g.code.core.block.GMalformedLineNumber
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
        fun `a semicolon inside a string is content`() {
            assertEquals(listOf(GQuotedString("a;b")), tokens("\"a;b\""))
        }

        @Test
        fun `a star makes the string a lexical error up to its closing quote`() {
            // Marlin cuts the line at the first '*', inside quotes or not: "a*b" prints "a"
            assertEquals(listOf(GUnknown("\"a*b\""), GLetter('X')), tokens("\"a*b\"X"))
        }

        @Test
        fun `a line holding a starred string has no command, framed or not`() {
            assertEquals(null, GStrictReader.command(GStrictReader.blocks("M118 \"a*b\"\n").single()))
            assertEquals(null, GStrictReader.command(GStrictReader.blocks("N1 M118 \"c*d\"*39\n").single()))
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

    /** Strict spec 4.4: the three [GStringEscape] modes, read. */
    @Nested
    inner class Escapes {

        private fun marlin(text: String) = GStrictReader.tokens(text, GStringEscape.MARLIN_ESCAPE).toList()

        private fun reprap(text: String) = GStrictReader.tokens(text, GStringEscape.REPRAP_ESCAPE).toList()

        @Test
        fun `with no escape an apostrophe makes the string a lexical error`() {
            // RepRapFirmware reads 's as s lower-cased, so "it's" is not the same text on both firmwares
            assertEquals(listOf(GUnknown("\"it's\""), GLetter('X')), tokens("\"it's\"X"))
        }

        @Test
        fun `Marlin reads a backslash as taking the next character literally`() {
            assertEquals(listOf(GQuotedString("a\"b", "\"a\\\"b\"")), marlin("\"a\\\"b\""))
            assertEquals(listOf(GQuotedString("a\\b", "\"a\\\\b\"")), marlin("\"a\\\\b\""))
            assertEquals(listOf(GQuotedString("anb", "\"a\\nb\"")), marlin("\"a\\nb\""))
        }

        @Test
        fun `Marlin reads a doubled quote as two strings, and an apostrophe as content`() {
            assertEquals(listOf(GQuotedString("a"), GQuotedString("b")), marlin("\"a\"\"b\""))
            assertEquals(listOf(GQuotedString("it's")), marlin("\"it's\""))
        }

        @Test
        fun `Marlin refuses a star, escaped or not`() {
            assertEquals(listOf(GUnknown("\"a*b\""), GLetter('X')), marlin("\"a*b\"X"))
            assertEquals(listOf(GUnknown("\"a\\*b\""), GLetter('X')), marlin("\"a\\*b\"X"))
        }

        @Test
        fun `Marlin's backslash cannot escape the line break`() {
            assertEquals(listOf(GUnknown("\"a\\"), GLineBreak(), GLetter('G')), marlin("\"a\\\nG"))
            assertEquals(listOf(GUnknown("\"a\\")), marlin("\"a\\"))
        }

        @Test
        fun `RepRapFirmware reads a doubled quote as one quote`() {
            assertEquals(listOf(GQuotedString("a\"b")), reprap("\"a\"\"b\""))
            assertEquals(listOf(GQuotedString("\"")), reprap("\"\"\"\""))
            assertEquals(listOf(GQuotedString(""), GLetter('X')), reprap("\"\"X"))
        }

        @Test
        fun `RepRapFirmware reads two apostrophes as one, and one before a letter as the letter lower-cased`() {
            assertEquals(listOf(GQuotedString("it's", "\"it''s\"")), reprap("\"it''s\""))
            assertEquals(listOf(GQuotedString("abc", "\"'a'Bc\"")), reprap("\"'a'Bc\""))
        }

        @Test
        fun `RepRapFirmware keeps an apostrophe before anything else, a closing quote included`() {
            assertEquals(listOf(GQuotedString("'1", "\"'1\"")), reprap("\"'1\""))
            assertEquals(listOf(GQuotedString("a'", "\"a'\""), GLetter('X')), reprap("\"a'\"X"))
        }

        @Test
        fun `RepRapFirmware takes a backslash and a star as content, and refuses a control character`() {
            assertEquals(listOf(GQuotedString("a\\b*c")), reprap("\"a\\b*c\""))
            assertEquals(listOf(GUnknown("\"a\tb\"")), reprap("\"a\tb\""))
        }

        @Test
        fun `RepRapFirmware ends an unterminated string at the line break, after a quote or an apostrophe too`() {
            assertEquals(listOf(GUnknown("\"a\"\""), GLineBreak()), reprap("\"a\"\"\n"))
            assertEquals(listOf(GUnknown("\"a'"), GLineBreak()), reprap("\"a'\n"))
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "M118 \"a\\\"b\" \"c\\\\d\"\n", "M118 \"a\"\"b\" \"'C''d\"\n", "\"a\\", "\"a''", "\"a\"\"",
                "\"a\\\n\"", "\"x'\"\"\"", "N1 M118 \"q\\\"\"*72\n",
            ],
        )
        fun `tokens re-print the input byte for byte in every mode`(text: String) {
            for (escape in GStringEscape.entries) {
                assertEquals(text, GStrictReader.tokens(text, escape).joinToString("") { it.rawText() }, "$escape")
            }
        }

        @Test
        fun `an escaped string is covered by the checksum as written`() {
            val block = GStrictReader.blocks("N1 M118 \"a\\\"b\"*119\n", GStringEscape.MARLIN_ESCAPE).single()
            assertInstanceOf(GFramedBlock::class.java, block, block.toString())
            assertEquals("a\"b", (GStrictReader.command(block)!!.params.single() as GUnnamedStr).str.string, block.toString())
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
    inner class Framing {

        private fun block(text: String) = GStrictReader.blocks(text).single()

        @Test
        fun `a signed line number is malformed, though its checksum verifies`() {
            assertInstanceOf(GMalformedLineNumber::class.java, block("N-1 G28*63\n"))
            assertInstanceOf(GMalformedLineNumber::class.java, block("N+1 G28*57\n"))
        }

        @Test
        fun `a signed line number is malformed with no checksum either`() {
            assertInstanceOf(GMalformedLineNumber::class.java, block("N-1 G28\n"))
        }

        @Test
        fun `the general reader keeps Marlin's tolerance for the sign`() {
            assertInstanceOf(GFramedBlock::class.java, GBlockReader.blocks("N-1 G28*63\n").single())
        }

        @Test
        fun `a field after a verified checksum makes it malformed`() {
            val block = block("N1 G28*18 X5\n")

            assertInstanceOf(GMalformedChecksum::class.java, block)
            assertEquals(1, (block as GMalformedChecksum).number.int)
            assertEquals(null, GStrictReader.command(block))
        }

        @Test
        fun `a field after a failed checksum makes it malformed too`() {
            assertInstanceOf(GMalformedChecksum::class.java, block("N1 G28*17 X5\n"))
            assertInstanceOf(GMalformedChecksum::class.java, block("N1G28*50\"s\"\n"))
            assertInstanceOf(GMalformedChecksum::class.java, block("N1 G28*18 ?\n"))
        }

        @Test
        fun `whitespace, a comment and the line break may follow the checksum`() {
            for (text in listOf("N1 G28*18\n", "N1 G28*18 \t\r\n", "N1 G28*18 ; home\n", "N1 G28*18;\n", "N1 G28*18")) {
                assertInstanceOf(GFramedBlock::class.java, block(text), text)
            }
        }

        @Test
        fun `an unframed line is untouched`() {
            assertInstanceOf(GPlainBlock::class.java, block("G1 X-1\n"))
        }
    }

    @Nested
    inner class OneCommandPerLine {

        private fun commands(text: String) =
            GStrictReader.blocks(text).map { b -> GStrictReader.command(b)?.let { render(it) } }.toList()

        @Test
        fun `T heads a command only as the first field`() {
            assertEquals(listOf("T0", "M104 T0 S200", "T1"), commands("T0\nM104T0S200\nN3T1*24\n"))
        }

        @Test
        fun `a later G or M word is a parameter of the first`() {
            val command = GStrictReader.command(GStrictReader.blocks("G28 G0 M105\n").single())!!

            assertEquals(listOf("G0", "M105"), command.params.map { (it as GParameterWord<*>).raw.joinToString("") { t -> t.rawText() } })
        }

        @Test
        fun `an N after the first field is a parameter`() {
            assertEquals(listOf("M110 N7"), commands("N1M110N7*123\n"))
        }

        @Test
        fun `a quoted string with no letter is an unnamed string`() {
            val command = GStrictReader.command(GStrictReader.blocks("M117 \"Hi; there\" ; c\n").single())

            assertEquals(GUnnamedStr(GQuotedString("Hi; there")), command!!.params.single())
        }

        @Test
        fun `a line whose first field is not a command word has none`() {
            assertEquals(listOf(null, null, null, null), commands("X10\nG\nG-1\n\"Hi\" G28\n"))
        }

        @Test
        fun `a line with nothing in it has no command`() {
            assertEquals(listOf(null, null), commands("; just a comment\n\n"))
        }

        @Test
        fun `a line holding anything a command cannot has none`() {
            assertEquals(listOf(null, null, null), commands("G1 X10 ?\nG1 5\nG28 *\n"))
        }
    }

    @Nested
    inner class LineBreakEndsACommand {

        private fun commands(text: String) =
            GStrictReader.blocks(text).map { b -> GStrictReader.command(b)?.let { render(it) } }.toList()

        @Test
        fun `a command the input ends before its line break is none`() {
            assertEquals(listOf(null), commands("G28"))
            assertEquals(listOf("G28", null), commands("G28\nG1 X10"))
        }

        @Test
        fun `a framed command is no exception, though its checksum verifies`() {
            val block = GStrictReader.blocks("N1 G28*18").single()

            assertInstanceOf(GFramedBlock::class.java, block)
            assertEquals(null, GStrictReader.command(block))
        }

        @Test
        fun `a CR LF ends a command as LF does`() {
            assertEquals(listOf("G28", "M105"), commands("G28\r\nM105\r\n"))
        }

        @Test
        fun `a trailing comment is part of the line before its break`() {
            assertEquals(listOf("G28"), commands("G28 ; home\n"))
            assertEquals(listOf(null), commands("G28 ; home"))
        }
    }

    @Nested
    inner class G53 {

        private fun command(text: String) = GStrictReader.command(GStrictReader.blocks(text).single())

        private val g53 = GCommand(GLetter('G'), GInt(53))

        @Test
        fun `G53 alone is a command`() {
            assertEquals(g53, command("G53\n"))
            assertEquals(g53, command("N1 G53*30\n"))
        }

        @Test
        fun `fields after G53 are its parameters, as after any command`() {
            val read = command("G53 G0 X0\n")!!

            assertEquals(g53.head, read.head)
            assertEquals(listOf("G0", "X0"), read.params.map { (it as GParameterWord<*>).raw.joinToString("") { t -> t.rawText() } })
        }

        @Test
        fun `G53 then a move is two commands`() {
            val blocks = GStrictReader.blocks("G53\nG0 X0\n").map { GStrictReader.command(it)?.let { c -> render(c) } }.toList()

            assertEquals(listOf("G53", "G0 X0"), blocks)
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
        GStrictWriter().encode(command).removeSuffix("\n")
}
