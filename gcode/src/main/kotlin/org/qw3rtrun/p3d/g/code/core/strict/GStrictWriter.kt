package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.block.CheckSumCalculator
import org.qw3rtrun.p3d.g.code.core.block.XorCheckSum
import org.qw3rtrun.p3d.g.code.core.block.checkSumCalculatorFor
import org.qw3rtrun.p3d.g.code.core.command.GBlockDraft
import org.qw3rtrun.p3d.g.code.core.command.GCommand
import org.qw3rtrun.p3d.g.code.core.command.GCommentPart
import org.qw3rtrun.p3d.g.code.core.command.GFlagWord
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord
import org.qw3rtrun.p3d.g.code.core.command.GUnnamedStr
import org.qw3rtrun.p3d.g.code.core.command.isCommandLetter
import org.qw3rtrun.p3d.g.code.core.command.isCommandNumber
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GNumber
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GValue

/**
 * The strict dialect's writer, GCODE_spec.md section 11: the same commands and drafts `GEncoder`
 * takes, plus a [GStrictLine], written so that `GStrictReader.line` reads each line back as what it was
 * written from.
 *
 * **One command per line, always** - spec 11's rule that a line's first field is its command and
 * every later field, `G0` and `T0` included, a parameter of it. A draft holding two commands is two
 * lines: [frame] numbers them consecutively from the number it is given, each with its own checksum,
 * and puts a trailing comment after the last. The caller's line counter then advances by the number
 * of commands. The one line that carries two commands is a [GStrictLine] whose `G53` chains another:
 * `G53 G0 X0` moves once in machine coordinates, while the draft `[G53, G0 X0]` - two lines - switches
 * to them for good and then moves. Neither form is turned into the other.
 *
 * [noWhitespace] is the one setting. Off, the bytes are `GEncoder`'s - a single space between words,
 * after the line number and before a trailing comment. On, there is no separator at all:
 * `N1G1X10Y-2.5F300*120;c`. Both read back identically, because every token's kind is decided by its
 * first character; the checksum differs, because it covers the bytes as sent (spec 8.3).
 *
 * The first line uses the caller's calculator; every later line a fresh one of the algorithm the
 * first line's checksum width names (`checkSumCalculatorFor`, spec 8.1), since a calculator carries
 * one line's state.
 *
 * **It refuses, with `IllegalArgumentException`, what the dialect cannot carry** - programmer error,
 * since a draft is built rather than read:
 *
 * - a command word that is not `G`, `M` or `T` with a spec 4.1 number - it would not read back as one;
 * - a `G53` with parameters, which `chain()` would read as the next command; a chain after anything
 *   but `G53`; a chained `G53`;
 * - a bare string (`GUnquotedString`) or an expression, anywhere;
 * - a quoted string holding `"`, `\`, CR or LF - the dialect has no escape;
 * - a flag directly before an unnamed string: `M32 P "f"` reads back as `P` with the value `"f"`,
 *   separator or not, since spec 2.1 lets a space stand between a letter and its value;
 * - an inline comment, a tail comment that is not the last part, or one holding CR or LF or opening
 *   with anything but `;`.
 *
 * [frame] over a `String` takes the payload verbatim and checks nothing, as `GEncoder.frame` does; with
 * [noWhitespace] the payload must start with a letter, or it fuses with the line number.
 *
 * ```
 * GStrictWriter(noWhitespace = true).frame(1, GCommand(GLetter('G'), GInt(28)))   // "N1G28*50"
 * GStrictWriter().frame(1, GBlockDraft(g28, m105))                                // "N1 G28*18\nN2 M105*37"
 * ```
 *
 * @property noWhitespace whether to write no separator at all, rather than one space
 */
class GStrictWriter(val noWhitespace: Boolean = false) {

    /**
     * One command as one line of text, without a terminator.
     *
     * @param command the command to write
     * @return its bytes
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(command: GCommand): String {
        val out = StringBuilder()
        appendCommand(out, command)
        return out.toString()
    }

    /**
     * One line as text - its command, and the command `G53` chains, if any - without a terminator.
     *
     * ```
     * GStrictWriter().encode(GStrictLine(g53, g0))   // "G53 G0 X0" - the move alone in machine space
     * ```
     *
     * @param line the line to write
     * @return its bytes
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(line: GStrictLine): String {
        val out = StringBuilder()
        appendLine(out, line)
        return out.toString()
    }

    /**
     * One line, framed: `N<number><line>*<checksum>`, a chained command inside the same frame.
     *
     * @param number the line number
     * @param line the line to frame
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed line, without a terminator
     * @throws IllegalArgumentException when the dialect cannot carry the line
     */
    fun frame(number: Int, line: GStrictLine, checksum: CheckSumCalculator = XorCheckSum()): String =
        frame(number, encode(line), checksum)

    /**
     * A draft as unframed lines, one per command, joined by `\n`, with a trailing comment on the last.
     *
     * @param draft the block's parts, in order
     * @return its bytes, without a final terminator
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(draft: GBlockDraft): String {
        val end = payloadEnd(draft)
        val out = StringBuilder()
        for (i in 0 until end) {
            if (i > 0) out.append('\n')
            appendCommand(out, draft.parts[i] as GCommand)
        }
        appendComment(out, draft, end)
        return out.toString()
    }

    /**
     * One command, framed: `N<number><command>*<checksum>`, spec 7-8.
     *
     * @param number the line number
     * @param command the command to frame
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed line, without a terminator
     * @throws IllegalArgumentException when the dialect cannot carry the command
     */
    fun frame(number: Int, command: GCommand, checksum: CheckSumCalculator = XorCheckSum()): String =
        frame(number, encode(command), checksum)

    /**
     * A draft, framed: one line per command, numbered from [number] and joined by `\n`. A trailing
     * comment goes after the last checksum and outside it; a draft that is only a comment comes back
     * unframed.
     *
     * ```
     * GStrictWriter().frame(1, GBlockDraft(g28, m105))   // "N1 G28*18\nN2 M105*37"
     * ```
     *
     * @param number the line number of the first line
     * @param draft the block's parts, in order
     * @param checksum a fresh calculator for the first line; later lines get a fresh one of its algorithm
     * @return the framed lines, without a final terminator
     * @throws IllegalArgumentException when the dialect cannot carry the draft
     */
    fun frame(number: Int, draft: GBlockDraft, checksum: CheckSumCalculator = XorCheckSum()): String {
        val end = payloadEnd(draft)
        val out = StringBuilder()
        var calculator = checksum
        for (i in 0 until end) {
            if (i > 0) out.append('\n')
            val line = StringBuilder()
            appendCommand(line, draft.parts[i] as GCommand)
            val lexeme = frameLine(out, number + i, line.toString(), calculator)
            calculator = checkSumCalculatorFor(lexeme)!! // spec 8.1: the width names the algorithm
        }
        appendComment(out, draft, end)
        return out.toString()
    }

    /**
     * The framer over rendered bytes: `N<number>`, the separator, [payload], then `*` and the checksum
     * of everything before it (spec 8.3). [payload] is neither checked nor parsed.
     *
     * @param number the line number
     * @param payload the line's bytes as they are to be sent
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed line, without a terminator
     */
    fun frame(number: Int, payload: String, checksum: CheckSumCalculator = XorCheckSum()): String {
        val out = StringBuilder(payload.length + 18)
        frameLine(out, number, payload, checksum)
        return out.toString()
    }

    private fun frameLine(out: StringBuilder, number: Int, payload: String, checksum: CheckSumCalculator): String {
        val start = out.length
        out.append('N').append(number)
        if (!noWhitespace) out.append(' ')
        out.append(payload)
        for (j in start until out.length) checksum.add(out[j]) // spec 8.3: N through the payload
        val lexeme = checksum.get().lexeme
        out.append('*').append(lexeme)
        return lexeme
    }

    /** The index past the last command; every part from there on must be the one trailing comment. */
    private fun payloadEnd(draft: GBlockDraft): Int {
        val parts = draft.parts
        var end = 0
        for (i in parts.indices) if (parts[i] is GCommand) end = i + 1
        require(parts.size - end <= 1) { "spec 11: at most one comment, and only after the last command" }
        for (i in 0 until end) require(parts[i] is GCommand) { "spec 11: a comment only after the last command" }
        return end
    }

    private fun appendComment(out: StringBuilder, draft: GBlockDraft, payloadEnd: Int) {
        if (payloadEnd == draft.parts.size) return
        val comment = (draft.parts[payloadEnd] as GCommentPart).comment
        require(comment is GTailComment) { "spec 11: no inline comment" }
        require(comment.key == ";") { "spec 11: a tail comment opens with ';'" }
        val text = comment.string
        for (j in 0 until text.length) {
            require(text[j] != '\n' && text[j] != '\r') { "spec 11: a comment ends at the line" }
        }
        if (payloadEnd > 0) separate(out)
        out.append(';').append(text)
    }

    private fun appendLine(out: StringBuilder, line: GStrictLine) {
        appendCommand(out, line.command)
        val chained = line.chained ?: return
        require(isChainPrefix(line.command.head)) { "spec 11: only G53 chains a command" }
        require(!isChainPrefix(chained.head)) { "spec 11: a chain is one level deep" }
        separate(out)
        appendCommand(out, chained)
    }

    private fun appendCommand(out: StringBuilder, command: GCommand) {
        val head = command.head
        val letter = head.id
        require(letter is GLetter && isCommandLetter(letter.letter, true) && isCommandNumber(head.value.lexeme)) {
            "spec 11: a line starts with a G, M or T command word, not ${letter.rawText()}${head.value.rawText()}"
        }
        require(!isChainPrefix(head) || command.params.isEmpty()) {
            "spec 11: G53 takes no parameters - chain() reads what follows it as the next command"
        }
        out.append(letter.rawText()).append(head.value.lexeme)

        val params = command.params
        for (i in params.indices) {
            val word = params[i]
            require(!(word is GUnnamedStr && i > 0 && params[i - 1] is GFlagWord)) {
                "spec 11: a flag before an unnamed string reads back as its value"
            }
            separate(out)
            when (word) {
                is GParameterWord<*> -> out.append(word.id.rawText()).append(value(word.value))
                is GFlagWord -> out.append(word.id.rawText())
                is GUnnamedStr -> out.append(value(word.str))
            }
        }
    }

    private fun value(value: GValue): String {
        if (value is GNumber) return value.rawText()
        require(value is GQuotedString) { "spec 11: only numbers and quoted strings, not ${value.rawText()}" }
        val text = value.string
        for (j in 0 until text.length) {
            val c = text[j]
            require(c != '"' && c != '\\' && c != '\n' && c != '\r') { "spec 11: a string cannot hold '$c'" }
        }
        return value.rawText()
    }

    private fun separate(out: StringBuilder) {
        if (!noWhitespace) out.append(' ')
    }
}
