// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount} from '@vue/test-utils'
import PrinterMonitor from './PrinterMonitor.vue'
import type {
    ConnectionStatus, EventMessage, FarmRole, GcodeFile, SliceInfo,
} from '../api/types'

/**
 * Which messages produce which rendering, for the card-print island (#201) - the one thing about it
 * that nothing else can reach. Its whole behaviour is a function of the stream: the island exists
 * only while `SdPrinting` is the last `M27` answer, the file detail only once `SdCurrentFile` has
 * named something, and the "left" figure switches source depending on what the matched file says.
 *
 * **The first test is the reversal.** The island used to render for any operator, printing or not,
 * because a comment claimed a paused print reported nothing - which is wrong about this firmware
 * (see the component doc's capture). Nothing would have caught that, so this is the test that would.
 *
 * `fetch` and `EventSource` are stubbed on the global, as in `storage.test.ts` and `client.test.ts`,
 * and the real `client.ts` runs on top of them - so what is asserted below is what the browser would
 * do with the bytes the server sends, not a mock of a component's own helpers. Time is faked because
 * two of the figures are measured against the clock between two readings.
 */

const UUID = 'printer-1'

// 17:00 local, so the slicer-derived arrival time below is a readable 18:00 whatever the timezone.
const OPENED = new Date(2026, 11, 10, 17, 0, 0)

const UNREAD: SliceInfo = {
    slicer: null, estimatedSeconds: null, filamentMillimetres: null, layerHeight: null, known: false,
}

const READ: SliceInfo = {
    slicer: 'PrusaSlicer', estimatedSeconds: 4_800, filamentMillimetres: 3_421.5, layerHeight: 0.2,
    known: true,
}

function stored(name: string, shortName: string | null = null,
                slice: SliceInfo = UNREAD, thumbnail = false): GcodeFile {
    return {
        id: `id-${name}`,
        name,
        shortName,
        contentHash: 'a'.repeat(64),
        sizeBytes: 4_000,
        lineCount: 100,
        uploadedAt: '2026-12-01T10:00:00',
        slice,
        thumbnail,
        preheat: null,
    }
}

// The file the farm uploaded and the card renamed: the case the short-name match exists for.
const LONG = stored('averylongbenchyname.gcode', 'AVERY~1.GCO', READ, true)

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

// What the server answers with, per test.
let listing: GcodeFile[] = []
let connection: ConnectionStatus = {state: 'IDLE', attempt: 0, reason: null}

function json(body: unknown): Response {
    return new Response(JSON.stringify(body), {
        status: 200, headers: {'Content-Type': 'application/json'},
    })
}

beforeEach(() => {
    vi.useFakeTimers({now: OPENED})
    listing = []
    connection = {state: 'IDLE', attempt: 0, reason: null}
    MockEventSource.instances = []
    vi.stubGlobal('EventSource', MockEventSource)
    vi.stubGlobal('fetch', vi.fn(async (path: string, init: RequestInit = {}) => {
        const method = (init.method ?? 'GET').toUpperCase()
        if (path === '/api-files' && method === 'GET') {
            return json(listing)
        }
        if (path.endsWith('/connection') && method === 'GET') {
            return json(connection)
        }
        return new Response(null, {status: 204})
    }))
    document.cookie = 'XSRF-TOKEN=tok'
})

async function mountMonitor(role: FarmRole = 'OPERATOR') {
    const mounted = mount(PrinterMonitor, {props: {uuid: UUID, name: 'big-PETG', role}})
    // The connection status and the file store are both in flight from onMounted.
    await flushPromises()
    return mounted
}

type Monitor = Awaited<ReturnType<typeof mountMonitor>>

let page: Monitor | null = null

afterEach(() => {
    // The island owns closing the pooled EventSource it opened, so the next test starts with none.
    page?.unmount()
    page = null
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
})

// The island, by its heading, or null when the page is not rendering one at all.
function island(host: Monitor) {
    const found = host.findAll('section.panel')
        .find(panel => panel.find('h4').text() === 'Printing from the card')
    return found ?? null
}

function present(host: Monitor) {
    const found = island(host)
    if (!found) {
        throw new Error('no card-print island on the page')
    }
    return found
}

async function emit(type: string, event: unknown) {
    MockEventSource.instances[0].emit({id: UUID, type, event})
    await flushPromises()
}

const printing = (position: number, size = 4_000) => emit('SdPrinting', {position, size})
const naming = (file: string | null) => emit('SdCurrentFile', {file})

describe('the card-print island: when it exists at all', () => {
    it('is absent for an operator while nothing is printing', async () => {
        page = await mountMonitor('OPERATOR')

        expect(island(page)).toBeNull()
        // Every panel the page does have, so a differently-titled card print (it used to render as
        // "Card print" with an empty bar) fails here too. An absence, not a page that broke: the
        // other two panels are present.
        expect(page.findAll('section.panel h4').map(title => title.text()))
            .toEqual(['Heaters & fan', 'Motion'])
        // The controls went with it. This is the assertion that would have caught the old
        // behaviour: Resume was offered to any operator, printing or not.
        expect(page.findAll('button').map(button => button.text())).not.toContain('Resume')
    })

    it('appears on the first SdPrinting, with the percentage and no file detail yet', async () => {
        page = await mountMonitor()

        await printing(1_000)

        const bar = present(page)
        expect(bar.get('.pct').text()).toBe('25%')
        expect(bar.get('[role="progressbar"]').attributes('aria-valuenow')).toBe('25')
        // The name lags the bar by up to one poll, so this window has to render.
        expect(bar.find('.print-file').exists()).toBe(false)
    })

    it('goes away again on SdNotPrinting, and forgets what was printing', async () => {
        listing = [LONG]
        page = await mountMonitor()

        await printing(1_000)
        await naming('AVERY~1.GCO')
        expect(present(page).get('.print-file .name').text()).toBe(LONG.name)

        await emit('SdNotPrinting', {})
        expect(island(page)).toBeNull()

        // The next print is a different print: nothing may carry over from the last one.
        await printing(500)
        expect(present(page).find('.print-file').exists()).toBe(false)
    })

    it('renders for a viewer, who is offered no controls over it', async () => {
        page = await mountMonitor('VIEWER')

        await printing(1_000)

        // Hiding the island is about there being nothing to say; the role decides what is offered.
        expect(present(page).get('.pct').text()).toBe('25%')
        expect(page.findAll('button').map(button => button.text())).not.toContain('Pause')
    })
})

describe('the card-print island: what is printing', () => {
    it('shows the stored name, the preview and the slicer summary for a file matched by short name',
        async () => {
            listing = [stored('cube.gcode'), LONG]
            page = await mountMonitor()

            await printing(1_000)
            await naming('AVERY~1.GCO')

            const file = present(page).get('.print-file')
            // The long name is what a person uploaded; the card's own spelling is the title.
            expect(file.get('.name').text()).toBe('averylongbenchyname.gcode')
            expect(file.get('.name').attributes('title')).toContain('AVERY~1.GCO')

            const image = file.get('img')
            expect(image.attributes('src')).toBe(`/api-files/${LONG.id}/thumbnail`)
            expect(image.attributes('loading')).toBe('lazy')
            expect(file.get('a').attributes('href')).toBe(`/api-files/${LONG.id}/thumbnail`)

            // The Storage tab's own wording, through the same helpers.
            const meta = file.get('.meta').text()
            expect(meta).toContain('1h 20m')
            expect(meta).toContain('3.42 m')
            expect(meta).toContain('PrusaSlicer · 0.2 mm layers')
        })

    it('shows a card name nothing matches as a fact, with no slicer summary and no preview',
        async () => {
            listing = [stored('benchy.gcode')]
            page = await mountMonitor()

            await printing(1_000)
            await naming('MYSTERY.GCO')

            const file = present(page).get('.print-file')
            expect(file.get('.name').text()).toBe('MYSTERY.GCO')
            expect(file.get('.name').attributes('title')).toBeUndefined()
            expect(file.find('img').exists()).toBe(false)
            expect(file.get('.meta').text()).toContain('Not one of the server\'s files')
            // "not stated" three times would claim the file was read and said nothing.
            expect(file.text()).not.toContain('not stated')
            // The bar is unaffected by any of that.
            expect(present(page).get('.pct').text()).toBe('25%')
        })

    it('says "not stated" rather than a zero for a matched file nothing could be read from',
        async () => {
            listing = [stored('handwritten.gcode', 'HAND~1.GCO')]
            page = await mountMonitor()

            await printing(1_000)
            await naming('HAND~1.GCO')

            const meta = present(page).get('.print-file .meta').text()
            // Two facts a slicer may each have omitted, as the Storage tab's own columns show them.
            expect(meta).toBe('not stated · not stated')
            expect(meta).not.toContain('0 min')
            // Not a third statement of the same nothing: `fileDetail`'s sentence is for a tooltip
            // with room to explain itself, and this caption has none (see `sliceSummary`).
            expect(meta).not.toContain('No slicer summary could be read')
        })
})

describe('the card-print island: how long is left', () => {
    it('takes the figure from the slicer estimate, labels it, and says when that lands',
        async () => {
            listing = [LONG]
            page = await mountMonitor()

            // A quarter read, so three quarters of the slicer's 4800 s remain: one hour, at 18:00.
            await printing(1_000)
            await naming('AVERY~1.GCO')

            const readout = present(page).get('.print-row .text-muted').text()
            expect(readout).toContain('~1:00:00 left (slicer)')
            expect(readout).toContain('about 18:00')
            // One reading is enough for it, where the measured rate needs two.
            expect(readout).toContain('0:00 watched')
            // The parenthetical is a label only to somebody who read the source, so it says which
            // figure this is. Asserted so an edit that drops it is caught.
            expect(present(page).get('.print-row .src').attributes('title'))
                .toBe('The slicer\'s own estimate for this file, scaled by how much of it is still '
                    + 'to read.')
        })

    it('falls back to the rate measured here when the matched file states no estimate', async () => {
        listing = [stored('handwritten.gcode', 'HAND~1.GCO')]
        page = await mountMonitor()

        await printing(1_000)
        await naming('HAND~1.GCO')
        // One sample divides nothing, so the honest answer is that it is still measuring.
        expect(present(page).get('.print-row .text-muted').text()).toContain('estimating…')

        // 1000 bytes in three seconds, 2000 left: six seconds, and 17:00:03 + 6 s.
        vi.advanceTimersByTime(3_000)
        await printing(2_000)

        const readout = present(page).get('.print-row .text-muted').text()
        expect(readout).toContain('~0:06 left (measured)')
        expect(readout).toContain('about 17:00')
        expect(readout).toContain('0:03 watched')
        expect(present(page).get('.print-row .src').attributes('title'))
            .toBe('The byte rate measured in this tab since it was opened, over what is left of '
                + 'the file.')
    })

    it('is the measured rate for a print no stored file matches at all', async () => {
        page = await mountMonitor()

        await printing(1_000)
        await naming('MYSTERY.GCO')
        vi.advanceTimersByTime(3_000)
        await printing(2_000)

        expect(present(page).get('.print-row .text-muted').text())
            .toContain('~0:06 left (measured)')
    })
})
