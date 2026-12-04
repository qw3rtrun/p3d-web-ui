import {describe, expect, it} from 'vitest'
import {groupStorage, sameFile} from './storage'
import type {GcodeFile, SdFile} from './api/types'

/**
 * `storage.ts`'s matching rule, which is the whole of what this refactor added and is not visible
 * anywhere else: a wrong match renders as a perfectly plausible row, and the case it exists for -
 * a machine with no `Cap:LFN_WRITE`, listing `AVER~A1F.GCO` for a file called
 * `a_very_long_benchy_name.gcode` - cannot be reproduced on the simulator, which has long filenames.
 *
 * `node` environment, no DOM: the function under test is pure, which is why it is a module and not a
 * computed inside `StorageTab.vue`.
 */

function stored(name: string, shortName: string | null = null,
                sizeBytes = 1_000): GcodeFile {
    return {
        id: `id-${name}-${shortName}`,
        name,
        shortName,
        contentHash: 'a'.repeat(64),
        sizeBytes,
        lineCount: 10,
        uploadedAt: '2026-12-01T10:00:00',
        slice: {
            slicer: null, estimatedSeconds: null, filamentMillimetres: null, layerHeight: null,
            known: false,
        },
        thumbnail: false,
    }
}

const onCard = (name: string, size = 1_000): SdFile => ({name, size})

describe('sameFile', () => {
    it('matches the long name a card with long filenames reports', () => {
        expect(sameFile(stored('benchy.gcode'), onCard('benchy.gcode'))).toBe(true)
    })

    it('matches the short name a card without Cap:LFN_WRITE reports instead', () => {
        const file = stored('a_very_long_benchy_name.gcode', 'AVER~A1F.GCO')

        expect(sameFile(file, onCard('AVER~A1F.GCO'))).toBe(true)
        // The long name is still the one an LFN machine would list, so both have to match.
        expect(sameFile(file, onCard('a_very_long_benchy_name.gcode'))).toBe(true)
    })

    it('ignores case on either name', () => {
        expect(sameFile(stored('benchy.gcode'), onCard('BENCHY.GCODE'))).toBe(true)
        expect(sameFile(stored('BENCHY.GCODE'), onCard('benchy.gcode'))).toBe(true)
        expect(sameFile(stored('long.gcode', 'LONG~1.GCO'), onCard('long~1.gco'))).toBe(true)
    })

    it('does not match a different file', () => {
        expect(sameFile(stored('benchy.gcode'), onCard('cube.gcode'))).toBe(false)
        expect(sameFile(stored('benchy.gcode', 'BENC~1.GCO'), onCard('CUBE~1.GCO'))).toBe(false)
    })

    it('never matches on a name nobody has', () => {
        // A stored file with no short name yet against a card entry with no name: two absences are
        // not an equality. The empty entry cannot occur from M20, but a null shortName is the
        // common case and must not become a wildcard.
        expect(sameFile(stored('benchy.gcode', null), onCard(''))).toBe(false)
        // A server that predates the field sends no shortName at all, which arrives as undefined.
        const old = {...stored('benchy.gcode'), shortName: undefined as unknown as string | null}
        expect(sameFile(old, onCard('BENC~1.GCO'))).toBe(false)
        expect(sameFile(old, onCard('benchy.gcode'))).toBe(true)
    })
})

describe('groupStorage', () => {
    it('pairs a stored file with its card entry and leaves the rest alone', () => {
        const matched = stored('benchy.gcode')
        const serverOnly = stored('cube.gcode')
        const foreign = onCard('MYSTERY.GCO', 42)

        const {rows, untracked} = groupStorage([matched, serverOnly],
            [onCard('benchy.gcode'), foreign])

        expect(rows).toEqual([
            {stored: matched, card: {name: 'benchy.gcode', size: 1_000}},
            {stored: serverOnly, card: null},
        ])
        expect(untracked).toEqual([foreign])
    })

    it('pairs through the short name, so a non-LFN machine shows one row and not three', () => {
        const file = stored('a_very_long_benchy_name.gcode', 'AVER~A1F.GCO')

        const {rows, untracked} = groupStorage([file], [onCard('AVER~A1F.GCO')])

        expect(rows[0].card?.name).toBe('AVER~A1F.GCO')
        expect(untracked).toEqual([])
    })

    it('calls every stored file server-only when no listing has arrived', () => {
        const {rows, untracked} = groupStorage([stored('benchy.gcode')], null)

        expect(rows).toEqual([{stored: stored('benchy.gcode'), card: null}])
        // Nothing is known about the card, so nothing can be called untracked.
        expect(untracked).toEqual([])
    })

    it('calls every stored file server-only when the card answered with nothing on it', () => {
        const {rows, untracked} = groupStorage([stored('benchy.gcode')], [])

        expect(rows[0].card).toBeNull()
        expect(untracked).toEqual([])
    })

    it('gives one card entry to one row, so the other keeps its transfer button', () => {
        // Two uploads of the same name with different bytes are two stored files and, on the card,
        // can only ever be one file.
        const newer = stored('benchy.gcode', null, 2_000)
        const older = stored('benchy.gcode', null, 1_000)

        const {rows, untracked} = groupStorage([newer, older], [onCard('benchy.gcode')])

        expect(rows[0].card).not.toBeNull()
        expect(rows[1].card).toBeNull()
        expect(untracked).toEqual([])
    })

    it('shows every card entry exactly once across the two tables', () => {
        const listing = [onCard('benchy.gcode'), onCard('CUBE~1.GCO'), onCard('MYSTERY.GCO')]

        const {rows, untracked} = groupStorage(
            [stored('benchy.gcode'), stored('cube_with_a_long_name.gcode', 'CUBE~1.GCO')], listing)

        const shown = [...rows.map(row => row.card).filter(card => card !== null), ...untracked]
        expect(shown).toHaveLength(listing.length)
        expect(new Set(shown.map(card => card.name)).size).toBe(listing.length)
    })
})
