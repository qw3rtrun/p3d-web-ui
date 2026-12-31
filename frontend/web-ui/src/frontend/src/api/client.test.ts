import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import type {EventMessage} from './types'

/**
 * `client.ts`'s two per-uuid pools (#166): `watchPrinter`'s shared `EventSource` and
 * `printer(uuid).connection()`'s shared in-flight request. Both exist because a Monitor page is
 * several islands watching the same machine, mounting at once (Bootstrap keeps every tab pane in
 * the DOM from load) and each independently calling the same client function.
 *
 * `EventSource` does not exist in this test's `node` environment, so a minimal stand-in is stubbed
 * onto the global before each test - just enough of the real API (`addEventListener`,
 * `removeEventListener`, `close`, `readyState`) for the pool to drive, plus an `emit` helper a test
 * uses to play a server message. `vi.resetModules()` between tests is what gives each one a fresh
 * pool: the real module keeps its maps at module scope for the lifetime of the page, which a test
 * run must not let leak from one `it` into the next.
 *
 * `moveToBedCorner` is here for a different reason - not a pool, but a wire shape agreed with the
 * server before either half existed, including the rule that a whole number travels as `5` and not
 * `5.0` (`Z5.0` is what the second one would reach Marlin as). Everything else on `printer(uuid)`
 * is a plain `send` whose body is its argument; this one has a body worth pinning.
 *
 * A command's refusal (#226) is the last: 404/409/400 carry `{machineId, refusal, reason}`, and the
 * `reason` is what a component's alert shows.
 */

class MockEventSource {
    static readonly CLOSED = 2
    static instances: MockEventSource[] = []

    readyState = 1
    private readonly listeners = new Map<string, Set<(event: MessageEvent) => void>>()

    constructor(readonly url: string | URL, readonly init?: EventSourceInit) {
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

    // Test-only: play a message event to every listener this mock has, exactly as a real
    // EventSource would if the server sent one.
    emit(message: EventMessage): void {
        const event = {data: JSON.stringify(message)} as MessageEvent
        for (const listener of this.listeners.get('message') ?? []) {
            listener(event)
        }
    }

    // Test-only: play the `open` a connection (or a reconnection) fires.
    open(): void {
        for (const listener of this.listeners.get('open') ?? []) {
            listener({} as MessageEvent)
        }
    }
}

beforeEach(() => {
    MockEventSource.instances = []
    vi.stubGlobal('EventSource', MockEventSource)
    vi.resetModules()
})

afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
})

describe('watchPrinter', () => {
    it('shares one EventSource across two subscribers to the same uuid', async () => {
        const {watchPrinter} = await import('./client')
        const received1: EventMessage[] = []
        const received2: EventMessage[] = []

        watchPrinter('printer-1', m => received1.push(m))
        watchPrinter('printer-1', m => received2.push(m))

        // The mock was constructed exactly once across both subscribe calls.
        expect(MockEventSource.instances).toHaveLength(1)

        const message: EventMessage = {id: 'printer-1', type: 'ConnectionStateChanged', event: {}}
        MockEventSource.instances[0].emit(message)

        expect(received1).toEqual([message])
        expect(received2).toEqual([message])
    })

    it('leaves the connection open and the other subscriber receiving until the last one closes', async () => {
        const {watchPrinter} = await import('./client')
        const received1: EventMessage[] = []
        const received2: EventMessage[] = []

        const sub1 = watchPrinter('printer-1', m => received1.push(m))
        const sub2 = watchPrinter('printer-1', m => received2.push(m))
        const source = MockEventSource.instances[0]

        sub1.close()
        expect(source.readyState).not.toBe(MockEventSource.CLOSED)

        const message: EventMessage = {id: 'printer-1', type: 'ConnectionStateChanged', event: {}}
        source.emit(message)

        // The closed subscriber's own listener is gone; the other one, still open, still gets it.
        expect(received1).toHaveLength(0)
        expect(received2).toEqual([message])

        sub2.close()
        expect(source.readyState).toBe(MockEventSource.CLOSED)
    })

    it('opens a separate connection per uuid', async () => {
        const {watchPrinter} = await import('./client')

        watchPrinter('printer-a', () => {
        })
        watchPrinter('printer-b', () => {
        })

        expect(MockEventSource.instances).toHaveLength(2)
    })

    it('opens a fresh connection if a later subscriber arrives after the last one closed', async () => {
        const {watchPrinter} = await import('./client')

        const first = watchPrinter('printer-1', () => {
        })
        first.close()
        expect(MockEventSource.instances[0].readyState).toBe(MockEventSource.CLOSED)

        watchPrinter('printer-1', () => {
        })
        expect(MockEventSource.instances).toHaveLength(2)
    })
})

describe('watchFarm', () => {
    it('calls onReopen on every open after the first, never on the first', async () => {
        const {watchFarm} = await import('./client')
        const onReopen = vi.fn()

        watchFarm(() => {
        }, onReopen)
        const source = MockEventSource.instances[0]

        source.open()
        expect(onReopen).not.toHaveBeenCalled()

        source.open()
        source.open()
        expect(onReopen).toHaveBeenCalledTimes(2)
    })

    it('reopens quietly when no onReopen is given', async () => {
        const {watchFarm} = await import('./client')
        const received: EventMessage[] = []

        watchFarm(m => received.push(m))
        const source = MockEventSource.instances[0]
        source.open()
        source.open()

        const message: EventMessage = {id: 'printer-1', type: 'ConnectionStateChanged', event: {}}
        source.emit(message)
        expect(received).toEqual([message])
    })
})

describe('printer(uuid).moveToBedCorner()', () => {
    it('posts the frozen body, with whole numbers whole', async () => {
        const fetchMock = vi.fn(async () => new Response(null, {status: 204}))
        vi.stubGlobal('fetch', fetchMock)
        vi.stubGlobal('document', {cookie: 'XSRF-TOKEN=tok'})

        const {printer} = await import('./client')

        await printer('printer-1').moveToBedCorner({
            x: 30, y: 30, travelZ: 5, checkZ: 0.2, xyFeedRate: 3000, zFeedRate: 600,
        })

        const [path, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
        expect(path).toBe('/api-printer/printer-1/bed-corner')
        expect(init.method).toBe('POST')
        // The server stringifies the bound BigDecimal straight into the G-code, so `5` must not go
        // out as `5.0` - it would reach Marlin as `Z5.0`.
        expect(init.body).toBe(
            '{"x":30,"y":30,"travelZ":5,"checkZ":0.2,"xyFeedRate":3000,"zFeedRate":600}')
        expect(new Headers(init.headers).get('X-XSRF-TOKEN')).toBe('tok')
    })
})

describe('printer(uuid).connection()', () => {
    it('coalesces two concurrent callers into one request', async () => {
        const fetchMock = vi.fn(async () =>
            new Response(JSON.stringify({state: 'ONLINE', attempt: 0, reason: null}), {status: 200}))
        vi.stubGlobal('fetch', fetchMock)
        // client.ts reads the CSRF cookie unconditionally; absent on GET it is simply not sent.
        vi.stubGlobal('document', {cookie: ''})

        const {printer} = await import('./client')
        const api = printer('printer-1')

        const [a, b] = await Promise.all([api.connection(), api.connection()])

        expect(fetchMock).toHaveBeenCalledTimes(1)
        expect(a).toEqual(b)
    })

    it('makes a fresh request once the in-flight one has settled', async () => {
        const fetchMock = vi.fn(async () =>
            new Response(JSON.stringify({state: 'ONLINE', attempt: 0, reason: null}), {status: 200}))
        vi.stubGlobal('fetch', fetchMock)
        vi.stubGlobal('document', {cookie: ''})

        const {printer} = await import('./client')
        const api = printer('printer-1')

        await api.connection()
        await api.connection()

        expect(fetchMock).toHaveBeenCalledTimes(2)
    })
})

describe('a refused command', () => {
    it('rejects with RequestFailed carrying the status and the reason', async () => {
        const reason = 'printer-1 has no hotend 3'
        vi.stubGlobal('fetch', vi.fn(async () => new Response(
            JSON.stringify({machineId: 'printer-1', refusal: 'MALFORMED', reason}),
            {status: 400, headers: {'Content-Type': 'application/json'}})))
        vi.stubGlobal('document', {cookie: 'XSRF-TOKEN=tok'})

        const {printer, RequestFailed} = await import('./client')

        const refusal = await printer('printer-1').setHotendTarget(3, 200).catch((error: unknown) => error)

        expect(refusal).toBeInstanceOf(RequestFailed)
        expect(refusal).toMatchObject({status: 400, message: reason})
    })
})

describe('a refused file delete', () => {
    // #240: a file a job that has not finished still holds is 409 with {fileId, heldBy, reason}.
    it('rejects with RequestFailed carrying the 409 and the reason naming the job', async () => {
        const reason = 'job job-1 is QUEUED on this file; cancel it or let it finish before deleting the file'
        vi.stubGlobal('fetch', vi.fn(async () => new Response(
            JSON.stringify({fileId: 'file-1', heldBy: 'job-1', reason}),
            {status: 409, headers: {'Content-Type': 'application/json'}})))
        vi.stubGlobal('document', {cookie: 'XSRF-TOKEN=tok'})

        const {files, RequestFailed} = await import('./client')

        const refusal = await files.remove('file-1').catch((error: unknown) => error)

        expect(refusal).toBeInstanceOf(RequestFailed)
        expect(refusal).toMatchObject({status: 409, message: reason})
    })
})
