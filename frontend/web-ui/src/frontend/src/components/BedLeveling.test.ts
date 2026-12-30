// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import BedLeveling from './BedLeveling.vue'
import type {EventMessage} from '../api/types'

/**
 * A refused `G29` (#226): the server answers 409 with the sentence an operator needs, and that
 * sentence - not a status, not a "never started" guess ten seconds later - is what the panel shows.
 * `fetch` and `EventSource` are stubbed on the global and the real `client.ts` runs on top, as in
 * `PrinterMonitor.test.ts`.
 */

const UUID = 'printer-1'
const NO_PROBE = 'this machine has not reported both Cap:Z_PROBE and Cap:AUTOLEVEL, so it has no '
    + 'probing G29 to run'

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

function json(body: unknown, status = 200): Response {
    return new Response(JSON.stringify(body), {status, headers: {'Content-Type': 'application/json'}})
}

let panel: VueWrapper | null = null

beforeEach(() => {
    vi.useFakeTimers()
    MockEventSource.instances = []
    vi.stubGlobal('EventSource', MockEventSource)
    vi.stubGlobal('fetch', vi.fn(async (path: string, init: RequestInit = {}) => {
        const method = (init.method ?? 'GET').toUpperCase()
        if (path.endsWith('/connection') && method === 'GET') {
            return json({state: 'IDLE', attempt: 0, reason: null})
        }
        if (path.endsWith('/bed-leveling') && method === 'POST') {
            return json({machineId: UUID, refusal: 'WRONG_STATE', reason: NO_PROBE}, 409)
        }
        return new Response(null, {status: 200})
    }))
    document.cookie = 'XSRF-TOKEN=tok'
})

afterEach(() => {
    panel?.unmount()
    panel = null
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
})

const button = (host: VueWrapper, text: string) => {
    const found = host.findAll('button').find(b => b.text().startsWith(text))
    if (!found) {
        throw new Error(`no button "${text}"`)
    }
    return found
}

describe('a refused G29', () => {
    it('shows the server\'s reason, ends "Probing…", and is not second-guessed later', async () => {
        panel = mount(BedLeveling, {props: {uuid: UUID, role: 'OPERATOR'}})
        await flushPromises()

        await button(panel, 'Home all axes').trigger('click')
        await flushPromises()
        MockEventSource.instances[0].emit({id: UUID, type: 'PositionRs', event: {}})
        await flushPromises()

        await button(panel, 'Probe the bed (G29)').trigger('click')
        await flushPromises()

        expect(panel.find('[role="alert"]').text()).toBe(NO_PROBE)
        expect(button(panel, 'Probe the bed (G29)').attributes('disabled')).toBeUndefined()

        await vi.advanceTimersByTimeAsync(15_000)
        expect(panel.find('[role="status"]').exists()).toBe(false)
        expect(panel.find('[role="alert"]').text()).toBe(NO_PROBE)
    })
})
