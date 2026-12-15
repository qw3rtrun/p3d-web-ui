package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.block.GBlock
import org.qw3rtrun.p3d.g.code.core.block.GBlockReader
import org.qw3rtrun.p3d.g.code.core.block.GCheckSumFailedBlock
import org.qw3rtrun.p3d.g.code.core.block.GFramedBlock
import org.qw3rtrun.p3d.g.code.core.block.GMalformedChecksum
import org.qw3rtrun.p3d.g.code.core.block.GMalformedLineNumber
import org.qw3rtrun.p3d.g.code.core.block.GOrdered
import org.qw3rtrun.p3d.g.code.core.block.valueIndex
import org.qw3rtrun.p3d.g.code.core.command.GCommand
import org.qw3rtrun.p3d.g.code.core.command.GFlagWord
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord
import org.qw3rtrun.p3d.g.code.core.command.GUnnamedStr
import org.qw3rtrun.p3d.g.code.core.command.GWord
import org.qw3rtrun.p3d.g.code.core.command.isCommandLetter
import org.qw3rtrun.p3d.g.code.core.command.isCommandNumber
import org.qw3rtrun.p3d.g.code.core.token.GChecksum
import org.qw3rtrun.p3d.g.code.core.token.GComment
import org.qw3rtrun.p3d.g.code.core.token.GNumber
import org.qw3rtrun.p3d.g.code.core.token.GSeparator
import org.qw3rtrun.p3d.g.code.core.token.GValue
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
 * The strict dialect's reader, STRICT_GCODE_spec.md: characters in, the general token model out,
 * then blocks through the general `GBlockReader`.
 *
 * A separate lexer rather than a mode of `GTokenizer`, so the general dialect keeps accepting what
 * slicers and firmwares write while this one accepts only what it can read in one pass. It differs
 * from `GTokenizer` in three places and is otherwise the same scan:
 *
 * - **Quoted strings escape by a [GStringEscape] mode** (strict spec 4.4), [GStringEscape.NO_ESCAPE]
 *   by default. With none, a string ends at the next `"`, always - `"a""b"` is two strings - and a
 *   `\`, `'` or `*` in it makes it a `GUnknown` that still runs to its closing quote. Marlin's mode
 *   reads `\x` as `x`; RepRapFirmware's reads `""` as `"`, `''` as `'` and `'` before a letter as that
 *   letter lower-cased, which is the one place a scan looks one character past the closing quote. A
 *   line break or the end of input ends an unterminated string as `GUnknown`, leaving the break in the
 *   lookahead, so a string can never carry a block past its line. The token keeps its lexeme, so the
 *   stream re-prints byte for byte in every mode.
 * - **No `( )` comment and no `{ }` expression** - stock Marlin reads neither, so each delimiter is a
 *   one-character `GUnknown`.
 * - **No bare rest-of-line string**, which `GTokenizer` never produced either: here it is the rule,
 *   since a string argument is an unnamed quoted string (`M117 "Hello"`).
 *
 * Whitespace is optional everywhere outside a string or comment, because every token's kind is decided
 * by its first character: `N1G1X10*NN;c` reads as `N1 G1 X10*NN ;c`.
 *
 * **One command per line, ended by its line break**: [command] reads a block's first field as its
 * command and every later field as a parameter of it - `M104 T0` is `M104` with `T0`, `G28 G0` is
 * `G28` with `G0`, `G53 G0 X0` is `G53` with `G0` and `X0`. That is what lets a `T` or a `G` be told
 * apart without knowing any command number. A block the input ends before its line break has no
 * command: the line may have been cut off.
 *
 * Portable-core style (`low-level-protocol-dev`): ASCII predicates spelled out - duplicated from
 * `GTokenizer` deliberately, so a port takes this file whole - and one lookahead slot, written by each
 * scanner exactly once, on the way out.
 *
 * ```
 * GStrictReader.tokens("M117\"Hi\"").toList()   // [GLetter('M'), GInt(117), GQuotedString("Hi")]
 * GStrictReader.tokens("\"a\\\"b\"", GStringEscape.MARLIN_ESCAPE).first()   // string a"b, lexeme "a\"b"
 * GStrictReader.blocks("N1 G28*18\n").first()   // GFramedBlock, number 1
 * ```
 */
object GStrictReader {

    /**
     * Tokenizes a text. Re-iterable: each pass builds its own scanner.
     *
     * @param gcode the text to lex
     * @param escape how quoted strings escape a quote
     * @return the tokens, whose `rawText()` concatenates back to [gcode] byte for byte
     */
    @JvmOverloads
    fun tokens(gcode: CharSequence, escape: GStringEscape = GStringEscape.NO_ESCAPE): Sequence<GToken> =
        Sequence { GStrictTokenizerIterator(gcode.iterator(), escape) }

    /**
     * Tokenizes a bare character iterator. Single-use, because the source is.
     *
     * @param gcode the characters to lex, consumed as the tokens are read
     * @param escape how quoted strings escape a quote
     * @return an iterator of tokens over [gcode]
     */
    @JvmOverloads
    fun tokens(gcode: Iterator<Char>, escape: GStringEscape = GStringEscape.NO_ESCAPE): Iterator<GToken> =
        GStrictTokenizerIterator(gcode, escape)

    /**
     * The whole read pipeline: text in, classified blocks out, through the general `GBlockReader`.
     * Re-iterable, like [tokens].
     *
     * Two framing rules are narrower here than in the general reader, which keeps Marlin's own
     * tolerance (GCODE_spec.md 7.1):
     *
     * - **the line number is unsigned** (strict spec 8.1): `N-1` or `N+1` makes the block a
     *   `GMalformedLineNumber`, which names no line, so nobody asks for it again by that number;
     * - **the checksum is the last field** (strict spec 8.2): anything but whitespace, a comment or
     *   the line break after its value makes the block a `GMalformedChecksum`, whether the checksum
     *   verified or not - `N1 G28*18 X5` would otherwise read as a verified `G28` with `X5` dropped.
     *
     * ```
     * GStrictReader.blocks("N-1 G28*99\n").first()     // GMalformedLineNumber
     * GStrictReader.blocks("N1 G28*18 X5\n").first()   // GMalformedChecksum, number 1
     * ```
     *
     * @param gcode the text to read
     * @param escape how quoted strings escape a quote
     * @return the blocks, each reproducing its own bytes
     */
    @JvmOverloads
    fun blocks(gcode: CharSequence, escape: GStringEscape = GStringEscape.NO_ESCAPE): Sequence<GBlock> =
        Sequence { GStrictBlockIterator(GBlockReader(GStrictTokenizerIterator(gcode.iterator(), escape))) }

    /**
     * The command of a block's line, by spec 11's rule: the first field is the command word - `G`, `M`
     * or `T` with a spec 4.1 number - and every later field is a parameter of it, a later `G0`, `M105`
     * or `T0` included, with no exception for `G53`. A quoted string with no letter in front of it is
     * an unnamed string.
     *
     * Reads [GBlock.body], so a framed block's `N` and `*` fields are not fields here. Null when there
     * is no command: no field at all, a first field that is not a command word, anything a line cannot
     * hold - a `GUnknown`, a stray number, a `*` - or **no line break at the end of the block**. Spec
     * 11 ends every command with its line break, so a block the input stops in the middle of is not
     * read as a command, however complete it looks.
     *
     * ```
     * GStrictReader.command(GStrictReader.blocks("G28 G0 X0\n").first())   // G28 with parameters G0, X0
     * GStrictReader.command(GStrictReader.blocks("G28").first())            // null - no line break
     * GStrictReader.command(GStrictReader.blocks("X10\n").first())          // null
     * ```
     *
     * @param block a block this reader read
     * @return its command, or null
     */
    fun command(block: GBlock): GCommand? {
        if (block.raw.lastOrNull() !is GLineBreak) return null // spec 11: a command ends with its line break
        val tokens = block.body
        var head: GParameterWord<GNumber>? = null
        val params = ArrayList<GWord>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            if (token is GSeparator || token is GComment) {
                i++
                continue
            }
            if (token is GLetter) {
                val j = tokens.valueIndex(i)
                if (head == null) {
                    val number = if (j < 0) null else tokens[j]
                    if (number !is GNumber || !isCommandLetter(token.letter, true) || !isCommandNumber(number.lexeme)) {
                        return null
                    }
                    head = GParameterWord(token, number, tokens.subList(i, j + 1))
                    i = j + 1
                } else if (j < 0) {
                    params.add(GFlagWord(token))
                    i++
                } else {
                    params.add(GParameterWord(token, tokens[j] as GValue, tokens.subList(i, j + 1)))
                    i = j + 1
                }
                continue
            }
            if (head != null && token is GQuotedString) {
                params.add(GUnnamedStr(token))
                i++
                continue
            }
            return null
        }
        return head?.let { GCommand(it, params) }
    }
}

/**
 * The general reader's blocks, narrowed to strict spec 8.1-8.2 (see [GStrictReader.blocks]): a signed
 * line number and a field after the checksum are framing errors here.
 */
private class GStrictBlockIterator(private val blocks: Iterator<GBlock>) : Iterator<GBlock> {

    override fun hasNext() = blocks.hasNext()

    override fun next(): GBlock {
        val block = blocks.next()
        if (block !is GOrdered) return block
        val sign = block.number.lexeme[0]
        if (sign == '-' || sign == '+') return GMalformedLineNumber(block.raw) // spec 8.1: unsigned
        if (block !is GFramedBlock && block !is GCheckSumFailedBlock) return block

        val raw = block.raw
        var star = -1
        for (i in raw.indices) if (raw[i] == GChecksum) star = i // spec 8.2: the last '*'
        for (i in raw.valueIndex(star) + 1 until raw.size) {
            val token = raw[i]
            if (token !is GSeparator && token !is GComment) return GMalformedChecksum(block.number, raw)
        }
        return block
    }
}

private fun isDigit(c: Char) = c >= '0' && c <= '9'
private fun isUpper(c: Char) = c >= 'A' && c <= 'Z'
private fun isLower(c: Char) = c >= 'a' && c <= 'z'
private fun isLetter(c: Char) = isUpper(c) || isLower(c)
private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r'
private fun asciiLower(c: Char) = if (isUpper(c)) (c.code + 32).toChar() else c

internal class GStrictTokenizerIterator(
    private val chars: Iterator<Char>,
    private val escape: GStringEscape = GStringEscape.NO_ESCAPE,
) : Iterator<GToken> {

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
        val text = StringBuilder()
        var valid = true
        var current = read()

        while (true) {
            if (current == null || current == '\n' || current == '\r') {
                ch = current // spec 11: a string never crosses a line end
                return GUnknown(raw.toString())
            }
            raw.append(current)
            if (current == '"') {
                if (escape != GStringEscape.REPRAP_ESCAPE) {
                    current = null
                    break
                }
                val next = read()
                if (next != '"') { // strict spec 4.4: a lone quote closes; "" is one quote
                    current = next
                    break
                }
                raw.append(next)
                text.append('"')
            } else if (current == '\\' && escape == GStringEscape.MARLIN_ESCAPE) {
                val next = read()
                if (next == null || next == '\n' || next == '\r') {
                    ch = next
                    return GUnknown(raw.toString())
                }
                raw.append(next)
                if (next == '*') valid = false // strict spec 4.4: Marlin ends the line at it, escaped or not
                text.append(next)
            } else if (current == '\'' && escape == GStringEscape.REPRAP_ESCAPE) {
                val next = read()
                if (next == '\'') { // strict spec 4.4: '' is one ', 'x is x lower-cased
                    raw.append(next)
                    text.append('\'')
                } else if (next != null && isLetter(next)) {
                    raw.append(next)
                    text.append(asciiLower(next))
                } else {
                    text.append('\'')
                    current = next
                    continue
                }
            } else {
                when (escape) { // strict spec 4.4: what each mode leaves out of a string
                    GStringEscape.NO_ESCAPE -> if (current == '\\' || current == '\'' || current == '*') valid = false
                    GStringEscape.MARLIN_ESCAPE -> if (current == '*') valid = false
                    GStringEscape.REPRAP_ESCAPE -> if (current < ' ' || current.code == 0x7F) valid = false
                }
                text.append(current)
            }
            current = read()
        }
        ch = current

        if (!valid) return GUnknown(raw.toString())
        return GQuotedString(text.toString(), raw.toString())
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
