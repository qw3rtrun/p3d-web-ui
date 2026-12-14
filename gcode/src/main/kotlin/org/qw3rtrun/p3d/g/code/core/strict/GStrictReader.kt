package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.block.GBlock
import org.qw3rtrun.p3d.g.code.core.block.GBlockReader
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
 * by its first character: `N1G1X10*NN;c` reads as `N1 G1 X10*NN ;c`.
 *
 * **One command per line**: [line] reads a block's first field as its command and every later field
 * as a parameter of it - `M104 T0` is `M104` with `T0`, `G28 G0` is `G28` with `G0`. That is Marlin's
 * reading, which executes only a line's first command, and it is what lets a `T` or a `G` be told apart
 * without knowing any command number. The one exception is `G53`, which Marlin chains: `G53 G0 X0` is
 * a [GStrictLine] of `G53` and the chained `G0 X0`.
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

    /**
     * The command of a block's line, by spec 11's rule: the first field is the command word - `G`, `M`
     * or `T` with a spec 4.1 number - and every later field is a parameter of it, a later `G0`, `M105`
     * or `T0` included. A quoted string with no letter in front of it is an unnamed string.
     *
     * The one exception is `G53`, which Marlin chains (see [GStrictLine]): the command word right after
     * it starts the chained command, whose later fields are its own parameters. `G53` takes no
     * parameters, since `chain()` reads whatever follows it as the next command.
     *
     * Reads [GBlock.body], so a framed block's `N` and `*` fields are not fields here. Null when there
     * is no command - no field at all, or a first field that is not a command word - and when the body
     * holds anything a line cannot: a `GUnknown`, a stray number, a `*`, a parameter on `G53`, or a
     * chained `G53`.
     *
     * ```
     * GStrictReader.line(GStrictReader.blocks("G28 G0 X0").first())   // G28 with parameters G0, X0
     * GStrictReader.line(GStrictReader.blocks("G53 G0 X0").first())   // G53, chaining G0 X0
     * GStrictReader.line(GStrictReader.blocks("X10").first())         // null
     * ```
     *
     * @param block a block this reader read
     * @return its line, or null
     */
    fun line(block: GBlock): GStrictLine? {
        val tokens = block.body
        var prefix: GCommand? = null
        var head: GParameterWord<GNumber>? = null
        var params = ArrayList<GWord>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            if (token is GSeparator || token is GComment) {
                i++
                continue
            }
            // spec 11: right after G53, chain() reads the next command - G53 has no parameters
            val chaining = head != null && prefix == null && params.isEmpty() && isChainPrefix(head)
            if (token is GLetter) {
                val j = tokens.valueIndex(i)
                val number = if (j < 0) null else tokens[j]
                val commandWord = number is GNumber && isCommandLetter(token.letter, true) &&
                    isCommandNumber(number.lexeme)
                if (head == null || chaining) {
                    if (!commandWord) return null
                    if (head != null) prefix = GCommand(head, params)
                    head = GParameterWord(token, number as GNumber, tokens.subList(i, j + 1))
                    params = ArrayList()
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
            if (head != null && !chaining && token is GQuotedString) {
                params.add(GUnnamedStr(token))
                i++
                continue
            }
            return null
        }
        if (head == null) return null
        val command = GCommand(head, params)
        if (prefix == null) return GStrictLine(command)
        if (isChainPrefix(head)) return null // spec 11: a chain is one level deep
        return GStrictLine(prefix, command)
    }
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
