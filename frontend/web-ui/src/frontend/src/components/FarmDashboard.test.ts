// @vitest-environment happy-dom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import FarmDashboard from './FarmDashboard.vue'
import type {ConnectionState, Descriptor, EventMessage} from '../api/types'

/**
 * A reconnect of the farm stream (#241). The server ends a subscriber that fell behind, and the
 * browser's `EventSource` reconnects into a fresh snapshot - which can say every machine's state but
 * not that one was removed while the page was away. The roster can, so a reconnect re-lists it.
 */

class MockEventSource {
    static readonly CLOSED = 2
    static instances: MockEventSource[] = []

    readyState = 1
    private readonly listeners = new Map<string, Set<(event: MessageEvent) => void>>()

    constructor(readonly url: string | URL) {
        MockEventSource.instances.push(this)
    }

    addEventListener(type: string, listener: (event: MessageEvent) => void): void {
        let forType = this.listeners.get(type)
        if (!forType) {
            forType = new Set()
            this.listeners.set(type, forType)
        }
        forType.add(listener)
    }

    removeEventListener(type: string, listener: (event: MessageEvent) => void): void {
        this.listeners.get(type)?.delete(listener)
    }

    close(): void {
        this.readyState = MockEventSource.CLOSED
    }

    emit(message: EventMessage): void {
        const event = {data: JSON.stringify(message)} as MessageEvent
        for (const listener of this.listeners.get('message') ?? []) {
            listener(event)
        }
    }

    open(): void {
        for (const listener of this.listeners.get('open') ?? []) {
            listener({} as MessageEvent)
        }
    }
}

function machine(uuid: string, name: string, state: ConnectionState = 'OFFLINE'): Descriptor {
    return {uuid, name, connection: {host: `${name}.local`, port: 8080}, state} as Descriptor
}

function json(body: unknown, status = 200): Response {
    return new Response(JSON.stringify(body), {status, headers: {'Content-Type': 'application/json'}})
}

// What `GET /api-manager` answers right now; a test changes it to play a deletion.
let roster: Descriptor[] = []
let fetchMock: ReturnType<typeof vi.fn>
let dashboard: VueWrapper | null = null

function rosterFetches(): number {
    return fetchMock.mock.calls.filter(([path]) => path === '/api-manager').length
}

function tileNames(wrapper: VueWrapper): string[] {
    return wrapper.findAll('.tile .card-header a').map(a => a.text())
}

beforeEach(() => {
    MockEventSource.instances = []
    roster = [machine('a', 'alpha'), machine('b', 'bravo')]
    vi.stubGlobal('EventSource', MockEventSource)
    fetchMock = vi.fn(async (path: string) => path === '/api-manager' ? json(roster) : json(null, 404))
    vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
    dashboard?.unmount()
    dashboard = null
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
})

async function mountAndOpen(): Promise<MockEventSource> {
    dashboard = mount(FarmDashboard, {props: {role: 'VIEWER'}})
    await flushPromises()
    const source = MockEventSource.instances[0]
    source.open()
    await flushPromises()
    return source
}

describe('the farm stream reconnecting', () => {
    it('re-lists the roster and drops a tile for a machine removed while it was away', async () => {
        const source = await mountAndOpen()
        expect(tileNames(dashboard!)).toEqual(['alpha', 'bravo'])

        roster = [machine('a', 'alpha')]
        source.open()
        await flushPromises()

        expect(tileNames(dashboard!)).toEqual(['alpha'])
    })

    it('takes a row\'s state from the snapshot the new connection opens with', async () => {
        roster = [machine('a', 'alpha', 'IDLE')]
        const source = await mountAndOpen()
        expect(dashboard!.find('.tile').text()).toContain('IDLE')

        source.open()
        source.emit({
            id: 'a', type: 'ConnectionStateChanged',
            event: {from: 'IDLE', to: 'OFFLINE', attempt: 0, reason: null},
        })
        await flushPromises()

        expect(dashboard!.find('.tile').text()).not.toContain('IDLE')
        expect(dashboard!.find('.tile').text()).toContain('OFFLINE')
    })

    it('does not list the roster a second time on the first open', async () => {
        await mountAndOpen()

        expect(rosterFetches()).toBe(1)
    })
})
