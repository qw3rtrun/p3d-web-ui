package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.block.CheckSumCalculator
import org.qw3rtrun.p3d.g.code.core.block.GPlainBlock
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
import org.qw3rtrun.p3d.g.code.core.token.GComment
import org.qw3rtrun.p3d.g.code.core.token.GInt
import org.qw3rtrun.p3d.g.code.core.token.GLetter
import org.qw3rtrun.p3d.g.code.core.token.GNumber
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString
import org.qw3rtrun.p3d.g.code.core.token.GTailComment
import org.qw3rtrun.p3d.g.code.core.token.GValue

/**
 * The strict dialect's writer, STRICT_GCODE_spec.md: the same commands and drafts `GEncoder`
 * takes, written so that `GStrictReader.command` reads each line back as the command it was written
 * from.
 *
 * **Every command is one line, ended by `\n`** - spec 11's syntax rule, the last command included. A
 * line's first field is its command and every later field, `G0` and `T0` included, a parameter of it.
 * A draft holding two commands is two lines: [frame] numbers them consecutively from the number it is
 * given, each with its own checksum, and puts a trailing comment on the last, before its `\n`. The
 * caller's line counter then advances by the number of commands. Every output, unframed or framed,
 * ends with `\n`, so outputs concatenate into a valid text.
 *
 * [noWhitespace] picks the separator. Off, the bytes are `GEncoder`'s - a single space between words,
 * after the line number and before a trailing comment. On, there is no separator between words:
 * `N1 G1X10Y-2.5F300*88;c`. Both read back identically, because every token's kind is decided by its
 * first character; the checksum differs, because it covers the bytes as sent (spec 8.3). One space
 * always stands between two quoted strings, so no mode writes `"a""b"`, which RepRapFirmware reads as
 * the one string `a"b`.
 *
 * [escape] picks how a string carries the characters that would end it, strict spec 4.4
 * ([GStringEscape]). [GStringEscape.NO_ESCAPE], the default, writes a string's content as it is and
 * refuses any `"`, `\`, `'` or `*` in it; Marlin's mode writes `\"` and `\\`, RepRapFirmware's `""`
 * and `''`. The string is rendered from its content, never from the lexeme a value was read with.
 *
 * [spaceAfterLineNumber] keeps the one space after `N<n>` when [noWhitespace] is on, and is on by
 * default. Marlin finds the command of a line it writes to the card (`M28`, `M928`) at the first space
 * after the `N`: with none at all it crashes, and with the first space later in the line it saves only
 * what follows that space (qw3rtrun/Marlin#2). Turn it off only for a firmware known to read
 * `N1G28*50` everywhere. Off [noWhitespace], the space is always written.
 *
 * The first line uses the caller's calculator; every later line a fresh one of the algorithm the
 * first line's checksum width names (`checkSumCalculatorFor`, spec 8.1), since a calculator carries
 * one line's state.
 *
 * **It refuses, with `IllegalArgumentException`, what the dialect cannot carry** - programmer error,
 * since a draft is built rather than read:
 *
 * - a command word that is not `G`, `M` or `T` with a spec 4.1 number - it would not read back as one;
 * - a `G53` with parameters: the dialect reads them as parameters, but Marlin's `parser.chain()` runs
 *   them as the next command, so `G53 G0 X0` would move the machine;
 * - a bare string (`GUnquotedString`) or an expression, anywhere;
 * - a quoted string holding CR or LF, or what [escape] cannot carry: with no escape a `"`, `\` or `'`
 *   (RepRapFirmware reads `'x` as `x` lower-cased), and in every mode but RepRapFirmware's a `*`, at
 *   which Marlin ends the line inside quotes too (`M118 "a*b"` prints `a`); RepRapFirmware's refuses
 *   any control character, as RepRapFirmware does;
 * - a flag directly before an unnamed string: `M32 P "f"` reads back as `P` with the value `"f"`,
 *   separator or not, since spec 2.1 lets a space stand between a letter and its value;
 * - an inline comment, a tail comment that is not the last part, or one holding CR or LF or opening
 *   with anything but `;`.
 *
 * [frame] over a `String` keeps the payload's own spelling, but only after reading it back as one
 * command that passes the same refusals - unlike `GEncoder.frame`, which checks nothing.
 *
 * ```
 * GStrictWriter().encode(GCommand(GLetter('G'), GInt(28)))                         // "G28\n"
 * GStrictWriter(noWhitespace = true).frame(1, GCommand(GLetter('G'), GInt(28)))   // "N1 G28*18\n"
 * GStrictWriter(noWhitespace = true, spaceAfterLineNumber = false).frame(1, g28)    // "N1G28*50\n"
 * GStrictWriter().frame(1, GBlockDraft(g28, m105))                                // "N1 G28*18\nN2 M105*37\n"
 * ```
 *
 * @property noWhitespace whether to write no separator between words, rather than one space
 * @property spaceAfterLineNumber whether a frame keeps its space after `N<n>` under [noWhitespace]
 * @property escape how a quoted string escapes a quote
 */
class GStrictWriter @JvmOverloads constructor(
    val noWhitespace: Boolean = false,
    val spaceAfterLineNumber: Boolean = true,
    val escape: GStringEscape = GStringEscape.NO_ESCAPE,
) {

    /**
     * One command as one line of text, ended by `\n`.
     *
     * @param command the command to write
     * @return its bytes
     * @throws IllegalArgumentException when the dialect cannot carry it
     */
    fun encode(command: GCommand): String {
        val out = StringBuilder()
        appendCommand(out, command)
        return out.append('\n').toString()
    }

    /**
     * A draft as unframed lines, one per command, each ended by `\n`, with a trailing comment on the
     * last before its `\n`.
     *
     * @param draft the block's parts, in order
     * @return its bytes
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
        return out.append('\n').toString()
    }

    /**
     * One command, framed: `N<number><command>*<checksum>\n`, spec 7-8.
     *
     * @param number the line number
     * @param command the command to frame
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed line
     * @throws IllegalArgumentException when the dialect cannot carry the command
     */
    fun frame(number: Int, command: GCommand, checksum: CheckSumCalculator = XorCheckSum()): String {
        val line = StringBuilder()
        appendCommand(line, command)
        val out = StringBuilder()
        frameLine(out, number, line.toString(), checksum)
        return out.append('\n').toString()
    }

    /**
     * A draft, framed: one line per command, numbered from [number], each ended by `\n`. A trailing
     * comment goes after the last checksum and outside it; a draft that is only a comment comes back
     * unframed.
     *
     * ```
     * GStrictWriter().frame(1, GBlockDraft(g28, m105))   // "N1 G28*18\nN2 M105*37\n"
     * ```
     *
     * @param number the line number of the first line
     * @param draft the block's parts, in order
     * @param checksum a fresh calculator for the first line; later lines get a fresh one of its algorithm
     * @return the framed lines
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
        return out.append('\n').toString()
    }

    /**
     * The framer over rendered bytes: `N<number>`, the separator, [payload] verbatim, then `*`, the
     * checksum of everything before it (spec 8.3), and `\n`. The caller's spelling is kept - its case
     * and spacing are covered by the checksum as they are.
     *
     * [payload] must be one strict command and nothing else: it is read back with `GStrictReader`, and
     * refused unless it is a single line with no line number, checksum, comment or line break, whose
     * command reads back and passes the same checks as one given to [encode]. So `"G28*12"`,
     * `"N5 G28"`, `"G28 ; c"`, `"G28\nG90"`, `""` and `"G53 G0 X0"` are all refused.
     *
     * @param number the line number
     * @param payload the line's bytes as they are to be sent, without a line break
     * @param checksum a fresh calculator; [XorCheckSum] by default
     * @return the framed line
     * @throws IllegalArgumentException when [payload] is not one command the dialect can carry
     */
    fun frame(number: Int, payload: String, checksum: CheckSumCalculator = XorCheckSum()): String {
        requireOneCommand(payload)
        val out = StringBuilder(payload.length + 19)
        frameLine(out, number, payload, checksum)
        return out.append('\n').toString()
    }

    private fun requireOneCommand(payload: String) {
        val blocks = GStrictReader.blocks(payload + "\n", escape).toList()
        require(blocks.size == 1 && blocks[0] is GPlainBlock) {
            "strict spec 8-9: a payload is one line, with no line number, checksum or line break"
        }
        val block = blocks[0]
        for (token in block.raw) {
            require(token !is GComment) { "strict spec 10: a payload holds no comment - the checksum would land in it" }
        }
        val command = requireNotNull(GStrictReader.command(block)) { "strict spec 7.4: a payload must read as one command" }
        appendCommand(StringBuilder(), command) // the refusals encode() applies: G53, a flag before a string
    }

    private fun frameLine(out: StringBuilder, number: Int, payload: String, checksum: CheckSumCalculator): String {
        val start = out.length
        out.append('N').append(number)
        if (!noWhitespace || spaceAfterLineNumber) out.append(' ') // qw3rtrun/Marlin#2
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

    private fun appendCommand(out: StringBuilder, command: GCommand) {
        val head = command.head
        val letter = head.id
        require(letter is GLetter && isCommandLetter(letter.letter, true) && isCommandNumber(head.value.lexeme)) {
            "spec 11: a line starts with a G, M or T command word, not ${letter.rawText()}${head.value.rawText()}"
        }
        require(!isG53(head) || command.params.isEmpty()) {
            "spec 11: G53 takes no parameters - Marlin's chain() would run them as the next command"
        }
        out.append(letter.rawText()).append(head.value.lexeme)

        val params = command.params
        for (i in params.indices) {
            val word = params[i]
            require(!(word is GUnnamedStr && i > 0 && params[i - 1] is GFlagWord)) {
                "spec 11: a flag before an unnamed string reads back as its value"
            }
            separate(out)
            if (word is GUnnamedStr && out[out.length - 1] == '"') out.append(' ') // spec 4.7: "a""b" is a"b on RRF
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
        val out = StringBuilder(text.length + 2).append('"')
        for (j in 0 until text.length) {
            val c = text[j]
            require(c != '\n' && c != '\r') { "strict spec 4.4: a string ends at the line" }
            when (escape) { // strict spec 4.4
                GStringEscape.NO_ESCAPE ->
                    require(c != '"' && c != '\\' && c != '\'' && c != '*') { "strict spec 4.4: no escape for '$c'" }
                GStringEscape.MARLIN_ESCAPE -> {
                    require(c != '*') { "strict spec 4.4: Marlin ends the line at '*'" }
                    if (c == '"' || c == '\\') out.append('\\')
                }
                GStringEscape.REPRAP_ESCAPE -> {
                    require(c >= ' ' && c.code != 0x7F) { "strict spec 4.4: RepRapFirmware refuses a control character" }
                    if (c == '"' || c == '\'') out.append(c)
                }
            }
            out.append(c)
        }
        return out.append('"').toString()
    }

    private fun separate(out: StringBuilder) {
        if (!noWhitespace) out.append(' ')
    }
}

/** `G53` with no subcode: Marlin's `parser.chain()` runs whatever follows it as another command. */
private fun isG53(head: GParameterWord<GNumber>): Boolean {
    val value = head.value
    return head.isChar('G') && value is GInt && value.int == 53
}
