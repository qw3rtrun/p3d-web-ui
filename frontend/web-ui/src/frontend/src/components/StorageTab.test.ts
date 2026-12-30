// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import StorageTab from './StorageTab.vue'
import type {EventMessage} from '../api/types'

/**
 * A refused `M21`/`M20` (#226). Both used to be answered 200 whatever happened, so the only sign of
 * a refusal was the answer never arriving; they now answer 409 with a sentence, and the panel must
 * show that sentence and stop saying it is asking about, or reading, a card it never asked.
 */

const UUID = 'printer-1'
const OFFLINE = `printer ${UUID} is OFFLINE, so it was not sent`

// The command paths this test's server refuses; anything else is accepted.
let refused: string[] = []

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
    refused = []
    vi.stubGlobal('EventSource', MockEventSource)
    vi.stubGlobal('fetch', vi.fn(async (path: string, init: RequestInit = {}) => {
        const method = (init.method ?? 'GET').toUpperCase()
        if (path === '/api-files' && method === 'GET') {
            return json([])
        }
        if (method === 'POST' && refused.some(suffix => path.endsWith(suffix))) {
            return json({machineId: UUID, refusal: 'WRONG_STATE', reason: OFFLINE}, 409)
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

describe('a refused listing', () => {
    it('shows the server\'s reason and does not stay "Reading the card…"', async () => {
        refused = ['/sd/list']
        panel = mount(StorageTab, {props: {uuid: UUID, role: 'OPERATOR'}})
        await flushPromises()

        expect(panel.find('[role="alert"]').text()).toBe(OFFLINE)
        expect(panel.text()).not.toContain('Reading the card')

        await vi.advanceTimersByTimeAsync(10_000)
        expect(panel.find('[role="alert"]').text()).toBe(OFFLINE)
    })
})

describe('a refused mount', () => {
    it('shows the server\'s reason and does not stay "asking…"', async () => {
        refused = ['/sd/mount', '/sd/list']
        panel = mount(StorageTab, {props: {uuid: UUID, role: 'OPERATOR'}})
        await flushPromises()

        expect(panel.find('[role="alert"]').text()).toBe(OFFLINE)
        expect(panel.find('h4').text()).not.toContain('asking')
    })
})
