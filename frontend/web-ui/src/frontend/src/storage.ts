import type {GcodeFile, SdFile} from './api/types'

/**
 * Which of the server's files are also on a machine's card, and which of the card's files the server
 * has never heard of.
 *
 * A pure function in a module rather than a computed in `StorageTab.vue`, for the same reason
 * `format.ts` is one: a wrong match looks exactly as plausible as a right one, and the only way to
 * see the difference is a call with an expected grouping beside it (`storage.test.ts`). Nothing here
 * touches Vue, a DOM node or the clock.
 *
 * **The rule: a card entry names a stored file if it equals that file's `name` or its `shortName`.**
 * The second half is the whole point. `M20` reports a real long name only on a build that announced
 * `Cap:LFN_WRITE`; without it the card answers DOS-8.3 upper case, so a file this very server
 * uploaded comes back as `AVER~A1F.GCO` and nothing a page compares against `name` will ever match
 * it. `shortName` is what this server generated and remembered for that machine
 * (`GcodeFileService.rememberShortName`), and is the only thing the two listings have in common.
 */

/** One row of the combined table: a stored file, and the card entry that is the same file. */
export interface FileRow {
    stored: GcodeFile
    /** Null for a stored file the card does not have - the row that offers a transfer. */
    card: SdFile | null
}

export interface StorageGroups {
    /** In the order `stored` was given. A row with a `card` is on both; one without is server-only. */
    rows: FileRow[]
    /** Card entries no row claimed - on the machine, unknown to the server. */
    untracked: SdFile[]
}

/**
 * Compared without case. DOS-8.3 is conventionally upper case and nothing here can verify whether a
 * given firmware echoes a long name back byte for byte or normalises it, so the strict comparison
 * risks the exact miss this grouping exists to prevent. The loose one risks very little in return:
 * FAT itself is case-insensitive, so two card entries differing only in case cannot coexist on one
 * card, and the worst a false positive can do is attach one of two same-named stored files' slicer
 * summary to a card entry that can only be one of them anyway.
 *
 * An empty or absent name matches nothing. `shortName` is null until a machine has needed one, and
 * is `undefined` rather than null on any response from a server that predates the field, so this
 * must not treat either as "no name on both sides, therefore equal".
 */
function named(cardName: string, candidate: string | null): boolean {
    return !!candidate && candidate.toLowerCase() === cardName.toLowerCase()
}

/** Whether this card entry and this stored file are the same file - see the module doc. */
export function sameFile(stored: GcodeFile, card: SdFile): boolean {
    return !!card.name && (named(card.name, stored.name) || named(card.name, stored.shortName))
}

/**
 * The two tables' contents, with the invariant that **every card entry appears exactly once across
 * them**: a card entry is claimed by the first stored file it names and is untracked only if no
 * stored file named it. Claiming matters for duplicate names alone - two uploads of `benchy.gcode`
 * with different bytes are two stored rows and one card entry, and the one that did not claim it
 * keeps a working transfer button rather than both rows pretending to be what is on the card.
 *
 * A null listing is a listing that never arrived, not an empty card (`SdFileList`'s own doc), so
 * there is nothing to match against and nothing that can honestly be called untracked: every stored
 * file is server-only and the untracked list is empty. An empty listing - a real answer from a card
 * with nothing printable - groups to exactly the same thing by itself.
 */
export function groupStorage(stored: readonly GcodeFile[],
                             listed: readonly SdFile[] | null): StorageGroups {
    if (listed === null) {
        return {rows: stored.map(file => ({stored: file, card: null})), untracked: []}
    }

    const claimed = new Set<number>()
    const rows = stored.map<FileRow>(file => {
        const at = listed.findIndex((entry, index) => !claimed.has(index) && sameFile(file, entry))
        if (at < 0) {
            return {stored: file, card: null}
        }
        claimed.add(at)
        return {stored: file, card: listed[at]}
    })

    return {rows, untracked: listed.filter((_, index) => !claimed.has(index))}
}
