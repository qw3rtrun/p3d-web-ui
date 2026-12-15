# Strict G-code Specification

**Status.** Normative for everything this project *writes* to a printer, and for reading it back.
Version 2, 2026-12-15: a string's escape is a mode ([§4.4](#44-quoted-strings)).

**Scope.** The strict dialect is a subset of G-code, defined here rather than by a firmware. A reader
sees each character once and knows from that character alone what it is reading. This document
covers the whole dialect: character set, document structure, tokens, value types, fields, commands,
framing, comments, the grammar, and the rules for writers and readers. It also records how stock
Marlin reads it.

**Relation to [GCODE_spec.md](GCODE_spec.md).** That document describes G-code as slicers and
firmwares write it, with every dialect's variations. This one is self-contained. It narrows those
rules where they are ambiguous and does not depend on them. Where it gives background or firmware
sources, it links there instead of repeating them. Slicer output and firmware replies are read with
the general rules. Strict G-code is what a host generates.

**Terminology.** *MUST*, *MUST NOT*, *SHOULD*, *SHOULD NOT* and *MAY* are used as in RFC 2119.
A **writer** produces strict G-code and a **reader** consumes it. A **text** is a sequence of lines,
such as a file or what is sent over a link.

**Reference implementation.** `gcode/src/main/kotlin/org/qw3rtrun/p3d/g/code/core/strict/`:
`GStrictReader` and `GStrictWriter` ([§15](#15-reference-implementation)).

---

## 1. Design goals

1. **One pass, one character of lookahead.** A token's kind is decided by its first character. No
   token needs to look past its own end, except a sign or a `CR` looking at the next character.
2. **One command per line, ended by its line break.** A line has at most one command, and every
   command ends with a line break, including the last. A reader never has to guess where a command
   ends. It never acts on a line that was cut off.
3. **No escapes, by default.** A quoted string ends at the next `"`, and holds none of the
   characters either firmware treats specially in a string: Marlin's `\`, RepRapFirmware's `'`, a
   `"`. The same bytes mean the same string to both. A reader and writer MAY instead agree on one
   firmware's escape, at the cost of that portability ([§4.4](#44-quoted-strings)).
4. **A subset of what Marlin reads.** Every line is one that stock Marlin parses with
   `GCODE_QUOTED_STRINGS` enabled. Where Marlin reads a line differently from this dialect, writers
   MUST NOT produce it ([§13](#13-firmware-compatibility)).

---

## 2. Character set and encoding

* A text is **7-bit ASCII**, one byte per character.
* Outside quoted strings and comments, the only characters are letters `A`–`Z` `a`–`z`, digits
  `0`–`9`, `.` `+` `-` `*` `"` `;`, space, tab, `LF` and `CR` (in `CR LF` only). Any other character
  is a lexical error ([§4.9](#49-lexical-errors)).
* Inside a quoted string or a comment, any byte except `CR` and `LF` MAY appear (a string also
  excludes what its escape mode excludes, [§4.4](#44-quoted-strings)). Writers SHOULD keep string content to printable ASCII `0x20`–`0x7E`.
* `NUL` (`0x00`) MUST NOT appear anywhere.

### 2.1 Line length

A line's length is counted from its first byte to the last byte before its line break, including
`N<n>`, the checksum and any comment. Writers SHOULD keep every line **≤ 96 bytes**, which is Marlin's
default `MAX_CMD_SIZE`. Marlin truncates a longer line, and the checksum then fails. Writers that
target a known firmware MAY use that firmware's limit.

---

## 3. Document structure

```
text      = sequence of lines
line      = [ line-number ] [ command ] [ checksum ] [ comment ] line-break
command   = command-word { parameter }
parameter = named parameter | flag | unnamed string
```

* A text is **flat**. There is no nesting, block scope or continuation line.
* **Every line ends with a line break**, including the last line of a text ([§9](#9-line-termination)).
* A line holds **at most one command**. A line with no command (empty, whitespace only, or a comment
  only) is valid and does nothing.
* The **order inside a line is fixed**: line number, then the command word, then its parameters, then
  the checksum, then the comment. Parameters MAY appear in any order among themselves.

Example: one text of five lines, each ending with `LF`:

```
; preheat
M104 S200
N1 G28*18
N2 M117 "Heating"*94 ; numbered, checksummed, commented
G1X10Y20F3000
```

(`*94` is the XOR checksum of `N2 M117 "Heating"`; [§8](#8-framing-line-number-and-checksum) shows how it is computed.)

---

## 4. Tokens

### 4.1 Token kinds

The first character of a token decides its kind:

| First character | Token | Lexeme |
|---|---|---|
| `A`–`Z`, `a`–`z` | **Letter** | exactly one character |
| `0`–`9`, `.`, `+`, `-` | **Number** (integer or decimal) | longest run of digits and `.`, after an optional sign ([§4.3](#43-numbers)) |
| `"` | **Quoted string** | up to and including the next `"` ([§4.4](#44-quoted-strings)) |
| `*` | **Checksum marker** | exactly one character |
| `;` | **Comment** | up to but not including the next `CR` or `LF`, or the end of input |
| space, tab | **Whitespace** | one character |
| `LF` | **Line break** | one character |
| `CR` | **Line break** if followed by `LF` (`CR LF`, two characters); otherwise a lexical error | |
| anything else | **Lexical error** ([§4.9](#49-lexical-errors)) | one character |

A tokenizer MUST preserve every byte. Concatenating its tokens' lexemes reproduces the input exactly,
lexical errors included.

### 4.2 Letters

A letter is one ASCII letter. Readers MUST treat `a`–`z` as the same field as `A`–`Z`. Writers MUST
emit uppercase. Letters are never combined: `GX` is two letters.

### 4.3 Numbers

```
number = [ sign ] ( digits [ "." [ digits ] ] | "." digits ) ;
sign   = "+" | "-" ;
digits = digit { digit } ;
```

* A number is an **integer** when it has no `.`, and a **decimal** when it has one.
* The tokenizer takes the **longest** run of digits and dots after the optional sign. The run is a
  lexical error if it has no digit or more than one dot: `.`, `-`, `+.`, `1.2.3`.
* A sign not followed by a digit or a dot is a lexical error on its own: in `X-Y`, the `-` is an
  error.
* An integer MUST fit a signed 32-bit value. A larger one is a lexical error.
* There is no exponent (`1e3`), hexadecimal (`0x1F`), thousands separator or space inside a number.
  In `1e3`, the `e` is a letter, which takes the `3` as its value ([§14.2](#142-lines-with-no-command-or-not-strict)).
  So no whitespace is needed before an `E` word: `X10E5` is `X10 E5`. RepRapFirmware reads it
  otherwise ([§13.6](#136-reprapfirmware)).

Writers SHOULD write a digit before the point (`0.5`, not `.5`), SHOULD NOT write a trailing point
(`2.`) or a `+` sign, and SHOULD round to the precision the firmware uses (Marlin stores `float`).

### 4.4 Quoted strings

```
quoted-string = '"' { char - ( '"' | "\" | "'" | "*" | CR | LF ) } '"' ;      (* no escape *)
```

* A string starts with `"` and ends at the **next** `"`. With no escape, `"a""b"` is two strings,
  `a` and `b`. A writer never writes that spelling ([§12](#12-writer-rules)), because
  RepRapFirmware reads it as the one string `a"b`.
* A string MUST NOT contain `*`. Marlin ends a line at its first `*`, inside quotes or not, so no
  Marlin path reads such a string as written: `M118 "a*b"` prints `a`, and `N1 M118 "c*d"*39` prints
  `c` though its checksum is accepted ([§13.3](#133-writing-to-the-card-m28-m928)).
* A string MUST NOT contain `\` or `'`. Marlin reads `\x` as `x`; RepRapFirmware reads `'x`, `x` a
  letter, as `x` lower-cased, and `''` as `'`. A string that holds one of them, or a `*`, is a lexical
  error that still runs to its closing quote.
* A string MUST be closed on its own line. A string that reaches `CR`, `LF` or the end of input
  first is a lexical error. The line break still ends the line, so a string never carries a line
  into the next one.
* The empty string `""` is valid.
* Inside a string, `;`, `(`, spaces and letters are ordinary characters. A string's content
  is its characters between the quotes, unchanged.

**Escape modes.** A reader and a writer MAY agree on one firmware's escape instead. The mode is a
setting of both, not something a text says about itself: the same bytes are a different string in
each mode, so a text is read in the mode it was written in.

| Mode | `"` | `\` | `'` | `*` | Reading |
|---|---|---|---|---|---|
| no escape (default) | refused | refused | refused | refused | the characters as they are |
| Marlin | `\"` | `\\` | as is | refused | `\x` is `x`, for any `x` but `CR`/`LF` |
| RepRapFirmware | `""` | as is | `''` | as is | `""` is `"`; `''` is `'`; `'x`, `x` a letter, is `x` lower-cased; any other `'` is itself |

* In Marlin's mode a `\` cannot escape a line break: `"a\` then `LF` is an unterminated string. A
  `*` is refused escaped or not, since Marlin finds it before it unescapes anything.
* In RepRapFirmware's mode a string holds no control character (`0x00`–`0x1F`, `0x7F`), which
  RepRapFirmware refuses, and the closing quote is the one place the scan looks one character
  further, for a second `"`. A `*` is content, as RepRapFirmware reads it; such a line is not one
  Marlin reads ([§1](#1-design-goals) goal 4 holds in the other two modes only).
* Marlin's and RepRapFirmware's escapes are each other's ordinary characters, so a string written in
  one of those modes MUST NOT be sent to the other firmware. Sources: Marlin `parser.cpp`
  `unescape_string()` and `queue.cpp` `process_stream_char()`; RepRapFirmware `StringParser.cpp`
  `InternalGetQuotedString()`.

### 4.5 Checksum marker

`*` starts the checksum field ([§8](#8-framing-line-number-and-checksum)). It is a token of its
own; the number after it is the checksum's value.

### 4.6 Comments

`;` starts a comment that runs to the end of the line, not including the line break. Its content is
any characters except `CR` and `LF`. There is no other comment form ([§10](#10-comments)).

### 4.7 Whitespace

Space and tab are separators and carry no meaning. They are **optional everywhere** outside strings
and comments, because every token's kind is decided by its first character:

```
N1G1X10Y-2.5F300*120;c      reads exactly as      N1 G1 X10 Y-2.5 F300*120 ;c
```

(the two spellings carry different checksums, since the checksum covers the bytes as sent). Whitespace
MAY also stand between a letter and its value (`X 10` is `X10`). Writers SHOULD NOT write it there.

### 4.8 Line breaks

`LF`, or `CR LF`. A lone `CR` is not a line break ([§4.9](#49-lexical-errors)). Writers MUST emit
`LF`.

### 4.9 Lexical errors

Each of these is a lexical error. The tokenizer preserves its bytes as an *unknown* token, so the
text can be reported and reprinted, and lexing continues after it:

| Input | Why |
|---|---|
| `(` `)` | there is no parenthesis comment |
| `{` `}` `[` `]` | there are no expressions |
| `#` `/` `!` `?` `,` `@` `'` `\` `=` … | not part of the dialect |
| `\`, `'` or `*` inside a string | not with no escape; Marlin cuts a line at `*` ([§4.4](#44-quoted-strings)) |
| a string not closed on its line | [§4.4](#44-quoted-strings) |
| a lone `CR` | [§4.8](#48-line-breaks) |
| a sign with no digit or dot after it; a number with no digit or two dots | [§4.3](#43-numbers) |
| an integer outside 32 bits | [§4.3](#43-numbers) |
| any byte outside the [§2](#2-character-set-and-encoding) set, outside strings and comments | |

A line that holds a lexical error **has no command** ([§7.4](#74-a-line-with-no-command)).

---

## 5. Value types

| Type | Lexical form | Examples | Use |
|---|---|---|---|
| **Integer** | number without `.` | `0`, `200`, `-7` | counts, indices, temperatures, milliseconds, line numbers |
| **Decimal** | number with one `.` | `12.5`, `-0.42`, `.5` | coordinates, feedrates, factors |
| **String** | quoted string | `"cube.gco"`, `"Hello"`, `""` | file names, messages |
| **None** | a letter with no value after it | `X` in `G28 X` | a flag: "present" |

* Types are not declared. A value's type follows from its lexeme, and what it means follows from the
  command that receives it.
* There is **no boolean literal**. By convention `0` is false and any other value, or a flag with no
  value, is true (Marlin's `value_bool()`).
* A command that expects an integer and receives a decimal is a semantic matter, outside this spec.

---

## 6. Fields

A line's content after its line number is a sequence of **fields**:

| Field | Form | Example |
|---|---|---|
| **Named parameter** | letter, then a value (number or string) | `X10`, `S200`, `P"net"` |
| **Flag** | letter with no value after it | `X` in `G28 X Y` |
| **Unnamed string** | quoted string with no letter in front of it | `"cube.gco"` in `M23 "cube.gco"` |

### 6.1 Pairing a letter with its value

A letter takes the **value token that follows it**, with any whitespace between them. If the next
token after optional whitespace is not a value, the letter is a flag. This makes the reading
unambiguous, but it has one consequence that writers MUST respect:

> **A flag cannot stand directly before an unnamed string.** `M32 P "f.gco"` reads as `P` with the
> value `"f.gco"`, with or without the space. No spelling separates them, so a writer MUST NOT
> produce a flag followed by an unnamed string. It writes the string first, or gives the letter a
> value.

### 6.2 Repetition and order

* Parameters MAY appear in any order: `G1 X10 F600` is `G1 F600 X10`.
* A letter SHOULD appear at most once per line. Marlin uses the first occurrence. Readers MUST keep
  all of them in order, and the meaning of a repeat is the receiving command's business.

---

## 7. Commands

### 7.1 Command word

```
command-word = ( "G" | "M" | "T" ) digits [ "." digits ] ;
```

* A command word is `G`, `M` or `T` followed by an **unsigned integer**, optionally followed by a
  **subcode**: `.` and an unsigned integer (`G29.1`).
* Leading zeros are insignificant: `G1`, `G01` and `G001` are the same command. Writers SHOULD write
  none.
* A sign, a bare trailing `.` (`G1.`) or a string makes the word **not** a command word.

### 7.2 The first field is the command

**The line's first field, after the optional line number, is its command word.** Every later field is
a **parameter** of that command, whatever its letter:

| Line | Command | Parameters |
|---|---|---|
| `T0` | `T0` (tool change) | — |
| `M104 T0 S200` | `M104` | `T0`, `S200` |
| `G28 G0 X0` | `G28` | `G0`, `X0` |
| `M110 N7` | `M110` | `N7` |
| `G53 G0 X0` | `G53` | `G0`, `X0` |
| `M23 "cube.gco"` | `M23` | unnamed string `cube.gco` |

This lets a reader tell a `T`, `G`, `M` or `N` word apart without knowing any command number. It also
matches how Marlin executes a line: only its first command. There is **no exception** for any
command. For how Marlin treats `G53`, see [§13.2](#132-g53).

### 7.3 Two commands are two lines

Two commands are always written on two lines, each with its own line number and checksum when framed.
Written on one line, the second would be read as parameters of the first.

### 7.4 A line with no command

A line has **no command** when any of these hold:

* it is empty, or holds only whitespace and/or a comment;
* its first field is not a command word (`X10`, `"Hi"`, `G-1`, `G`);
* it holds a lexical error, a number with no letter in front of it (`G1 5`), or a `*` that is not the
  checksum field;
* **it does not end with a line break** ([§9](#9-line-termination)).

A reader MUST NOT execute anything from such a line. A line that is only empty, whitespace or a
comment is valid. The other cases are errors that a reader SHOULD report.

---

## 8. Framing: line number and checksum

Framing protects a line on a lossy link. It is OPTIONAL for files and REQUIRED by firmware for some
operations, such as writing to an SD card ([§13.3](#133-writing-to-the-card-m28-m928)).

```
N<line-number> <payload>*<checksum>[ ;comment]
```

### 8.1 Line number

* `N` followed by an **unsigned integer**, as the **first field** of the line, before the command.
* Writers MUST put **one space after the line number** (`N1 G28`, not `N1G28`), even when writing
  without whitespace. Marlin cuts the frame off at that space when it writes the line to the card
  ([§13.3](#133-writing-to-the-card-m28-m928)).
* An `N` word after the command word is a parameter, not a line number: `M110 N7`.
* The sequence rules (each number is the previous one + 1, `M110 N<n>` resets the counter, a repeat
  is discarded) are transport semantics, described in [GCODE_spec.md §7.2](GCODE_spec.md#72-semantics).

### 8.2 Checksum

* `*` followed by an unsigned integer, as the **last field** before the comment.
* The value's **digit count selects the algorithm**:

| Digits | Algorithm | Range |
|---|---|---|
| 1–3 | **XOR**: bytewise XOR, masked to 8 bits | `0`–`255`, no padding |
| 5 | **CRC-16/XMODEM**: polynomial `0x1021`, initial value `0`, MSB-first, no final XOR | `00000`–`65535`, zero-padded |
| any other | invalid | |

* **Coverage:** from the `N` inclusive to the `*` exclusive, **the bytes as sent**. Every space between
  is covered. Whitespace before the `N`, the comment and the line break are not.
* If a line has more than one `*` outside strings and comments, the **last** one is the checksum.
  Writers MUST NOT produce such a line.
* Marlin accepts XOR only. RepRapFirmware accepts both. Algorithm details and sources:
  [GCODE_spec.md §8](GCODE_spec.md#8-checksum-and-crc).

### 8.3 Pairing

A line number and a checksum MUST both be present or both be absent. A line with only one of them is
a framing error: `N1 G28` and `G28*18` are rejected.

### 8.4 Worked examples

| Line | Checksum | Note |
|---|---|---|
| `N1 G28*18` | XOR of `N1 G28` | |
| `N2 M105*37` | | |
| `N3 T0*57` | `78^51^32^84^48` | |
| `N3 T0*06939` | CRC-16/XMODEM of `N3 T0` | 5 digits, the leading zero is required |
| `N9 M104 T0 S200*42` | | `T0` is a parameter |
| `N8 M23 "cube.gco"*110` | | the string's bytes and quotes are covered |
| `N7 M117 "Hello"*65 ; greet` | | the comment is not covered |
| `N1 G1 X0*97` vs `N1 G1X0*65` | differ | one space more or less changes the XOR |

Spaces cancel in pairs under XOR, so two spellings that differ by an **even** number of spaces have
the same XOR checksum: `N42 G1 X10.5 Y-3 E0.42 F1800*9` and `N42 G1X10.5Y-3E0.42F1800*9`. The checksum
still covers the bytes as sent. The CRC tells them apart.

### 8.5 Framing errors

A reader classifies every line as exactly one of:

| Class | Condition |
|---|---|
| **plain** | neither line number nor checksum |
| **framed** | both, and the checksum verifies |
| **checksum failed** | both, and it does not verify |
| **missing checksum** | a line number, no `*` |
| **missing line number** | a `*`, no line number |
| **malformed line number** | `N` first, but no unsigned integer after it: `N`, `N-1`, `N+1` |
| **malformed checksum** | a line number, and `*` with no integer, with one of a width no algorithm has, or with anything but whitespace or a comment after its value (`N1 G28*18 X5`). Applies whether or not the value verifies |
| **meaningless** | no letter or `*` at all (empty, whitespace or comment) |

Only *plain* and *framed* lines carry a command. A host that receives the other classes, or a
firmware that does, rejects the line and asks for it again by number.

---

## 9. Line termination

**Every command ends with a line break.** This is a syntax rule, not a convention:

* The last line of a text ends with a line break too. A text is a sequence of complete lines.
* A line that the input ends before its line break is **incomplete**. A reader MUST NOT read it as a
  command, even if it looks complete and its checksum verifies (`N1 G28*18` with no `LF` at the end
  of the input). The line may have been cut off in transit, so a reader acts only on lines it knows
  ended.
* `CR LF` ends a line as `LF` does. A lone `CR` does not.
* A comment ends at the line break and is part of the line it ends ([§10](#10-comments)).
* Writers MUST end every line they write with `LF`, including a single command written on its own.
  Outputs can then be concatenated into a valid text without adding anything.

---

## 10. Comments

* The only comment is the **tail comment**: `;` to the end of the line.
* A comment MUST come **last** on its line, after the checksum if there is one. It is not covered by
  the checksum.
* A comment's content is any characters except `CR` and `LF`. A `;` inside a quoted string is part of
  the string, not a comment.
* `( )` comments do not exist ([§4.9](#49-lexical-errors)).
* A comment never affects what a line means. A line may be only a comment.

---

## 11. Grammar

The complete grammar, in ISO EBNF. `ws` is optional anywhere it is shown. A writer emits at most one
space where it appears, except that it MUST emit exactly one after a line number.

```ebnf
text           = { line } ;
line           = [ ws ] [ line-number ws ] [ command ] [ checksum ] [ ws ] [ comment ] eol ;

line-number    = "N" [ ws ] digits ;
checksum       = "*" [ ws ] digits ;                (* 1-3 digits: XOR; 5 digits: CRC-16 *)
comment        = ";" { char - ( CR | LF ) } ;

command        = command-word { [ ws ] field } [ ws ] ;
command-word   = ( "G" | "M" | "T" ) digits [ "." digits ] ;
field          = named | flag | unnamed-string ;
named          = letter [ ws ] value ;
flag           = letter ;                           (* not followed by a value *)
unnamed-string = quoted-string ;                    (* not directly after a flag, §6.1 *)
value          = number | quoted-string ;

letter         = "A".."Z" | "a".."z" ;
number         = [ sign ] ( digits [ "." [ digits ] ] | "." digits ) ;
sign           = "+" | "-" ;
digits         = digit { digit } ;
digit          = "0".."9" ;
quoted-string  = '"' { char - ( '"' | "\" | "'" | "*" | CR | LF ) } '"' ;   (* §4.4: other modes *)

ws             = ( " " | TAB ) { " " | TAB } ;
eol            = LF | CR LF ;
```

The `[ line-number ws ]` above is the writer's form. A reader MUST also accept a line number with no
space after it (`N1G28*50`), since whitespace is otherwise optional.

---

## 12. Writer rules

A conforming writer produces only lines this grammar accepts and that read back as what was written.
In particular, it:

1. writes **one command per line**, and ends **every** line with `LF`, the last included;
2. writes letters in **uppercase**;
3. separates words with **one space**, or with **none** in compact mode. It always writes **one space
   after `N<n>`**, and one space between two quoted strings, in either mode;
4. writes every string as a **quoted string**, and never as bare text, escaped by its mode
   ([§4.4](#44-quoted-strings)) from the string's content, never from how it was once read;
5. puts a comment **last**, after the checksum, and frames a multi-command draft as consecutive lines
   `N<n>`, `N<n+1>`, … with the comment on the last line;
6. computes the checksum over the exact bytes it sends, and adds or removes nothing afterwards.

It **refuses** (programmer error, not output):

| Refused | Why |
|---|---|
| a command word that is not `G`/`M`/`T` with an unsigned number | it would not read back as a command |
| `G53` with any parameter | Marlin runs what follows `G53` as a second command ([§13.2](#132-g53)) |
| a bare (unquoted) string or an expression | not in the dialect |
| a string holding `CR` or `LF` | a string ends at the line |
| with no escape, a string holding `"`, `\` or `'` | there is no escape ([§4.4](#44-quoted-strings)) |
| outside RepRapFirmware's mode, a string holding `*` | Marlin ends the line at it, inside quotes too ([§4.4](#44-quoted-strings)) |
| in RepRapFirmware's mode, a string holding a control character | RepRapFirmware refuses it |
| a `frame(number, payload)` payload that is not exactly one command passing the checks above | the payload is framed verbatim, so it is read back first ([§15](#15-reference-implementation)) |
| a flag directly before an unnamed string | it would read back as the flag's value ([§6.1](#61-pairing-a-letter-with-its-value)) |
| a `( )` comment, a comment that is not last, or one holding `CR`/`LF` | [§10](#10-comments) |

Compact mode and the space after `N<n>`:

| Mode | `G1 X10 Y-2.5 F300`, framed as line 1 |
|---|---|
| spaced (default) | `N1 G1 X10 Y-2.5 F300*120` |
| compact | `N1 G1X10Y-2.5F300*88` |
| compact without the space after `N` (only for a firmware known to read it on every path) | `N1G1X10Y-2.5F300*120` |

---

## 13. Firmware compatibility

Measured against Marlin `bugfix-2.1.x` (simulator build, `GCODE_QUOTED_STRINGS` enabled) with
`StrictGCodeProbe`. Stored bytes were read back from the simulator's card image.

### 13.1 What Marlin reads as written

* Compact lines: `G1X33.5Y21.75F3000`, `G28XY`, `M104T0S50`, `N3G1X20Y20F3000*79`.
* `T` as a parameter (`M104 T0 S200`), and later `G` words as parameters (`G28 G0 X0`).
* Quoted strings with the quotes removed, in both spacings and inside framed lines, for `M23`, `M28`,
  `M30`, `M32`, `M0`/`M1` (after `S`/`P`), `M75`, `M117`, `M118` (without a prefix) and `M928`. A `;`
  inside quotes survives (`M118 "a;b"` prints `a;b`). `""` is accepted.
* Marlin's escape mode ([§4.4](#44-quoted-strings)): `M118 "say \"hi\" \\ ok"` prints `say "hi" \ ok`,
  and the framed `N1 M118 "q\"\\"*5` prints `q"\` with its checksum accepted.
* A comment after the checksum (`N6M105*1;c`).

### 13.2 G53

With `CNC_COORDINATE_SYSTEMS`, Marlin's `parser.chain()` runs whatever follows `G53` on its line as a
second command, in machine coordinates, and then restores the workspace. So Marlin executes
`G53 G0 X0` as a move, while this dialect reads it as `G53` with two parameters. **Writers MUST NOT put
any field after `G53`.**

A one-off move in machine coordinates therefore has **no strict spelling**. `G53` on its own line
switches to machine coordinates until a `G54`–`G59`:

```
G53
G0 X0
G54
```

(From Marlin's source, `G53-G59.cpp` and `parser.cpp`. The measured simulator is built without
`CNC_COORDINATE_SYSTEMS` and answers `Unknown command: "G53"`.)

### 13.3 Writing to the card (M28, M928)

While Marlin writes received lines to a file, every line MUST be framed. An unframed one is rejected
with `No Checksum with line number`. Marlin then cuts each line at the **first space after the `N`**
and the **first `*`** before saving it (`CardReader::write_command`):

| Sent | Saved |
|---|---|
| `N2 M118"x y"*8` | `M118"x y"` |
| `N2M118 "x y"*8` | `"x y"`: the command word is lost |
| `N2M118"compact"*110` | nothing; **the firmware crashes** |
| `N2 M117 "zqS a*b"*87` | `M117 "zqS a`: cut at the `*` inside the string |

Hence [§8.1](#81-line-number)'s required space after `N<n>`
([qw3rtrun/Marlin#2](https://github.com/qw3rtrun/Marlin/issues/2)).

The `*` is not only a card problem. Over the serial link, Marlin cuts a string at `*` as well:

| Sent | Printed |
|---|---|
| `M118 "a*b"` | `a` |
| `M117 "a*b"` | `a` (LCD) |
| `N1 M118 "c*d"*39` (checksum accepted) | `c` |

Hence [§4.4](#44-quoted-strings): a strict string holds no `*`.

### 13.4 M118 with a prefix

`M118 A1`/`E1`/`P<n>` followed by a quoted string prints an **empty** message: `M118 E1 "to echo"`
prints `echo:`. A message with a prefix and a `;` cannot be sent at all
([qw3rtrun/Marlin#3](https://github.com/qw3rtrun/Marlin/issues/3)).

### 13.5 Other notes

* `M32 "!file.gco#"` treats `!` and `#` as part of the name. In the strict dialect the quotes replace
  Marlin's `!…#` delimiters.
* `M33`, `M16`, `M550` and `M810`–`M819` were not built into the measured simulator and are
  unmeasured.
* Line length: see [§2.1](#21-line-length).

### 13.6 RepRapFirmware

Not measured: there is no RepRapFirmware simulator here. Read from RepRapFirmware `3.5-dev`,
`StringParser.cpp`.

* **An `E` right after a digit is an exponent.** `FindParameters()` and `Seen()` skip an `E` whose
  previous character is a digit, so `G1X10E5` has no `E` word, and `ReadFloatValue()` reads `X`
  from `10E5` through `SafeStrtof`, presumably as `1000000`. This dialect has no exponent
  ([§4.3](#43-numbers)), so the line is valid strict G-code that RepRapFirmware reads differently.
  Spaced text (`G1 X10 E5`) reads the same on both: a writer that targets RepRapFirmware MUST NOT use
  compact mode, or MUST at least write a space before every `E` word that follows a number.
* **Strings** read as [§4.4](#44-quoted-strings) describes for RepRapFirmware's escape mode. With no
  escape, a string reads the same as on Marlin.

---

## 14. Examples

### 14.1 Valid text

```
; strict G-code, every line ends with LF
M110 N0
N1 G28*18
N2 M104 T0 S200*33
N3 M117 "Heating; please wait"*97 ; the ";" is inside the string
N4 G1X10Y20F3000*107
G53
G0 X0
G54
```

### 14.2 Lines with no command, or not strict

| Line | Reading |
|---|---|
| `G28` at the end of input, no `LF` | incomplete: no command ([§9](#9-line-termination)) |
| `X10 Y10` | no command word first: no command |
| `G1 X10 (fast)` | `(` and `)` are lexical errors: no command |
| `M117 Hello` | `Hello` is five letter flags, not a string. Strict text quotes its strings |
| `M117 "a\"b"` | `\` in a string: lexical error |
| `M117 "open` | string not closed on its line: lexical error |
| `G1 X1e3` | `e` is a letter that takes the `3`: this is `G1 X1 E3`, a valid command that does not mean `X1000`. Writers never produce an exponent |
| `N1 G28` | missing checksum: framing error |
| `N1 G28*1234` | 4-digit checksum: malformed |
| `G28 ; home` + `G0 X0` on one line | impossible: the comment runs to the end of the line |
| `G53 G0 X0` | valid syntax (`G53` with parameters), but a writer refuses it ([§13.2](#132-g53)) |
| `M32 P "f.gco"` | reads as `P` = `"f.gco"`: a writer refuses the flag-then-string it came from |

---

## 15. Reference implementation

| Spec concept | Kotlin |
|---|---|
| Escape modes ([§4.4](#44-quoted-strings)) | `GStringEscape`: `NO_ESCAPE` (default), `MARLIN_ESCAPE`, `REPRAP_ESCAPE`, the last argument of `tokens`, `blocks` and `GStrictWriter` |
| Tokens ([§4](#4-tokens)) | `GStrictReader.tokens(text)`: `GLetter`, `GInt`, `GFloat`, `GQuotedString`, `GChecksum`, `GTailComment`, `GSpace`/`GTab`, `GLineBreak`, `GUnknown` |
| Lines and framing classes ([§8.5](#85-framing-errors)) | `GStrictReader.blocks(text)`: `GPlainBlock`, `GFramedBlock`, `GCheckSumFailedBlock`, `GMissingChecksum`, `GMissingLineNumber`, `GMalformedLineNumber`, `GMalformedChecksum`, `GMeaninglessBlock` |
| A line's command ([§7](#7-commands), [§9](#9-line-termination)) | `GStrictReader.command(block): GCommand?` (null when [§7.4](#74-a-line-with-no-command) applies) |
| Fields ([§6](#6-fields)) | `GParameterWord`, `GFlagWord`, `GUnnamedStr` |
| Writing ([§12](#12-writer-rules)) | `GStrictWriter(noWhitespace, spaceAfterLineNumber, escape).encode(command \| draft)` / `.frame(number, command \| draft \| payload, checksum)` |
| Checksums ([§8.2](#82-checksum)) | `XorCheckSum`, `Crc16CheckSum`, `checkSumCalculatorFor(lexeme)` |
| Firmware measurements ([§13](#13-firmware-compatibility)) | `backend/terminal/.../StrictGCodeProbe.java`, `./gradlew :backend:terminal:probeStrictGCode [-PprobeBattery=basic\|strings]` |

Tests: `GStrictReaderTest`, `GStrictWriterTest`.

### 15.1 Known deviations

The reader follows this spec. A `GQuotedString` keeps the lexeme it was read from, so the tokens
of every mode re-print byte for byte; two tokens with the same content but different spellings are
not equal, as two numbers `01` and `1` are not. Two framing rules are narrower than in the general reader, which keeps
Marlin's own tolerance: a signed line number is a *malformed line number*, and a field after the
checksum makes the line a *malformed checksum* ([§8.5](#85-framing-errors)). The general
`GBlockReader` still accepts both.

The writer refuses everything the reader rejects. `frame(number, payload)` reads the payload back
and refuses it unless it is one command that passes the same checks as a built one: no line number,
checksum, comment or line break, no `G53` with parameters, no string its mode cannot carry. The
payload is read in the writer's mode. A payload such
as `M32 P "f.gco"` is accepted, because as bytes it is `P` with a string value. The flag-before-string
refusal ([§6.1](#61-pairing-a-letter-with-its-value)) applies to built commands only.

**Line length** ([§2.1](#21-line-length)) is a writer SHOULD, not a reader rule, and neither side
checks it. The general module's `GLineLimit` answers it for a caller.
