// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import SettingsTab from './SettingsTab.vue'
import type {EventMessage} from '../api/types'

/**
 * A refused `M503` (#226): the server answers 409 with a sentence, which is what the tab shows, and
 * it stops saying it is reading settings that were never asked for.
 */

const UUID = 'printer-1'
const BUSY = 'printer printer-1 is autotuning, so M503 was not sent'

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
        if (path.endsWith('/settings/read') && method === 'POST') {
            return json({machineId: UUID, refusal: 'WRONG_STATE', reason: BUSY}, 409)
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

describe('a refused read', () => {
    it('shows the server\'s reason and does not stay "Reading the settings…"', async () => {
        panel = mount(SettingsTab, {props: {uuid: UUID, role: 'OPERATOR'}})
        await flushPromises()

        await button(panel, 'Read (M503)').trigger('click')
        await flushPromises()

        expect(panel.find('[role="alert"]').text()).toBe(BUSY)
        expect(panel.text()).not.toContain('Reading the settings')
    })
})
