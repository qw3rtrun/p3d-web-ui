import {describe, expect, it} from 'vitest'
import {fileDetail, fileTooltip, sliceSummary, timeOfDay} from './format'
import type {GcodeFile, SliceInfo} from './api/types'

/**
 * `format.ts`'s own rule, in its own words: a bad conversion looks exactly as plausible as a good
 * one, so each primitive is a call with the expected string beside it.
 *
 * The two #201 added: {@link timeOfDay} and {@link sliceSummary}. The instants are built with
 * `new Date(y, m, d, h, m)` rather than a fixed epoch number, because the function renders *local*
 * time - a UTC constant would assert the machine's timezone instead of the formatting.
 */
describe('timeOfDay', () => {
    const at = (hours: number, minutes: number) =>
        new Date(2026, 11, 10, hours, minutes, 30, 500).getTime()

    it('is a wall clock to the minute', () => {
        expect(timeOfDay(at(17, 42))).toBe('17:42')
    })

    it('pads both halves, so the reading never changes width', () => {
        expect(timeOfDay(at(9, 5))).toBe('09:05')
        expect(timeOfDay(at(0, 0))).toBe('00:00')
    })

    it('drops the seconds rather than rounding into the next minute', () => {
        // 17:42:30.500 is not 17:43: an arrival time to the minute should not claim to know which
        // side of the half-minute an estimate fell on.
        expect(timeOfDay(at(17, 42))).toBe('17:42')
    })

    it('is null for null and for nonsense, as every primitive here is', () => {
        expect(timeOfDay(null)).toBeNull()
        expect(timeOfDay(Number.NaN)).toBeNull()
        expect(timeOfDay(Number.POSITIVE_INFINITY)).toBeNull()
        expect(timeOfDay(-1)).toBeNull()
    })
})

/**
 * The primitive `fileDetail` was split out of, so that a caption with no room to explain itself can
 * render nothing instead of an apology - `PrinterMonitor.vue`'s card-print island. The second case is
 * the whole reason it exists; the pair below also pins that `fileDetail` still answers its own
 * sentence over the top of it, since `StorageTab.vue`'s row title is that sentence.
 */
describe('sliceSummary', () => {
    const UNREAD: SliceInfo = {
        slicer: null, estimatedSeconds: null, filamentMillimetres: null, layerHeight: null,
        known: false,
    }

    const file = (slice: Partial<SliceInfo>, preheat: GcodeFile['preheat'] = null): GcodeFile => ({
        id: 'id', name: 'cube.gcode', shortName: null, contentHash: 'a'.repeat(64), sizeBytes: 4_000,
        lineCount: 100, uploadedAt: '2026-12-01T10:00:00', slice: {...UNREAD, ...slice},
        thumbnail: false, preheat,
    })

    it('is the parts the slicer stated, in one line', () => {
        const summary = sliceSummary(
            file({slicer: 'PrusaSlicer', layerHeight: 0.2}, {hotend: 240, bed: 75}))
        expect(summary).toBe('PrusaSlicer · 0.2 mm layers · first layer 240 °C hotend / 75 °C bed')
        // A file carrying a settings fence and no summary line still has something to say.
        expect(sliceSummary(file({}, {hotend: 215, bed: 60})))
            .toBe('first layer 215 °C hotend / 60 °C bed')
    })

    it('is null for a file that stated none of them, where fileDetail is a sentence', () => {
        const nothing = file({})
        expect(sliceSummary(nothing)).toBeNull()
        expect(fileDetail(nothing))
            .toBe('No slicer summary could be read from this file. It is still printable.')
        // `known` is read by fileDetail alone, and only once the parts are empty.
        expect(sliceSummary(file({known: true, estimatedSeconds: 4_800}))).toBeNull()
        expect(fileDetail(file({known: true, estimatedSeconds: 4_800})))
            .toBe('The slicer did not name itself.')
    })
})

/**
 * The Storage tab's row tooltip (issue #214): the short name a file has on every card, which nothing
 * else on the row shows, above the same {@link fileDetail} sentence the row carried before.
 */
describe('fileTooltip', () => {
    const file = (shortName: string | null): GcodeFile => ({
        id: 'id', name: 'a_very_long_benchy_name.gcode', shortName, contentHash: 'a'.repeat(64),
        sizeBytes: 4_000, lineCount: 100, uploadedAt: '2026-12-01T10:00:00',
        slice: {slicer: 'PrusaSlicer', estimatedSeconds: null, filamentMillimetres: null, layerHeight: null,
            known: true},
        thumbnail: false, preheat: null,
    })

    it('names the card name first, then the slicer detail', () => {
        expect(fileTooltip(file('AVER~A1F.GCO'))).toBe('On a card as AVER~A1F.GCO\nPrusaSlicer')
    })

    it('is the slicer detail alone for a file not yet given a short name', () => {
        expect(fileTooltip(file(null))).toBe('PrusaSlicer')
    })
})
