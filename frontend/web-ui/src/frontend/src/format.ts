import type {GcodeFile, Preheat, SliceInfo} from './api/types'

/**
 * Numbers from the server, turned into something a person reads.
 *
 * Pure functions in a module rather than expressions in a template, since a bad conversion looks
 * exactly as plausible as a good one (`3661` and `1h 1m` are the same fact) - nothing here touches
 * Vue, a DOM node or the clock, so each is a call with an expected string beside it the moment there
 * is a runner to put it in.
 *
 * Null in, null out: the primitives return null for "nobody said" rather than a placeholder, so the
 * sentence a page shows for an unknown value is made in exactly one place - {@link NOT_STATED}.
 */

// Not `0`, which would claim a print takes no time and uses no filament, and not an error - a file
// nothing could be read from is still printable.
export const NOT_STATED = 'not stated'

/**
 * Seconds as a human duration: `3661` is `1h 1m`.
 *
 * Coarse and deliberately asymmetric: each magnitude drops the one below the one below it, and a
 * zero remainder is left out entirely (`7200` is `2h`, not `2h 0m`). Days exist because multi-day
 * prints do.
 *
 * Returns null for null and for anything not a usable count of seconds - a negative estimate is not
 * a duration, and this should not repeat a slicer's bad arithmetic back as fact.
 */
export function duration(seconds: number | null): string | null {
    if (seconds === null || !Number.isFinite(seconds) || seconds < 0) {
        return null
    }
    if (seconds < 60) {
        return 'under a minute'
    }

    const minutes = Math.floor(seconds / 60)
    if (minutes < 60) {
        return `${minutes}m`
    }

    const hours = Math.floor(minutes / 60)
    if (hours < 24) {
        const rest = minutes % 60
        return rest === 0 ? `${hours}h` : `${hours}h ${rest}m`
    }

    const days = Math.floor(hours / 24)
    const rest = hours % 24
    return rest === 0 ? `${days}d` : `${days}d ${rest}h`
}

/**
 * Filament length as a human measure: `1234.5` millimetres is `1.23 m`.
 *
 * The server's unit is millimetres and nobody thinks in them: over a metre is shown in metres to two
 * places, below that whole millimetres - `0.45 m` for a benchmark cube reads as a rounding error.
 *
 * Null and nonsense are null, as in {@link duration}.
 */
export function filament(millimetres: number | null): string | null {
    if (millimetres === null || !Number.isFinite(millimetres) || millimetres < 0) {
        return null
    }
    if (millimetres < 1000) {
        return `${Math.round(millimetres)} mm`
    }
    return `${(millimetres / 1000).toFixed(2)} m`
}

/** A byte count in the largest unit that leaves a number worth reading. */
export function fileSize(bytes: number): string {
    if (bytes < 1024) {
        return `${bytes} B`
    }
    if (bytes < 1024 * 1024) {
        return `${(bytes / 1024).toFixed(1)} KB`
    }
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

/**
 * Seconds as a stopwatch: `95` is `1:35`, `3700` is `1:01:40`.
 *
 * The measure for something being watched while it happens - how long a transfer has been running
 * and how much of it is left - where {@link duration}'s coarseness would read "under a minute" for
 * most of one and then jump. Seconds are always two digits so the reading does not change width
 * under itself; the hour only appears when there is one.
 *
 * Null and nonsense are null, as in {@link duration}.
 */
export function clock(seconds: number | null): string | null {
    if (seconds === null || !Number.isFinite(seconds) || seconds < 0) {
        return null
    }
    const pad = (value: number) => String(value).padStart(2, '0')
    const whole = Math.round(seconds)
    const hours = Math.floor(whole / 3600)
    const minutes = Math.floor((whole % 3600) / 60)
    const rest = whole % 60
    return hours === 0 ? `${minutes}:${pad(rest)}` : `${hours}:${pad(minutes)}:${pad(rest)}`
}

/**
 * A rate in {@link fileSize}'s units: `1468006` bytes a second is `1.4 MB/s`.
 *
 * Null and nonsense are null, as in {@link duration} - a rate nothing can be divided to get yet is
 * not zero bytes a second.
 */
export function transferRate(bytesPerSecond: number | null): string | null {
    if (bytesPerSecond === null || !Number.isFinite(bytesPerSecond) || bytesPerSecond < 0) {
        return null
    }
    return `${fileSize(Math.round(bytesPerSecond))}/s`
}

/**
 * Epoch milliseconds as a local wall-clock time, to the millisecond: `14:03:21.472`.
 *
 * The console's measure, so the date is deliberately absent and the milliseconds deliberately are
 * not: two lines of a protocol log are routinely a few milliseconds apart, and whether an `ok` came
 * back before or after the next block went out is the question a reader is asking. Fixed-width, so a
 * monospace column lines up.
 *
 * Not `toLocaleTimeString`, which drops the milliseconds and would re-introduce a date on some
 * locales.
 */
export function wireTime(epochMillis: number): string {
    const at = new Date(epochMillis)
    const pad = (value: number, width = 2) => String(value).padStart(width, '0')
    return `${pad(at.getHours())}:${pad(at.getMinutes())}:${pad(at.getSeconds())}`
        + `.${pad(at.getMilliseconds(), 3)}`
}

/**
 * Epoch milliseconds as a local wall-clock time, to the minute: `17:42`.
 *
 * The measure for something that will happen - when a print is expected to finish - where
 * {@link wireTime}'s milliseconds would claim a precision an estimate does not have. No date, since
 * nothing this is used for is further off than a day and "about 17:42" tomorrow reads the same.
 *
 * Null and nonsense are null, as in {@link duration}, so an unfinishable estimate cannot render as
 * a time in 1970.
 */
export function timeOfDay(epochMillis: number | null): string | null {
    if (epochMillis === null || !Number.isFinite(epochMillis) || epochMillis < 0) {
        return null
    }
    const at = new Date(epochMillis)
    const pad = (value: number) => String(value).padStart(2, '0')
    return `${pad(at.getHours())}:${pad(at.getMinutes())}`
}

/** How long the slicer thinks the print takes, or {@link NOT_STATED}. */
export function estimate(slice: SliceInfo): string {
    return duration(slice.estimatedSeconds) ?? NOT_STATED
}

/** How much filament the slicer thinks the print uses, or {@link NOT_STATED}. */
export function filamentUsed(slice: SliceInfo): string {
    return filament(slice.filamentMillimetres) ?? NOT_STATED
}

/**
 * The two first-layer temperatures, long for a sentence and short for a badge: `240 °C hotend /
 * 75 °C bed` and `240/75`.
 *
 * Null for a file that named none, as everywhere else `Preheat` appears - and null again for
 * nonsense, as in {@link duration}, so neither reading can ever show a `NaN °C` or claim a heater
 * was set to zero.
 */
export function preheatDetail(preheat: Preheat | null): string | null {
    return readable(preheat) ? `${preheat.hotend} °C hotend / ${preheat.bed} °C bed` : null
}

export function preheatPair(preheat: Preheat | null): string | null {
    return readable(preheat) ? `${preheat.hotend}/${preheat.bed}` : null
}

function readable(preheat: Preheat | null): preheat is Preheat {
    return preheat !== null
        && Number.isFinite(preheat.hotend) && Number.isFinite(preheat.bed)
}

/**
 * The rest of what the slicer said about one file - the program's name, the layer height and what its
 * first layer wants, detail that does not earn a column of its own - or **null when it said none of
 * them**.
 *
 * Null rather than a sentence, because what nothing looks like is the call site's to decide:
 * {@link fileDetail} is a tooltip with room to explain itself, while an inline caption rendered
 * beside {@link estimate} and {@link filamentUsed} has none and renders nothing at all. Three
 * statements of one nothing - {@link NOT_STATED} twice and then an apology for it - is what putting
 * the tooltip inline produced.
 */
export function sliceSummary(file: GcodeFile): string | null {
    const parts: string[] = []
    if (file.slice.slicer !== null) {
        parts.push(file.slice.slicer)
    }
    if (file.slice.layerHeight !== null) {
        parts.push(`${file.slice.layerHeight} mm layers`)
    }
    const preheat = preheatDetail(file.preheat)
    if (preheat !== null) {
        parts.push(`first layer ${preheat}`)
    }
    return parts.length > 0 ? parts.join(' · ') : null
}

/**
 * {@link sliceSummary} as one line for a tooltip, where a file with nothing read gets a sentence
 * explaining that rather than a blank or three repetitions of {@link NOT_STATED}. `known` is read
 * here and nowhere else.
 *
 * The parts come first and the `known` sentence is only the fallback, which is deliberate and a
 * change from when `preheat` did not exist: a file carrying a settings fence but no summary line has
 * something to say - `first layer 240 °C hotend / 75 °C bed` - and used to be told "No slicer summary
 * could be read". The sentence is for a file that yielded nothing at all, not for one that yielded
 * nothing of the first two kinds.
 */
export function fileDetail(file: GcodeFile): string {
    const summary = sliceSummary(file)
    if (summary !== null) {
        return summary
    }
    return file.slice.known
        ? 'The slicer did not name itself.'
        : 'No slicer summary could be read from this file. It is still printable.'
}

/**
 * A stored file's row tooltip on the Storage tab: the short name it has on every card, then
 * {@link fileDetail}. The short name comes first because it is the one thing on the row a viewer
 * cannot see otherwise, and the name the printer's own screen shows (issue #214). A file with no
 * short name - stored before #214, until the server's startup backfill reaches it - gets
 * {@link fileDetail} alone, not a line saying nothing.
 */
export function fileTooltip(file: GcodeFile): string {
    const detail = fileDetail(file)
    return file.shortName ? `On a card as ${file.shortName}\n${detail}` : detail
}
