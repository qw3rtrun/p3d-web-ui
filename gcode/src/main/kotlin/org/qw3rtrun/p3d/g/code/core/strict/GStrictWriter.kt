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
import org.qw3rtrun.p3d.g.code.core.command.GWord
import org.qw3rtrun.p3d.g.code.core.command.isCommandLetter
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GNumber
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GValue

/**
 * The strict dialect's writer, GCODE_spec.md section 11: the same commands and drafts `GEncoder`
 * takes, written so [GStrictReader] reads them back as the same fields.
 *
 * Two settings:
 *
 * - [noWhitespace]. Off, the bytes are `GEncoder`'s - a single space between words, after the line
 *   number and before a trailing comment. On, there is no separator at all: `N1G1X10Y-2.5F300*120;c`.
 *   Both read back identically, because in this dialect every token's kind is decided by its first
 *   character; the checksum differs, because it covers the bytes as sent (spec 8.3).
 * - [oneCommandPerLine], on by default because Marlin executes only the first command of a line.
 *   Each command of a draft goes on its own line; [frame] numbers them consecutively from the number
 *   it is given, each with its own checksum in the caller's algorithm, and puts a trailing comment
 *   after the last one. The caller's line counter must then advance by the number of commands. Off,
 *   the commands share one line and one frame, as in `GEncoder`.
 *
 * **It refuses, with `IllegalArgumentException`, what the dialect cannot carry** - programmer error,
 * since a draft is built rather than read:
 *
 * - a bare string (`GUnquotedString`) or an expression, anywhere;
 * - a quoted string holding `"`, `\`, CR or LF - the dialect has no escape;
 * - a flag directly before an unnamed string: `M32 P "f"` reads back as `P` with the value `"f"`,
 *   separator or not, since spec 2.1 lets a space stand between a letter and its value;
 * - with [oneCommandPerLine] off, a `T` command that is not the line's first, which the reader takes
 *   as a parameter (spec 4.1);
 * - an inline comment, a tail comment that is not the last part, or one holding CR or LF or opening
 *   with anything but `;`.
 *
 * [frame] over a `String` takes the payload verbatim and checks nothing, as `GEncoder.frame` does; with
 * [noWhitespace] the payload must start with a letter, or it fuses with the line number.
 *
 * ```
 * GStrictWriter(noWhitespace = true).frame(1, GCommand(GLetter('G'), GInt(28)))   // "N1G28*50"
 * GStrictWriter().frame(1, GCommand(GLetter('G'), GInt(28)))                      // "N1 G28*18"
 * ```
 *
 * @property noWhitespace whether to write no separator at all, rather than one space
 * @property oneCommandPerLine whether each command of a draft goes on its own line
 */
class GStrictWriter(val noWhitespace: Boolean = false, val oneCommandPerLine: Boolean = true) {

    /**
     * One command as text, without a terminator.
     *
     * @param command the command to write
     * @return its bytes
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(command: GCommand): String {
        val out = StringBuilder()
        appendCommand(out, command, true)
        return out.toString()
    }

    /**
     * A whole block, unframed and without a terminator.
     *
     * @param draft the block's parts, in order
     * @return its bytes
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(draft: GBlockDraft): String {
        val out = StringBuilder()
        val payloadEnd = payloadEnd(draft)
        appendPayload(out, draft, payloadEnd)
        appendComment(out, draft, payloadEnd)
        return out.toString()
    }

    /**
     * A framed block around one command: `N<number><payload>*<checksum>`, spec 7-8.
     *
     * @param number the line number
     * @param command the command to frame
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed block, without a terminator
     * @throws IllegalArgumentException when the dialect cannot carry the command
     */
    fun frame(number: Int, command: GCommand, checksum: CheckSumCalculator = XorCheckSum()): String =
        frame(number, encode(command), checksum)

    /**
     * A framed block from a whole draft - with [oneCommandPerLine], one framed line per command,
     * numbered from [number] and joined by `\n`. A trailing comment goes after the last checksum and
     * outside it; a draft that is only a comment comes back unframed.
     *
     * ```
     * GStrictWriter().frame(1, GBlockDraft(g28, m105))   // "N1 G28*18\nN2 M105*37"
     * ```
     *
     * @param number the line number of the first line
     * @param draft the block's parts, in order
     * @param checksum a fresh calculator for the first line; the others get a fresh one of the same algorithm
     * @return the framed lines, without a final terminator
     * @throws IllegalArgumentException when the dialect cannot carry the draft
     */
    fun frame(number: Int, draft: GBlockDraft, checksum: CheckSumCalculator = XorCheckSum()): String {
        val payloadEnd = payloadEnd(draft)
        if (payloadEnd == 0) return encode(draft)

        val out = StringBuilder()
        if (oneCommandPerLine) {
            var calculator = checksum
            for (i in 0 until payloadEnd) {
                if (i > 0) out.append('\n')
                val line = StringBuilder()
                appendCommand(line, draft.parts[i] as GCommand, true)
                val lexeme = frameLine(out, number + i, line.toString(), calculator)
                // spec 8.1: the width the first line was written in names the algorithm for the rest
                calculator = checkSumCalculatorFor(lexeme)!!
            }
        } else {
            val payload = StringBuilder()
            appendPayload(payload, draft, payloadEnd)
            frameLine(out, number, payload.toString(), checksum)
        }
        appendComment(out, draft, payloadEnd)
        return out.toString()
    }

    /**
     * The framer over rendered bytes: `N<number>`, the separator, [payload], then `*` and the checksum
     * of everything before it (spec 8.3). [payload] is neither checked nor parsed.
     *
     * @param number the line number
     * @param payload the block's bytes as they are to be sent
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed block, without a terminator
     */
    fun frame(number: Int, payload: String, checksum: CheckSumCalculator = XorCheckSum()): String {
        val out = StringBuilder(payload.length + 18)
        frameLine(out, number, payload, checksum)
        return out.toString()
    }

    /** Appends one framed line to [out] and returns its checksum's lexeme. */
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

    private fun appendPayload(out: StringBuilder, draft: GBlockDraft, end: Int) {
        for (i in 0 until end) {
            if (i > 0 && oneCommandPerLine) out.append('\n') else if (i > 0) separate(out)
            appendCommand(out, draft.parts[i] as GCommand, i == 0 || oneCommandPerLine)
        }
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

    private fun appendCommand(out: StringBuilder, command: GCommand, first: Boolean) {
        val head = command.head
        val letter = head.id
        require(first || letter !is GLetter || isCommandLetter(letter.letter, false)) {
            "spec 11: ${letter.name} heads a command only at the start of a block"
        }
        out.append(letter.rawText()).append(value(head.value))

        val params = command.params
        for (i in params.indices) {
            val word = params[i]
            require(!(word is GUnnamedStr && i > 0 && params[i - 1] is GFlagWord)) {
                "spec 11: a flag before an unnamed string reads back as its value"
            }
            separate(out)
            appendWord(out, word)
        }
    }

    private fun appendWord(out: StringBuilder, word: GWord) {
        when (word) {
            is GParameterWord<*> -> out.append(word.id.rawText()).append(value(word.value))
            is GFlagWord -> out.append(word.id.rawText())
            is GUnnamedStr -> out.append(value(word.str))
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
