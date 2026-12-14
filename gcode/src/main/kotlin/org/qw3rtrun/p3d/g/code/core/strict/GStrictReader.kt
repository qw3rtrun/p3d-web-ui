package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.block.GBlock
import org.qw3rtrun.p3d.g.code.core.block.GBlockReader
import org.qw3rtrun.p3d.g.code.core.token.GChecksum
import org.qw3rtrun.p3d.g.code.core.token.GFloat
import org.qw3rtrun.p3d.g.code.core.token.GInt
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GLineBreak
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GSpace
import org.qw3rtrun.p3d.g.code.core.token.GTab
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GToken
import org.qw3rtrun.p3d.g.code.core.token.GUnknown
import java.math.BigDecimal

/**
 * The strict dialect's reader, GCODE_spec.md section 11: characters in, the general token model out,
 * then blocks through the general `GBlockReader`.
 *
 * A separate lexer rather than a mode of `GTokenizer`, so the general dialect keeps accepting what
 * slicers and firmwares write while this one accepts only what it can read in one pass. It differs
 * from `GTokenizer` in three places and is otherwise the same scan:
 *
 * - **Quoted strings end at the next `"`, always.** Content may not hold `\`, CR or LF, so neither
 *   Marlin's `\"` nor RepRapFirmware's `""` is an escape and the closing quote needs no lookahead:
 *   `"a""b"` is two strings. A `\` makes the string a `GUnknown` that still runs to its closing quote;
 *   a line break or the end of input ends an unterminated one as `GUnknown`, leaving the break in the
 *   lookahead, so a string can never carry a block past its line.
 * - **No `( )` comment and no `{ }` expression** - stock Marlin reads neither, so each delimiter is a
 *   one-character `GUnknown`.
 * - **No bare rest-of-line string**, which `GTokenizer` never produced either: here it is the rule,
 *   since a string argument is an unnamed quoted string (`M117 "Hello"`).
 *
 * Whitespace is optional everywhere outside a string or comment, because every token's kind is decided
 * by its first character: `N1G1X10*NN;c` reads as `N1 G1 X10*NN ;c`. `T` heading a command only at
 * the start of a line is `isCommandLetter`'s rule, applied above this layer as for the general dialect.
 *
 * Portable-core style (`low-level-protocol-dev`): ASCII predicates spelled out - duplicated from
 * `GTokenizer` deliberately, so a port takes this file whole - and one lookahead slot, written by each
 * scanner exactly once, on the way out.
 *
 * ```
 * GStrictReader.tokens("M117\"Hi\"").toList()   // [GLetter('M'), GInt(117), GQuotedString("Hi")]
 * GStrictReader.blocks("N1G28*50\n").first()    // GFramedBlock, number 1
 * ```
 */
object GStrictReader {

    /**
     * Tokenizes a text. Re-iterable: each pass builds its own scanner.
     *
     * @param gcode the text to lex
     * @return the tokens, whose `rawText()` concatenates back to [gcode] byte for byte
     */
    fun tokens(gcode: CharSequence): Sequence<GToken> = Sequence { GStrictTokenizerIterator(gcode.iterator()) }

    /**
     * Tokenizes a bare character iterator. Single-use, because the source is.
     *
     * @param gcode the characters to lex, consumed as the tokens are read
     * @return an iterator of tokens over [gcode]
     */
    fun tokens(gcode: Iterator<Char>): Iterator<GToken> = GStrictTokenizerIterator(gcode)

    /**
     * The whole read pipeline: text in, classified blocks out, through the general `GBlockReader`.
     * Re-iterable, like [tokens].
     *
     * @param gcode the text to read
     * @return the blocks, each reproducing its own bytes
     */
    fun blocks(gcode: CharSequence): Sequence<GBlock> =
        Sequence { GBlockReader(GStrictTokenizerIterator(gcode.iterator())) }
}

private fun isDigit(c: Char) = c >= '0' && c <= '9'
private fun isUpper(c: Char) = c >= 'A' && c <= 'Z'
private fun isLower(c: Char) = c >= 'a' && c <= 'z'
private fun isLetter(c: Char) = isUpper(c) || isLower(c)
private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r'

internal class GStrictTokenizerIterator(private val chars: Iterator<Char>) : Iterator<GToken> {

    private var ch: Char? = null

    override fun hasNext() = ch != null || chars.hasNext()

    override fun next(): GToken {
        if (!hasNext()) throw NoSuchElementException("no more tokens")
        val c = ch ?: chars.next()
        ch = null
        return when {
            isSpace(c) -> space(c)
            isLetter(c) -> GLetter(c)
            isDigit(c) || c == '.' || c == '-' || c == '+' -> number(c)
            c == '"' -> string()
            c == ';' -> tailComment()
            c == '*' -> GChecksum
            else -> GUnknown(c)
        }
    }

    private fun read(): Char? = if (chars.hasNext()) chars.next() else null

    private fun space(current: Char): GToken {
        if (current == ' ') return GSpace
        if (current == '\t') return GTab
        if (current == '\n') return GLineBreak()
        val next = read()
        if (next == '\n') return GLineBreak("\r\n")
        ch = next // spec 1.2: a lone CR is not a terminator
        return GUnknown('\r')
    }

    private fun number(start: Char): GToken {
        val raw = StringBuilder()
        var dots = 0
        var digits = 0
        var current: Char? = start

        if (current == '+' || current == '-') {
            raw.append(current)
            current = read()
            if (current == null || !(isDigit(current) || current == '.')) {
                ch = current
                return GUnknown(raw.toString())
            }
        }

        while (current != null) {
            if (isDigit(current)) digits++ else if (current == '.') dots++ else break
            raw.append(current)
            current = read()
        }
        ch = current

        val text = raw.toString()
        if (digits == 0 || dots > 1) return GUnknown(text) // spec 3.1: one digit, one point at most
        if (dots == 1) return GFloat(BigDecimal(text), text)
        val int = text.toIntOrNull() ?: return GUnknown(text)
        return GInt(int, text)
    }

    private fun string(): GToken {
        val raw = StringBuilder().append('"')
        var valid = true
        var current = read()

        while (current != null && current != '"' && current != '\n' && current != '\r') {
            if (current == '\\') valid = false // spec 11: no escapes, so no backslash
            raw.append(current)
            current = read()
        }

        if (current != '"') {
            ch = current // spec 11: a string never crosses a line end
            return GUnknown(raw.toString())
        }
        raw.append('"')
        if (!valid) return GUnknown(raw.toString())
        return GQuotedString(raw.substring(1, raw.length - 1))
    }

    private fun tailComment(): GToken {
        val text = StringBuilder()
        var current = read()
        while (current != null && current != '\n' && current != '\r') {
            text.append(current)
            current = read()
        }
        ch = current
        return GTailComment(text.toString())
    }
}
