package org.qw3rtrun.p3d.g.code.core.strict

import org.qw3rtrun.p3d.g.code.core.command.GCommand
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord
import org.qw3rtrun.p3d.g.code.core.token.GInt
import org.qw3rtrun.p3d.g.code.core.token.GNumber

/**
 * One line of the strict dialect, GCODE_spec.md section 11: its command, and - on a `G53` line only -
 * the command chained after it.
 *
 * Marlin's `G53` (`CNC_COORDINATE_SYSTEMS`) means two different things depending on the rest of its
 * line. Alone, it selects the machine coordinate system until a `G54`-`G59`. Followed by a command,
 * `parser.chain()` re-parses the rest of the line from the token after `G53` and runs it with the
 * workspace offset removed for that command only, then restores the previous system. So
 * `G53\nG0 X0` and `G53 G0 X0` are not the same G-code, and a line break is never added or dropped
 * between them: the first is a `GBlockDraft` of two commands, the second one [GStrictLine] with a
 * [chained] command.
 *
 * `G53` is the only command Marlin chains, and `chain()` does not filter what follows it, so any
 * command word may be [chained]. A chain is one level deep here, and `G53` takes no parameters of its
 * own, because `chain()` starts the next command at the token right after it.
 *
 * ```
 * GStrictLine(GCommand(GLetter('G'), GInt(53)), GCommand(GLetter('G'), GInt(0)))   // "G53 G0"
 * ```
 *
 * @property command the line's command
 * @property chained the command `G53` chains, or null - always null when [command] is not `G53`
 */
data class GStrictLine(val command: GCommand, val chained: GCommand? = null)

/** Spec 11: `G53` with no subcode - the one command whose line may carry a chained command. */
internal fun isChainPrefix(head: GParameterWord<GNumber>): Boolean {
    val value = head.value
    return head.isChar('G') && value is GInt && value.int == 53
}
