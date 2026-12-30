// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount} from '@vue/test-utils'
import {groupStorage, printingFile, sameFile} from './storage'
import StorageTab from './components/StorageTab.vue'
import type {
    EventMessage, FarmRole, FileMetadata, GcodeFile, Preheat, SdFile, SdUploadProgressed,
} from './api/types'

/**
 * `storage.ts`'s matching rule, which is the whole of what this refactor added and is not visible
 * anywhere else: a wrong match renders as a perfectly plausible row, and the case it exists for -
 * a machine with no `Cap:LFN_WRITE`, listing `AVER~A1F.GCO` for a file called
 * `a_very_long_benchy_name.gcode` - cannot be reproduced on the simulator, which has long filenames.
 *
 * That rule is pure, which is why it is a module and not a computed inside `StorageTab.vue`. The
 * second half of this file mounts that component instead - hence the `happy-dom` docblock above,
 * which is per-file so the rest of the suite keeps its cheaper `node` environment - and covers the
 * three decisions #186 put in the template, each of which nothing else can reach: which files the
 * preheat tick is offered for (a tri-state, and only one of the three states disables it), what the
 * transfer request actually carries, and that a slicer's own strings reach the page as strings.
 *
 * `fetch` and `EventSource` are stubbed on the global, as in `client.test.ts`, and the real
 * `client.ts` runs on top of them - so a request assertion below is an assertion about the bytes the
 * browser would put on the wire, not about a function having been called.
 */

function stored(name: string, shortName: string | null = null,
                sizeBytes = 1_000, preheat: Preheat | null = null): GcodeFile {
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
        // Defaulted to null, not to a record: the `sameFile`/`groupStorage` rows below exist for the
        // matching rule, and the absent case is the common one - a populated default would quietly
        // change what they assert. The component rows pass one in where they mean to.
        preheat,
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

/**
 * The same rule against one name instead of a listing - what the Monitor island asks when `M27 C`
 * says which file is printing. The `shortName` case is the one that matters: measured against
 * MarlinSim, `cur.gco` is reported `Current file: CUR.GCO`, so a file the farm itself uploaded is
 * named by the short name and never by the long one.
 */
describe('printingFile', () => {
    it('matches the long name a card with long filenames reports', () => {
        const file = stored('benchy.gcode')

        expect(printingFile([stored('cube.gcode'), file], 'benchy.gcode')).toBe(file)
    })

    it('matches on the short name when the long one differs', () => {
        const file = stored('averylongbenchyname.gcode', 'AVERY~1.GCO')

        expect(printingFile([file], 'AVERY~1.GCO')).toBe(file)
    })

    it('ignores case, as the card is conventionally upper case', () => {
        const file = stored('benchy.gcode', 'BENC~1.GCO')

        expect(printingFile([file], 'BENCHY.GCODE')).toBe(file)
        expect(printingFile([file], 'benc~1.gco')).toBe(file)
    })

    it('is null for a name nothing stored holds - an ordinary print from the printer\'s screen', () => {
        expect(printingFile([stored('benchy.gcode')], 'MYSTERY.GCO')).toBeNull()
    })

    it('is null for no name at all, which is a print whose name has not arrived yet', () => {
        expect(printingFile([stored('benchy.gcode')], null)).toBeNull()
        expect(printingFile([stored('benchy.gcode')], '')).toBeNull()
    })

    it('never matches a file with no short name against no name', () => {
        // Two absences are not an equality - the guard `named()` already carries, pinned here
        // because this function is the one that is handed a null.
        expect(printingFile([stored('benchy.gcode', null)], null)).toBeNull()
    })

    it('gives the first match, as groupStorage claims the first row', () => {
        const newer = stored('benchy.gcode', null, 2_000)
        const older = stored('benchy.gcode', null, 1_000)

        expect(printingFile([newer, older], 'benchy.gcode')).toBe(newer)
    })
})

// ------------------------------------------------------------------ the island

const UUID = 'printer-1'

// Ten bytes, so a stored file's sizeBytes can be made to match a File built from it - which is what
// `pickedPreheat` matches a chosen file against, name and exact size.
const CONTENT = 'G28\nG1 X1\n'

const FIRST_LAYER: Preheat = {hotend: 240, bed: 75}

/**
 * Three values from a real PrusaSlicer fence, one per shape that breaks a reader: `nil` where a
 * number looks likely, a comma list of one entry per extruder, and a value carrying a `;`, Cyrillic
 * and two-character `\n` escapes at once. See `FileMetadata` in `types.ts`.
 */
const KEYS: FileMetadata = {
    idle_temperature: 'nil',
    first_layer_temperature: '215,215',
    start_gcode: 'M862.3 P "MK3S" ; Кириллица\\nG28 W ; home',
}

class MockEventSource {
    static readonly CLOSED = 2
    static instances: MockEventSource[] = []

    readyState = 1
    private readonly listeners = new Set<(event: MessageEvent) => void>()

    constructor(readonly url: string | URL) {
        MockEventSource.instances.push(this)
    }

    addEventListener(type: string, listener: (event: MessageEvent) => void): void {
        if (type === 'message') {
            this.listeners.add(listener)
        }
    }

    removeEventListener(_type: string, listener: (event: MessageEvent) => void): void {
        this.listeners.delete(listener)
    }

    close(): void {
        this.readyState = MockEventSource.CLOSED
    }

    emit(message: EventMessage): void {
        const event = {data: JSON.stringify(message)} as MessageEvent
        for (const listener of this.listeners) {
            listener(event)
        }
    }
}

interface Sent {
    path: string
    method: string
    body: string
}

const sent: Sent[] = []

// What the server answers with, per test.
let listing: GcodeFile[] = []
let uploaded: GcodeFile = stored('cube.gcode')
let keys: FileMetadata = {}

function json(body: unknown): Response {
    return new Response(JSON.stringify(body), {
        status: 200, headers: {'Content-Type': 'application/json'},
    })
}

beforeEach(() => {
    sent.length = 0
    listing = []
    keys = {}
    MockEventSource.instances = []
    vi.stubGlobal('EventSource', MockEventSource)
    vi.stubGlobal('fetch', vi.fn(async (path: string, init: RequestInit = {}) => {
        const method = (init.method ?? 'GET').toUpperCase()
        sent.push({path, method, body: typeof init.body === 'string' ? init.body : ''})
        if (path === '/api-files' && method === 'GET') {
            return json(listing)
        }
        if (path === '/api-files' && method === 'POST') {
            return json(uploaded)
        }
        if (path.endsWith('/metadata')) {
            return json(keys)
        }
        // Every command endpoint on this tab answers 204 with no body.
        return new Response(null, {status: 204})
    }))
    document.cookie = 'XSRF-TOKEN=tok'
})

async function mountTab(role: FarmRole = 'OPERATOR') {
    const mounted = mount(StorageTab, {props: {uuid: UUID, role, binaryTransfer: 'true'}})
    // The mount, the listing and the server's own files are all in flight from onMounted.
    await flushPromises()
    return mounted
}

type Tab = Awaited<ReturnType<typeof mountTab>>

let tab: Tab | null = null

afterEach(() => {
    // The island owns closing the pooled EventSource it opened, so the next test starts with none.
    tab?.unmount()
    tab = null
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
})

function buttonSaying(host: Tab, text: string) {
    const buttons = host.findAll('button')
    const found = buttons.find(button => button.text() === text)
    if (!found) {
        throw new Error(`no button saying "${text}" - found ${buttons.map(b => b.text())}`)
    }
    return found
}

// The file picker, as the browser would hand it over: happy-dom's `files` is read-only, so the list
// is defined onto the element the way a real pick would populate it.
async function choose(host: Tab, name: string) {
    const input = host.get('#storage-upload')
    Object.defineProperty(input.element, 'files', {
        value: [new File([CONTENT], name, {type: 'text/plain'})], configurable: true,
    })
    await input.trigger('change')
}

const preheatBox = (host: Tab) => host.get('#storage-preheat').element as HTMLInputElement

const preheatReason = (host: Tab) =>
    preheatBox(host).parentElement?.getAttribute('title') ?? ''

const transferRequest = () => sent.find(call => call.path === `/api-printer/${UUID}/sd/upload`)

// Played onto the pooled EventSource the island subscribed to on mount - the only way a progress
// event reaches this component, since the POST that starts a transfer says nothing about it.
async function progress(event: Partial<SdUploadProgressed>) {
    const full: SdUploadProgressed = {
        file: 'cube.gcode', state: 'UPLOADING', bytesSent: 5, bytesTotal: 10, blocksSent: 2,
        reason: null, binary: true, trimmed: false, preheat: null, ...event,
    }
    MockEventSource.instances[0].emit({id: UUID, type: 'SdUploadProgressed', event: full})
    await flushPromises()
}

describe('StorageTab: the preheat tick', () => {
    it('disables it for a file the server read and that named nothing, and says why', async () => {
        listing = [stored('cube.gcode', null, CONTENT.length, null)]
        tab = await mountTab()

        await choose(tab, 'cube.gcode')

        expect(preheatBox(tab).disabled).toBe(true)
        expect(preheatReason(tab)).toContain('does not say what its first layer needs')
    })

    it('offers it for a file that named both temperatures, and shows them', async () => {
        listing = [stored('cube.gcode', null, CONTENT.length, FIRST_LAYER)]
        tab = await mountTab()

        await choose(tab, 'cube.gcode')

        expect(preheatBox(tab).disabled).toBe(false)
        expect(tab.get('label[for="storage-preheat"]').text()).toContain('240/75')
        expect(preheatReason(tab)).toContain('240 °C hotend / 75 °C bed')
    })

    it('leaves it offerable for a file the server has not read yet', async () => {
        // The tri-state: nothing stored matches this pick, so `pickedPreheat` is undefined - "not
        // read yet", which must stay offerable or the feature is unreachable on a first upload.
        // Only null - read, and named nothing - disables it.
        listing = []
        tab = await mountTab()

        await choose(tab, 'brand_new.gcode')

        expect(preheatBox(tab).disabled).toBe(false)
        expect(preheatReason(tab)).toContain('read when the bytes reach the server')
    })

    it('carries preheat: true in the transfer request when it is ticked', async () => {
        uploaded = stored('cube.gcode', null, CONTENT.length, FIRST_LAYER)
        listing = [uploaded]
        tab = await mountTab()

        await choose(tab, 'cube.gcode')
        await tab.get('#storage-preheat').setValue(true)
        await buttonSaying(tab, 'Upload').trigger('click')
        await flushPromises()

        const request = transferRequest()
        expect(request?.method).toBe('POST')
        expect(JSON.parse(request?.body ?? '{}')).toEqual({
            fileId: uploaded.id, binary: true, trim: false, preheat: true,
        })
    })

    it('carries preheat: false, and never true, when it is left alone', async () => {
        // The same file, which does name both temperatures - so false here is the unticked default
        // and not an absence of anything to heat to.
        uploaded = stored('cube.gcode', null, CONTENT.length, FIRST_LAYER)
        listing = [uploaded]
        tab = await mountTab()

        await choose(tab, 'cube.gcode')
        await buttonSaying(tab, 'Upload').trigger('click')
        await flushPromises()

        const request = transferRequest()
        expect(JSON.parse(request?.body ?? '{}').preheat).toBe(false)
        expect(request?.body).not.toContain('"preheat":true')
    })
})

describe('StorageTab: the file name on the way to the server', () => {
    // #218: a header value is a ByteString, so the browser's fetch throws on a raw `Ёлка.gcode`
    // before anything is sent. The name travels percent-encoded, marked so the server decodes it.
    it('sends a Cyrillic name percent-encoded and marked as such', async () => {
        tab = await mountTab()

        await choose(tab, 'Ёлка 20mm.gcode')
        await buttonSaying(tab, 'Upload').trigger('click')
        await flushPromises()

        const call = vi.mocked(fetch).mock.calls.find(([path, init]) =>
            path === '/api-files' && (init?.method ?? 'GET').toUpperCase() === 'POST')
        const headers = new Headers(call?.[1]?.headers)
        const name = headers.get('X-File-Name') ?? ''
        expect(name).toBe('%D0%81%D0%BB%D0%BA%D0%B0%2020mm.gcode')
        expect(headers.get('X-File-Name-Encoding')).toBe('uri')
        expect([...name].every(ch => ch.charCodeAt(0) <= 0x7f)).toBe(true)
        expect(decodeURIComponent(name)).toBe('Ёлка 20mm.gcode')
    })
})

describe('StorageTab: the progress card', () => {
    it('badges the temperatures a progress event says were heated', async () => {
        tab = await mountTab()

        await progress({preheat: FIRST_LAYER})

        const badge = tab.findAll('.badge').find(span => span.text().startsWith('preheat'))
        expect(badge?.text()).toBe('preheat 240/75 °C')
    })

    it('shows no preheat badge for a transfer that heated nothing', async () => {
        tab = await mountTab()

        await progress({preheat: null})

        // The card itself is rendered - the other two badges are there - so this is an absence.
        expect(tab.findAll('.badge').map(span => span.text())).toContain('binary')
        expect(tab.findAll('.badge').some(span => span.text().startsWith('preheat'))).toBe(false)
    })
})

describe('StorageTab: the slicer settings expander', () => {
    it('asks for one file\'s keys only when the row is expanded, and only once', async () => {
        keys = KEYS
        listing = [
            stored('a.gcode', null, 10, FIRST_LAYER),
            stored('b.gcode', null, 20, FIRST_LAYER),
            stored('c.gcode', null, 30, FIRST_LAYER),
        ]
        tab = await mountTab()

        const asked = () => sent.filter(call => call.path.endsWith('/metadata'))
        // Three rows on the page and no request made for any of them.
        expect(asked()).toHaveLength(0)

        await buttonSaying(tab, 'Slicer settings').trigger('click')
        await flushPromises()
        expect(asked()).toHaveLength(1)
        expect(asked()[0].path).toBe(`/api-files/${listing[0].id}/metadata`)

        // Collapsed and expanded again: the answer is kept, so nothing is asked a second time.
        await buttonSaying(tab, 'Hide settings').trigger('click')
        await buttonSaying(tab, 'Slicer settings').trigger('click')
        await flushPromises()
        expect(asked()).toHaveLength(1)
    })

    it('renders nil, a comma list and a value with a semicolon and Cyrillic as text', async () => {
        keys = KEYS
        listing = [stored('cube.gcode', null, 10, FIRST_LAYER)]
        tab = await mountTab()

        await buttonSaying(tab, 'Slicer settings').trigger('click')
        await flushPromises()

        const shown = tab.findAll('dd').map(value => value.text())
        expect(shown).toEqual([
            'nil', '215,215', 'M862.3 P "MK3S" ; Кириллица\\nG28 W ; home',
        ])
        expect(tab.findAll('dt').map(key => key.text())).toEqual(Object.keys(KEYS))
        // Nothing here parses a value, so no reading of one can produce a NaN.
        expect(tab.text()).not.toContain('NaN')
    })

    it('offers no expander for a file nothing could be read from', async () => {
        listing = [stored('handwritten.gcode', null, 10, null)]
        tab = await mountTab()

        expect(tab.findAll('button').map(button => button.text()))
            .not.toContain('Slicer settings')
    })

    it('offers the expander to a viewer, who may read but not control', async () => {
        keys = KEYS
        listing = [stored('cube.gcode', null, 10, FIRST_LAYER)]
        tab = await mountTab('VIEWER')

        // GET /api-files/** is VIEWER-readable; every other button on the row is not offered at all.
        const buttons = tab.findAll('button').map(button => button.text())
        expect(buttons).toContain('Slicer settings')
        expect(buttons).not.toContain('Delete from server')

        await buttonSaying(tab, 'Slicer settings').trigger('click')
        await flushPromises()
        expect(tab.findAll('dd').map(value => value.text())).toContain('nil')
    })
})
