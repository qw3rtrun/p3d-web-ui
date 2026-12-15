package org.qw3rtrun.p3d.g.code.core.strict

/**
 * How a quoted string carries the characters that would otherwise end it, STRICT_GCODE_spec.md 4.4.
 * `GStrictReader` and `GStrictWriter` both take one; a reader reads what a writer of the same mode
 * wrote.
 *
 * | Mode | `"` | `\` | `'` | `*` | other |
 * |---|---|---|---|---|---|
 * | [NO_ESCAPE] | refused | refused | refused | refused | |
 * | [MARLIN_ESCAPE] | `\"` | `\\` | as is | refused | a read `\x` is `x` |
 * | [REPRAP_ESCAPE] | `""` | as is | `''` | as is | a read `'x`, `x` a letter, is `x` lower-cased; no control character |
 *
 * [NO_ESCAPE] is the default and the portable one: a string holds none of the characters either
 * firmware treats specially, so Marlin and RepRapFirmware read the same bytes as the same text.
 * The other two target one firmware, and a string written in one reads differently on the other:
 * Marlin drops a `\` RepRapFirmware keeps, and RepRapFirmware reads `''` as one quote where Marlin
 * ends the string at the first. A `*` is refused wherever Marlin is a target, since it ends a line
 * at its first `*`, in quotes or not.
 */
enum class GStringEscape {
    NO_ESCAPE,
    MARLIN_ESCAPE,
    REPRAP_ESCAPE,
}
