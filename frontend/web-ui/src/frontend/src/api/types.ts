/**
 * The vocabulary, mirrored from the server - not the browser's own model. Every name here is a type
 * the server already defines, restated so a shape change becomes a type error at the boundary in
 * `client.ts` rather than an `undefined` at render time. If something here stops matching the
 * server, this file is wrong, not the server.
 *
 * Two sources: the farm's own facts come from `:backend:api` (`ConnectionStateChanged`,
 * `MachineJoinedFarm`); anything a printer said comes from `:gcode` under the protocol's own name
 * (`TemperatureRs`, `PositionRs`, `ErrorRs`) - the server keeps no parallel model of the second kind,
 * so these are the only remaining copies, and `EventStreamContractTest` holds them to it.
 */

/** Where a machine's connection is. One enum, server-owned - see `MachineConnectionState`. */
export type ConnectionState =
    | 'OFFLINE'
    | 'CONNECTING'
    | 'ONLINE'
    | 'IDLE'
    | 'BUSY'
    | 'ERROR'

// The states in which a socket is actually up. ONLINE means a socket; IDLE means a firmware that
// has acknowledged something this host sent - a terminal server with nothing plugged into it stops
// at ONLINE, so "can I drive this machine" should ask isUsable, not this.
const LINKED: readonly ConnectionState[] = ['ONLINE', 'IDLE', 'BUSY', 'ERROR']

export function isLinked(state: ConnectionState): boolean {
    return LINKED.includes(state)
}

/** A machine that has proved it takes commands: the firmware acknowledged a block we sent. */
export function isUsable(state: ConnectionState): boolean {
    return state === 'IDLE' || state === 'BUSY'
}

export interface ConnectionDetails {
    host: string
    port: number
}

export interface ConnectionStatus {
    state: ConnectionState
    attempt: number
    reason: string | null
}

/**
 * What a machine turned out to be - `api.model.MachineProfile`.
 *
 * `capabilities` is a map of booleans, not of strings: the server's record is `Map<String,
 * Boolean>`, so `capabilities[x]` compared against `'1'` would type-check and be false on every
 * machine there is - this file said `Record<string, string>` undetected until something here read it.
 *
 * `known` is the server's `isKnown()` getter, written by Jackson as a property - four fields on the
 * wire, three components in the record. A template must call `isKnown()`, since Thymeleaf reads the
 * record and not the payload.
 */
export interface MachineProfile {
    firmware: Record<string, string>
    capabilities: Record<string, boolean>
    learnedAt: string | null
    known: boolean
}

export interface BedVolume {
    x: number
    y: number
    z: number
}

export interface MachineSpec {
    bedVolume: BedVolume | null
    extruderCount: number | null
    nozzleDiameters: number[]
    materials: string[]
    tags: string[]
    declared: boolean
}

/** One machine as the roster describes it - `api.model.Descriptor`. */
export interface Descriptor {
    uuid: string
    name: string
    connection: ConnectionDetails
    state: ConnectionState
    profile: MachineProfile
    spec: MachineSpec
}

/**
 * One sensor - `:gcode`'s `HeaterReading`. `power` is 0..127, Marlin's PWM scale.
 *
 * `target` and `power` are nullable, and null is not zero: a firmware reporting no target has not
 * been asked for one, while a target of zero is a heater on its way off - a distinction the server
 * used to flatten away and no longer does.
 */
export interface HeaterReading {
    current: number
    target: number | null
    power: number | null
}

/**
 * The envelope both streams carry - `api.msg.EventMessage`.
 *
 * `type` is the event's simple class name, a contract with code the compiler cannot see -
 * `EventStreamContractTest` pins it, because this broke silently once already when the UI kept
 * looking for `"TemperatureReported"` after the stream switched to `"OkTemperatureRs"`. Match a
 * reply family with a helper such as {@link isTemperature}, not by writing one of its names.
 */
export interface EventMessage {
    id: string
    type: string
    event: unknown
}

/** `type: "ConnectionStateChanged"` */
export interface ConnectionStateChanged {
    from: ConnectionState
    to: ConnectionState
    attempt: number
    reason: string | null
}

/**
 * `type: "SessionStarted"` - a new link to this machine is up, and everything the server knew about
 * it from the previous session has been forgotten. Carries nothing: the boundary is the whole
 * content, and the envelope's `id` already says which machine.
 *
 * Its scope is the server's, not a list kept here - exactly what the per-printer snapshot holds
 * (today the settings report and the card state), so a panel added to that snapshot inherits it.
 *
 * It does **not** mean the link is up; `ConnectionStateChanged` says that and arrives immediately
 * after, so a page applying messages in order has let go of the old session before it is told there
 * is a new one. Exactly one per established link, including the first.
 *
 * `useSessionScope` in `src/session.ts` is the only thing that should read this - see it for why a
 * panel marks rather than blanks, and why no `OFFLINE` ever arrives across a reconnect.
 */
export type SessionStarted = Record<string, never>

/** The `type` string {@link SessionStarted} arrives under - matched in one place, `session.ts`. */
export const SESSION_STARTED = 'SessionStarted'

/**
 * A temperature line, as `:gcode` decoded it.
 *
 * Two type strings, because `ok` is a type and not a flag: `OkTemperatureRs` answers an `M105`,
 * `BareTemperatureRs` is an unsolicited `M155` auto-report, and a page wants both - match with
 * {@link isTemperature} rather than one name.
 *
 * Every sensor is nullable, including `bed` - a machine with no chamber or no bed reports none.
 */
export interface TemperatureRs {
    hotend: HeaterReading | null
    bed: HeaterReading | null
    chamber: HeaterReading | null
    probe: HeaterReading | null
    cooler: HeaterReading | null
    board: HeaterReading | null
    redundant: HeaterReading | null
    hotends: Record<string, HeaterReading>
    ok: boolean
}

/** The concrete replies a temperature line decodes to - see {@link TemperatureRs}. */
const TEMPERATURES: readonly string[] = ['BareTemperatureRs', 'OkTemperatureRs']

// Whether an EventMessage.type is a temperature reading - the drift that broke the page once
// already (see above); EventStreamContractTest pins both strings on the server side.
export function isTemperature(type: string): boolean {
    return TEMPERATURES.includes(type)
}

/**
 * `type: "PositionRs"` - the answer to asking where the toolhead is.
 *
 * Keyed by the axis letter Marlin used, in millimetres - a map, not named fields, since which axes
 * exist is the machine's business. `counts` is the firmware's internal stepper position, differing
 * from the planner's while moves are still queued, so it is deliberately not what move controls show.
 */
export interface PositionRs {
    axes: Record<string, number>
    counts: Record<string, number>
}

/** `type: "ErrorRs"` - the firmware's own words for something that went wrong. */
export interface ErrorRs {
    message: string
    lastLine: number | null
}

/**
 * One entry in a card listing - `:gcode`'s `SdFile`.
 *
 * `name` is the card's spelling, not the user's: a build without long-filename support reports DOS
 * 8.3 in upper case, so `benchy.gco` is listed as `BENCHY.GCO` - also the name `M23`/`M30` take, so
 * delete and print send back whatever the listing gave rather than what was typed.
 */
export interface SdFile {
    name: string
    size: number
}

/**
 * `type: "SdFileList"` - the whole of `M20`'s answer, in one event.
 *
 * Assembled by the server: the firmware writes `Begin file list`, an entry each, `End file list`,
 * and an entry alone is too common a shape (`<word> <number>`) for the reply decoder to claim - the
 * transport keeps the open listing and publishes one of these on the terminator.
 *
 * An interrupted listing produces nothing at all, not a short list, since a host cannot tell two
 * files from two hundred cut short - a page with no event should say so, never show an empty table.
 *
 * `files` is empty for a card with nothing printable, which is still an answer: `M20` lists only
 * `.gcode`/`.gco`/`.g`, so a file uploaded under another name is on the card but never appears here.
 */
export interface SdFileList {
    files: SdFile[]
}

/**
 * `type: "SdFileOpened"` - `M23`'s answer, naming the file and its size in bytes.
 *
 * The firmware's own measure of what is on the card - a progress bar's denominator, which
 * `SdPrinting` reports a position against.
 */
export interface SdFileOpened {
    file: string
    size: number
}

/**
 * `type: "SdPrinting"` - `M27`'s answer while something is printing from the card: how far the
 * firmware has read into the file, in bytes. `size` is the same number {@link SdFileOpened} named
 * when the file was selected - a progress bar's denominator.
 *
 * Says nothing about whether the print is paused: the firmware answers this for a paused print too,
 * so a page that offers Pause and Resume cannot tell which is live from this event alone.
 */
export interface SdPrinting {
    position: number
    size: number
}

/**
 * `type: "SdNotPrinting"` - `M27`'s other answer: nothing is printing from the card right now.
 * Carries nothing.
 */
export type SdNotPrinting = Record<string, never>

/**
 * `type: "SdCurrentFile"` - `M27 C`'s answer: the name of the file the card has open.
 *
 * One line and **never a position**: `M27` and `M27 C` are two different firmware answers, so a page
 * wanting progress *and* a name reads this beside {@link SdPrinting} rather than expecting one event
 * to carry both.
 *
 * `file` is the **card's** DOS 8.3 spelling, upper case - a file written as `cur.gco` is reported
 * `Current file: CUR.GCO` - so matching it against a stored file has to try `GcodeFile.shortName` as
 * well as `name` (`printingFile` in `src/storage.ts` owns that rule).
 *
 * Null is the firmware's `(no file)`, and it covers "nothing selected", "selected but refused",
 * "finished" and "aborted" alike: this reply does not tell them apart. It can also go null **one
 * round trip before** {@link SdPrinting} stops arriving at the end of a print - measured,
 * `SD printing byte 250/269` and then `Current file: (no file)` - so a reader must tolerate a live
 * `SdPrinting` with no name rather than reading the disagreement as a fault.
 */
export interface SdCurrentFile {
    file: string | null
}

/**
 * `type: "SdCardOk"` - `M21` mounted the card and it answered. Carries nothing.
 *
 * The only way to learn a card is present, since no command asks directly: this event means a card,
 * anything else means none. The failure text is not matched on - never captured, since the
 * simulator always has a card.
 */
export type SdCardOk = Record<string, never>

/**
 * What the slicer said about a stored file - `api.files.SliceInfo`.
 *
 * All four values are nullable by design, and null is not zero: a file from an unrecognised slicer
 * carries none of them - `SliceInfo.unknown()` is a real value, not a failure, and the file is still
 * printable. Rendering a missing estimate as "0 min" would claim the print takes no time.
 *
 * `known` is the server's `isKnown()` getter, serialised as a property - five fields on the wire,
 * not four - true when any one of the others was read. `slice` itself is never absent or null:
 * `GcodeFile`'s compact constructor substitutes `SliceInfo.unknown()`, so render by checking `known`.
 *
 * On the wire: `estimatedSeconds` is a JSON number in seconds (`3661`, from Java's `Long`), never
 * formatted. `filamentMillimetres` keeps `BigDecimal`'s scale (`1234.5000` in the response text,
 * `1234.5` after `JSON.parse`) and is always millimetres whatever unit the file used - Cura's
 * `;Filament used: 1.2345m` is stored as `1234.5000`; never render it raw. `layerHeight` is
 * millimetres (`0.2`). `format.ts` turns the first two into something a person reads.
 */
export interface SliceInfo {
    slicer: string | null
    estimatedSeconds: number | null
    filamentMillimetres: number | null
    layerHeight: number | null
    known: boolean
}

/**
 * What the file's first layer asks for, in degrees Celsius - `api.files.Preheat`.
 *
 * **Null wherever this appears, and null is not zero.** A file that named no usable first-layer
 * temperature carries none at all - Cura writes no settings block, a hand-written file writes
 * nothing - and that is exactly why the server does not flatten it to `{hotend: 0, bed: 0}`: zero is
 * a request to heat nothing, absence is nobody having said. Never coalesce it, and never render
 * `0 °C` for it.
 */
export interface Preheat {
    hotend: number
    bed: number
}

/**
 * Everything the slicer wrote about one file - `GET /api-files/{id}/metadata`.
 *
 * Keys are the slicer's own names, lower-cased (`first_layer_temperature`, `filament_type`,
 * `estimated printing time (normal mode)` - spaces and brackets included). **Values are strings and
 * stay strings**, kept exactly as the slicer wrote them, so a reader must survive all four of: `nil`
 * (PrusaSlicer's placeholder) and other non-numeric text where a number looks likely, a comma list
 * (`215,215`, one entry per extruder), a `;` mid-value, and non-ASCII text with literal `\n`
 * sequences in it (`start_gcode` does the last three at once). Render as text; never `parseFloat`.
 *
 * `{}` for a file nothing could be read from, 404 for an id the farm does not hold. Roughly 15-20
 * keys for a PrusaSlicer file, which is why it is a request of its own rather than part of a listing.
 */
export type FileMetadata = Record<string, string>

/**
 * One file the server holds - `api.files.GcodeFile`. `sizeBytes` is an upload's denominator.
 *
 * Ten fields, matching the record's ten components - this file carried six for a while, missing
 * `slice`, so everything the slicer said was parsed and stored and then discarded in the browser.
 * `GcodeFileContractTest` is what notices now.
 *
 * `shortName` is the DOS-8.3 name this same file goes by on a card, and it is null for nearly every
 * file: one is generated and recorded only the first time a machine without `Cap:LFN_WRITE` needs
 * this file, so null means "never generated" and never "the name fits". Matching a stored file
 * against an `M20` listing therefore has to try both names.
 *
 * `preheat` is here rather than behind {@link FileMetadata} so a listing of twenty files stays one
 * request - a row can show the first layer's temperatures, and offer to start heating, without
 * asking for anything more.
 */
export interface GcodeFile {
    id: string
    name: string
    shortName: string | null
    contentHash: string
    sizeBytes: number
    lineCount: number
    uploadedAt: string
    slice: SliceInfo
    // Whether `files.thumbnailUrl(id)` has a picture behind it. A flag, never the image: a listing
    // carries no picture bytes, and the page fetches only the ones it shows.
    thumbnail: boolean
    preheat: Preheat | null
}

/**
 * How a transfer to the card ended, which decides what is on the card - `SdUploadState`.
 *
 * `CANCELLED` sent its `M29`, so the file is short but closed (safe to delete, not to print);
 * `FAILED` may not have, since an emergency stop preempts the transfer with no close behind it,
 * leaving the file open until the next reset. Showing both as "did not finish" hides that difference.
 */
export type SdUploadState = 'UPLOADING' | 'DONE' | 'CANCELLED' | 'FAILED'

/**
 * `type: "SdUploadProgressed"` - how far a transfer to the card has got.
 *
 * Two counts, not interchangeable: `bytesSent`/`bytesTotal` is the exact progress bar, since the
 * stored file's size is known up front. `blocksSent` has no total on purpose - sliced files drop
 * comments and blank lines, so `lineCount` is only an upper bound; show the number, never divide by
 * `lineCount`.
 *
 * `file` is the name on the card, which may differ from what was asked for if the server had to add
 * a printable extension (`M20` lists nothing else) - this is how the page learns what it became.
 *
 * `binary` is which transfer the server actually ran, not what was asked for: a request for the
 * binary protocol on a machine that does not report `BINARY_FILE_TRANSFER` is refused rather than
 * downgraded, so this says ASCII only when ASCII was asked for. The states below mean the same
 * thing either way.
 *
 * `trimmed` is the same kind of fact and not an echo of the request: it says whether comments and
 * blank lines were stripped out of what reached the card. An ASCII transfer strips them
 * unconditionally, so this is true there whatever was asked for; a binary transfer copies the file
 * byte for byte unless trimming was requested, so there it is the request. Which is why a page
 * showing what happened reads this rather than the checkbox the operator ticked.
 *
 * `preheat` is the same kind of fact again: the temperatures the server actually started heating to
 * alongside the transfer, null when it heated nothing. Not an echo of the request either - a tick on
 * a file that named no first-layer temperature leaves this null.
 *
 * Arrives about once a second while running, and once more, exact, when it ends.
 */
export interface SdUploadProgressed {
    file: string
    state: SdUploadState
    bytesSent: number
    bytesTotal: number
    blocksSent: number
    reason: string | null
    binary: boolean
    trimmed: boolean
    preheat: Preheat | null
}

/**
 * `type: "SettingsReport"` - the whole of one settings answer, in one event (issue #35): a full
 * `M503` dump, or a lone read-back like a bare `M92`'s answer - both fold into this on the server,
 * uniformly, one wire shape for the family whatever its length. A previous shape sent sections and
 * values as separate stream events for a panel to reassemble; that was reopened in favour of one
 * event per read.
 *
 * `entries` carries sections and values interleaved in firmware order exactly as the dump arrived -
 * a value belongs to the most recent section ahead of it, if any (`M503 S0` writes values with no
 * headings at all). **Each entry has no type tag of its own**: a section has `title`, a value has
 * `code`/`command`, and the two shapes are disjoint by field name - see {@link isSettingsSection}.
 */
export interface SettingsReport {
    entries: SettingsReportEntry[]
}

/**
 * A heading in a {@link SettingsReport}, naming the group of values under it.
 *
 * `title` can contain its own punctuation - `Acceleration (units/s2) (P<print-accel>
 * R<retract-accel> T<travel-accel>)` is one real section name - so it is rendered as text, never
 * parsed. Eleven sections on the measured build, one of which ("Material heatup parameters") holds
 * two values.
 */
export interface SettingsReportSection {
    title: string
}

/**
 * One setting inside a {@link SettingsReport}, as the G-code that would restore it.
 *
 * The report is G-code, deliberately: `command` is the firmware's own line - `M92 X80.00 Y80.00
 * Z400.00 E500.00` - with no parsed model on the server, since the report already carries Marlin's
 * command set and a second number model would be a second place for scale rules to drift. A control
 * wanting editable fields tokenises the text here, in the browser.
 *
 * `code` is the head (`M92`, `G21`) in the firmware's own casing, what a view switches on - not
 * unique within a report, since both `M145` preset lines carry the same code, so it is not a key.
 *
 * A trailing comment stays in `command` verbatim (`G21 ; (mm)`), so tokenising it must stop at `;`.
 */
export interface SettingsReportValue {
    code: string
    command: string
}

/** One line of a {@link SettingsReport} - a {@link SettingsReportSection} or a
 * {@link SettingsReportValue}, told apart structurally; see {@link isSettingsSection}. */
export type SettingsReportEntry = SettingsReportSection | SettingsReportValue

/** The structural discriminator for a {@link SettingsReportEntry} - there is no `type` field per
 * entry, only per message, so a reader checks for the field a section alone has. */
export function isSettingsSection(entry: SettingsReportEntry): entry is SettingsReportSection {
    return 'title' in entry
}

/**
 * `type: "EndstopReport"` - the whole of `M119`'s answer, in one event (issue #35). The server
 * folds the firmware's heading and one line per endstop into this before it ever reaches the
 * browser - never one event per endstop, which is what a previous shape sent and was reopened.
 *
 * `states` replaces wholesale on every read, never merges: `M119` always reports every endstop it
 * has, so there is nothing partial to combine with what came before.
 */
export interface EndstopReport {
    states: EndstopState[]
}

/**
 * `type: "BedMeshReport"` - a whole leveling mesh, as the firmware printed it after a `G29` or for
 * an `M420 V1`; the server folds its rows into this one event. `rows[y][x]` in millimetres, **front
 * row first** (Marlin probes from the front-left), every row the same length. **`null` is a point
 * never probed, not zero** - zero is a measurement exactly at the reference height. Replaces any
 * earlier mesh wholesale; kept by the server, so a page opened later is handed the last one.
 */
export interface BedMeshReport {
    rows: (number | null)[][]
}

/**
 * One endstop inside an {@link EndstopReport}.
 *
 * `name` is the firmware's own spelling and is all the identity an endstop has: `x_min`, `y_max`,
 * `z_probe`, `probe_en`, `filament`, plus duplicates like `x2_min` and `z3_min`. Which names a
 * machine reports, how many, and in what order is the machine's business
 * (`Endstops::report_states`) - the measured build answers three, a delta or an IDEX answers a
 * different set - so a panel renders what arrives and never keys on a fixed list.
 *
 * `triggered` is a real boolean, not Marlin's `open`/`TRIGGERED` text: the decode happens on the
 * server, so nothing here compares strings.
 */
export interface EndstopState {
    name: string
    triggered: boolean
}

/**
 * `type: "EepromReport"` - `M504`'s verdict on the stored settings.
 *
 * A message, not a boolean, and a page must render it as one: `echo:EEPROM OK` is what MarlinSim
 * writes and the only answer ever measured - the failure text is unknown, since the simulator has
 * no way to be asked for a corrupt EEPROM, so there is nothing to derive a tick or cross from.
 */
export interface EepromReport {
    message: string
}

/**
 * `type: "UnknownCommand"` - the firmware refusing something it does not have.
 *
 * `command` is what it did not recognise, quoted back. `command === 'M503'` is how a page learns
 * this build has no settings report: Marlin's `DISABLE_M503` removes it from a firmware that still
 * stores settings fine, and `M115` says nothing about it under any spelling (checked against the
 * simulator's 38 `Cap:` lines) - unlike the EEPROM capability, this can only be learned by asking
 * and being refused.
 */
export interface UnknownCommand {
    command: string
}

/**
 * `type: "ActionRs"` - an `//action:` line, the firmware asking the host for something.
 *
 * `M500`'s confirmation arrives as one of these: `action: 'notification'`, `argument: 'Settings
 * Stored'`. `argument` is nullable, since plenty of actions carry no payload.
 */
export interface ActionRs {
    action: string
    argument: string | null
}

/**
 * `type: "PidTuneStarted"` - an `M303` has entered the autotune routine. Carries nothing: that it
 * began is the whole content, and the envelope's `id` already says which machine.
 *
 * Not every run produces one. A refusal that never entered the routine - `Bad heater id`, or a
 * target the build will not take - answers {@link PidTuneFailed} with no start line at all (measured:
 * `M303 E5 C3 S200` failed in 4 ms with no `PID Autotune start`), so a page must not wait for this
 * before considering a run under way. `PidAutotune.vue` says which signal it uses and why.
 */
export type PidTuneStarted = Record<string, never>

/**
 * `type: "PidTuneCycle"` - one autotune cycle completed, as the firmware's own working figures:
 * ` bias: 22 d: 22 min: 199.55 max: 200.56 Ku: 55.46 Tu: 6.08`.
 *
 * **The two nullable pairs are complementary, and the numbering is the one missing at the end.**
 * `ku`/`tu` are computed on the last cycle only; `cycle`/`of` come from an `//action:` notice glued to
 * the end of the same line (`max: 209.37//action:notification PID Cycles 1/3`), which the last cycle
 * does not carry because it carries `Ku:`/`Tu:` instead. Measured on this stream, a 3-cycle run:
 *
 * ```
 * {"bias":23,"d":23,"min":199.72,"max":209.37,"ku":null,"tu":null,"cycle":1,"of":3}
 * {"bias":22,"d":22,"min":199.69,"max":200.56,"ku":null,"tu":null,"cycle":2,"of":3}
 * {"bias":21,"d":21,"min":199.57,"max":200.56,"ku":54.47,"tu":6.24,"cycle":null,"of":null}
 * ```
 *
 * So **count these events rather than reading `cycle`/`of`**: the final cycle - the one a progress
 * readout most needs to show as done - is the one with no number on it.
 */
export interface PidTuneCycle {
    bias: number
    d: number
    min: number
    max: number
    ku: number | null
    tu: number | null
    cycle: number | null
    of: number | null
}

/**
 * `type: "PidTuneResult"` - the constants a cycle arrived at, complete on one event:
 * ` Kp: 33.28 Ki: 10.95 Kd: 25.29`.
 *
 * **Arrives once per cycle from cycle 3 onward and converges** - a measured C10 run emitted eight of
 * these, `Kp` falling 44.56, 40.03, 36.34, 33.28 and then steady - so the latest is the current best
 * estimate and the earlier ones are working values, not alternatives. It is only applicable once
 * {@link PidTuneFinished} has arrived; a {@link PidTuneFailed} leaves no applicable result at all.
 *
 * Nothing is stored by the firmware either way: `M503`'s `M301 P22.20 I1.08 D114.00` was
 * byte-identical before and after a completed run. Applying is a separate operator action - see
 * `printer().applyPidConstants`.
 */
export interface PidTuneResult {
    kp: number
    ki: number
    kd: number
}

/**
 * `type: "PidTuneFinished"` - the run completed. `message` is the firmware's own sentence with the
 * `PID Autotune finished! ` prefix already off it, rendered verbatim - measured on this stream:
 * `Put the last Kp, Ki and Kd constants from below into Configuration.h`. "Below" is this build's own
 * wording where Marlin's source says "above", and it is literally below: three `#define DEFAULT_K*`
 * lines follow, repeating {@link PidTuneResult}'s numbers.
 */
export interface PidTuneFinished {
    message: string
}

/**
 * `type: "PidTuneFailed"` - the run did not produce constants. `reason` is the firmware's words
 * after `PID Autotune failed! `, rendered verbatim: `Temperature too high`, `Bad heater id`,
 * `timeout` (lower case, where its own `//action:` notice capitalises it).
 *
 * `Temperature too high` is a refusal of the **current** temperature, not of the requested one -
 * measured twice over, `S200` refused at 230 C and run at 218 C, and `S20` refused outright at 200 C -
 * so the action it calls for is letting the hotend cool and asking again.
 *
 * **Whether a {@link PidTuneStarted} came first tells the two kinds of refusal apart**, measured on
 * this stream: `M303 E5` and `M303 E-1` each answered `Bad heater id` with no start event at all,
 * while the `Temperature too high` above arrived after one. A page must therefore not treat
 * `PidTuneStarted` as the thing that opens a run.
 */
export interface PidTuneFailed {
    reason: string
}

/**
 * Which way a line crossed the wire. Two values and no more - a third would be a case the Terminal
 * tab has no arm for, which `EventStreamContractTest.theTwoDirectionsReachTheBrowserByName` pins.
 */
export type TerminalDirection = 'SENT' | 'RECEIVED'

/**
 * `type: "TerminalTraffic"` - one line as it crossed the wire, on the console's own stream.
 *
 * `raw` is never a reconstruction, and for `SENT` that means the **framed** block (`N12 M105*31`),
 * not the four characters the operator typed: the `N` word and the checksum are added by the send
 * window, and the difference between the two is exactly where a line-numbering fault lives. Render
 * it as-is.
 *
 * `decodedAs` is the reply's simple class name and is **null for a lot of ordinary traffic** - 10 of
 * 106 received lines in the measured session (the whole simulator boot banner) reach no decoder at
 * all. Null is an annotation nobody could make, not an error and not a line to hide; the key is
 * always present, so a browser can tell "nothing claimed it" from "this build reports no decodes".
 * A name rather than the reply itself because `EventMessage` declares its payload as `Object` with
 * no type information, so a nested reply would arrive as anonymous fields.
 *
 * `at` is epoch milliseconds, a number so nothing here needs a date parser. It is what makes a
 * console honest: this is the one stream in the farm that **replays** (its last 256 lines), so the
 * first burst after connecting is history and the time is what says so.
 */
export interface TerminalTraffic {
    direction: TerminalDirection
    raw: string
    decodedAs: string | null
    at: number
}

/** The `type` string {@link TerminalTraffic} arrives under - matched in `TerminalTab.vue` alone. */
export const TERMINAL_TRAFFIC = 'TerminalTraffic'

/** `type: "MachineJoinedFarm"` - a printer registered while the page was open. */
export interface MachineJoinedFarm {
    name: string
}

/** `type: "MachineLeftFarm"` - and one deleted. Carries nothing but the id in the envelope. */
export type MachineLeftFarm = Record<string, never>

/** The roles the filter chain enforces. The UI uses them to decide what to *offer*, never to guard. */
export type FarmRole = 'VIEWER' | 'OPERATOR' | 'ADMIN'

export interface Account {
    username: string
    role: FarmRole
    enabled: boolean
}
