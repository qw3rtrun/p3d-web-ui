import type {
    Account, ConnectionStatus, Descriptor, EventMessage, FileMetadata, GcodeFile,
} from './types'

/**
 * The one place the browser talks to the server - everything else in the UI goes through here, so
 * the three contracts below (plan item D3) need remembering only once:
 *
 * - **CSRF**: the farm authenticates with a session cookie, since `EventSource` cannot set an
 *   `Authorization` header. A page on another origin can make the browser send that cookie but
 *   cannot read it to build the `X-XSRF-TOKEN` header, which is the whole of why that header exists.
 * - **401**: never render its body. The server answers machine callers (`/api-*`, `/actuator`) with
 *   a bare 401 rather than a redirect, specifically so a `fetch` does not follow it to 200 and a
 *   page of HTML it would try to parse as JSON.
 * - **One stream for the farm** (plan item D2): `watchFarm` below opens one `EventSource`, never one
 *   per printer - `/api-printer/{id}/stream` instantiates a reactor server-side as a side effect.
 * - **One stream per printer page** (#166): a Monitor page is three islands - Overview, Storage,
 *   Settings - all watching the same machine, so `watchPrinter` pools its `EventSource` per uuid
 *   and reference-counts it, rather than each island opening its own.
 */

// ---------------------------------------------------------------- CSRF

function csrfToken(): string | null {
    const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/)
    return match ? decodeURIComponent(match[1]) : null
}

// ---------------------------------------------------------------- the session

// A 401 means the session has gone - a restart or a timeout. Send the browser to sign in again.
function signedOut(response: Response): boolean {
    if (response.status === 401) {
        window.location.assign('/login')
        return true
    }
    return false
}

// Thrown for a server refusal the caller is expected to show - 403, 400, 404, 409. `message` is
// whatever `describe` made of the body, which for this application's own refusals is `reason`.
export class RequestFailed extends Error {
    constructor(readonly status: number, message: string) {
        super(message)
        this.name = 'RequestFailed'
    }
}

async function request(path: string, init: RequestInit = {}): Promise<Response> {
    const method = (init.method ?? 'GET').toUpperCase()
    const headers = new Headers(init.headers)

    if (method !== 'GET' && method !== 'HEAD') {
        const token = csrfToken()
        if (token) {
            headers.set('X-XSRF-TOKEN', token)
        }
    }

    const response = await fetch(path, {...init, headers, credentials: 'same-origin'})

    if (signedOut(response)) {
        // The navigation above is already under way; nothing downstream should run.
        throw new RequestFailed(401, 'signed out')
    }
    if (!response.ok) {
        throw new RequestFailed(response.status, await describe(response))
    }
    return response
}

// `reason` is this application's own field for a refusal and is read first: a print queue
// declining a job or an SD upload answering 404/409 both carry an operator-facing sentence there.
// `message`/`error` are Spring's generic fallback fields, which otherwise only restate the status
// ("Conflict") and would throw away the part worth showing.
async function describe(response: Response): Promise<string> {
    if (response.status === 403) {
        // The filter chain refused it. On a correct page this should be unreachable: it means the
        // UI offered an action this role cannot perform.
        return 'You are not allowed to do that.'
    }
    try {
        const body = await response.json() as { reason?: string; message?: string; error?: string }
        return body.reason ?? body.message ?? body.error ?? `Request failed (${response.status})`
    } catch {
        return `Request failed (${response.status})`
    }
}

async function getJson<T>(path: string): Promise<T> {
    const response = await request(path)
    return await response.json() as T
}

async function send(path: string, body: unknown, method = 'POST'): Promise<void> {
    await request(path, {
        method,
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(body),
    })
}

// ---------------------------------------------------------------- the roster

export const farm = {
    /** Every machine the roster knows. */
    all: () => getJson<Descriptor[]>('/api-manager'),

    one: (uuid: string) => getJson<Descriptor>(`/api-manager/${uuid}`),

    /** ADMIN only - the server refuses anybody else. */
    add: (machine: { name: string; host: string; port: number }) =>
        send('/api-manager', machine),

    remove: (uuid: string) =>
        request(`/api-manager/${uuid}`, {method: 'DELETE'}).then(() => undefined),
}

// ---------------------------------------------------------------- one machine

// `PrinterMonitor.vue` and `SettingsTab.vue` both ask this on mount, and both mount at once for the
// same reason `watchPrinter` used to open more than once per uuid (#166): every tab pane is in the
// DOM from page load.
// Unlike the stream this is a one-shot GET, not a connection to keep open, so there is nothing to
// reference-count - instead, a request already in flight for a uuid is handed to the second caller
// instead of a second request being made, and the entry clears itself the moment it settles so a
// later, genuinely new request (a reconnect, a reload) is never served a stale answer.
const connectionRequests = new Map<string, Promise<ConnectionStatus>>()

function fetchConnection(uuid: string): Promise<ConnectionStatus> {
    const pending = connectionRequests.get(uuid)
    if (pending) {
        return pending
    }
    const request = getJson<ConnectionStatus>(`/api-printer/${uuid}/connection`)
        .finally(() => connectionRequests.delete(uuid))
    connectionRequests.set(uuid, request)
    return request
}

// The commands one printer accepts. Every one posts a small JSON body the server turns into
// G-code - the browser never sends a Marlin line itself, and deliberately has no "send raw G-code"
// escape hatch: a control needing something not listed here needs a backend change, not a workaround.
export function printer(uuid: string) {
    const at = (path: string) => `/api-printer/${uuid}${path}`
    return {
        connection: () => fetchConnection(uuid),

        connect: () => send(at('/connect'), {connect: true}),
        disconnect: () => send(at('/connect'), {connect: false}),

        /** `index` is the hotend; this farm has one today, so it is 0. */
        setHotendTarget: (index: number, temp: number) =>
            send(at('/set-temp'), {index, temp}),

        setBedTarget: (temp: number) => send(at('/set-bed-temp'), {temp}),

        // M155. The host already sends this when a socket opens; this is for changing the rate.
        autoReportTemperature: (period: number) =>
            send(at('/auto-report-temp'), {period}),

        // One reading, now (M105).
        reportTemperature: () => send(at('/report-temp'), {}),

        // G28. Naming no axis homes everything (Marlin's own rule) - a slow move that drags the
        // nozzle across the bed, so it is the operator's call, never issued on their behalf.
        home: (axes: { x?: boolean; y?: boolean; z?: boolean } = {}) =>
            send(at('/home'), axes),

        // relative is what a jog button means. An omitted axis is not zero - pass only the axes
        // being moved. feedRate is Marlin's F, in mm per minute.
        move: (move: {
            x?: number; y?: number; z?: number; e?: number
            feedRate?: number; relative?: boolean
        }) => send(at('/move'), move),

        // One levelling stop, as three moves the server sends as a unit: hop to travelZ, cross to
        // (x, y) at that height, descend to checkZ -
        //     G1 Z5 F600 / G1 X30 Y30 F3000 / G1 Z0.2 F600
        // Deliberately not three `move` calls: between them another tab's jog can interleave and
        // leave the nozzle crossing the bed at check height, which is a bed crash. The server
        // stringifies the bound BigDecimal, so send whole numbers as whole numbers - JS `5` becomes
        // `Z5` where `5.0` would become `Z5.0`.
        moveToBedCorner: (corner: {
            x?: number; y?: number; travelZ?: number; checkZ?: number
            xyFeedRate?: number; zFeedRate?: number
        }) => send(at('/bed-corner'), corner),

        // G29, bare - the probe's configured pass, refused server-side without Cap:Z_PROBE and
        // Cap:AUTOLEVEL or on a busy/printing/autotuning machine. Resolving means accepted, not
        // probed: the pass answers echo:busy: processing until it is done, so its progress is the
        // connection going BUSY and back on the stream. Nothing is stored - storeSettings() is M500.
        levelBed: () => send(at('/bed-leveling'), {}),

        // M420 V1 - the mesh the firmware holds, printed. It arrives on the stream as a
        // BedMeshReport, as G29's own printout does, not from this call.
        readBedMesh: () => send(at('/bed-leveling/mesh'), {}),

        // Marlin's 0..255 scale, not a percentage - convert at the control.
        setFanSpeed: (speed: number, index?: number) =>
            send(at('/fan'), {index: index ?? null, speed}),

        // M500. The one command here whose effect outlives the connection.
        storeSettings: () => send(at('/store-settings'), {}),

        // M503. The report arrives on the event stream as one SettingsReport, not from this call -
        // a tab opened late still gets it from the aggregate's kept run, so a tab must not fire this
        // again if a report has already arrived. DISABLE_M503 refuses with
        // UnknownCommand({command: 'M503'}).
        readSettings: () => send(at('/settings/read'), {}),

        // M501, the undo for this session's edits - recoverable, so no confirmation is warranted.
        // Answers a bare ok with no detail, so the server re-reads and the reverted values arrive
        // on the stream; do not prompt the operator to press Read afterwards.
        revertSettings: () => send(at('/settings/revert'), {}),

        // M502, the destructive one: discards live memory, and followed by storeSettings()
        // overwrites every stored calibration - the defaults and stored settings really do differ
        // on a measured machine. Like M501 it announces nothing and the server re-reads.
        resetSettingsToDefaults: () => send(at('/settings/defaults'), {}),

        // M504. The verdict arrives as EepromReport carrying the firmware's own message; "OK" is
        // the only text ever measured, so render the message rather than a tick/cross.
        validateSettings: () => send(at('/settings/validate'), {}),

        // M92, live memory only (storeSettings() persists it). Every setter below shares this
        // shape: an omitted axis is left alone, not zeroed - send only what is being changed.
        setStepsPerUnit: (axes: { x?: number; y?: number; z?: number; e?: number }) =>
            send(at('/settings/steps-per-unit'), axes),

        // M203, mm/second - not a move's mm per minute.
        setMaxFeedrates: (axes: { x?: number; y?: number; z?: number; e?: number }) =>
            send(at('/settings/max-feedrate'), axes),

        // M201, mm/s^2 - what the hardware can take.
        setMaxAccelerations: (axes: { x?: number; y?: number; z?: number; e?: number }) =>
            send(at('/settings/max-acceleration'), axes),

        // M204 P/R/T, mm/s^2 - clamped by setMaxAccelerations (Marlin applies the lower of the two).
        setAccelerations: (values: { print?: number; retract?: number; travel?: number }) =>
            send(at('/settings/acceleration'), values),

        // M205 B/S/T/J. minSegmentTimeUs is microseconds (integer); the feedrates are mm/s;
        // junctionDeviation is millimetres. The jerk words the same command carries are deliberately
        // absent - a junction-deviation build ignores them while appearing to take them.
        setAdvancedMotion: (values: {
            minSegmentTimeUs?: number; minFeedrate?: number
            minTravelFeedrate?: number; junctionDeviation?: number
        }) => send(at('/settings/advanced'), values),

        // M206, millimetres, added to every position after homing - z decides how close the nozzle
        // comes to the bed. An omitted axis is left alone, as everywhere in this group.
        setHomeOffset: (axes: { x?: number; y?: number; z?: number }) =>
            send(at('/settings/home-offset'), axes),

        // M303, the PID autotune - `/pid/autotune`, body {heater, target, cycles}. `heater` is 0 and
        // nothing else: this firmware has no bed PID (M304 answers Unknown command, E-1 answers
        // `Bad heater id`), so there is no selector to offer.
        //
        // Resolving means the run was accepted, not that it finished or that it will: it takes 59 s
        // for 3 cycles on the simulator and minutes per cycle on hardware, and everything it has to
        // say arrives on the stream as PidTuneStarted/PidTuneCycle/PidTuneResult and then
        // PidTuneFinished or PidTuneFailed. **There is no cancel**, here or anywhere - M108 and
        // M104 S0 were both written into a live run and neither aborted it; both were queued and
        // acknowledged after it ended. emergencyStop (M112) is the only way out and it halts the
        // whole machine. A run also blocks the command queue for its whole duration, so nothing else
        // should be sent to this machine while one is open.
        startPidAutotune: (run: { heater: number; target: number; cycles: number }) =>
            send(at('/pid/autotune'), run),

        // M301 and then M500 - `/pid/apply`, body {kp, ki, kd}: what makes a tuned result take
        // effect, because an autotune changes nothing by itself (M503 reported the same stored M301
        // before and after a completed run). Both halves measured through this endpoint against the
        // simulator: M503 read `M301 P46.30 I15.23 D35.19`, a POST of {44.56, 14.28, 34.75} was
        // answered `//action:notification Settings Stored`, and the next M503 read
        // `M301 P44.56 I14.28 D34.75`. So this persists - it is not the live-memory-only write the
        // settings setters above are, and a control over it may honestly say "and save".
        applyPidConstants: (pid: { kp: number; ki: number; kd: number }) =>
            send(at('/pid/apply'), pid),

        // M114. The answer arrives on the stream as PositionRs, not from this call - ask on demand
        // and after a move, never on a timer, which fills a busy printer's queue with questions.
        requestPosition: () => send(at('/position'), {}),

        // M21, also the only way to learn whether a card exists: success is SdCardOk on the stream,
        // anything else means none. The failure text is unmatched since it has never been
        // captured - the simulator always has a card.
        mountCard: () => send(at('/sd/mount'), {}),

        // M22. Ends a print running from the card, since the reader is the job's source - disable
        // the control while the last status seen was SdPrinting; the server does not second-guess it.
        releaseCard: () => send(at('/sd/release'), {}),

        // M20. The listing arrives on the stream as one SdFileList. No event means no answer - an
        // interrupted listing produces nothing, not a short list, so render that as unknown rather
        // than an empty card. Only .gcode/.gco/.g are listed; other names are on the card but hidden.
        listFiles: () => send(at('/sd/list'), {}),

        // M30, irreversible and unconfirmed by the machine. name must be the card's spelling (DOS
        // 8.3 upper case without long-filename support) - what the listing reported.
        deleteFile: (name: string) => send(at('/sd/delete'), {name}),

        // M23 then M24, sent as one unit. name is the card's spelling, as for deleteFile.
        printFile: (name: string) => send(at('/sd/print'), {name}),

        // M25. Pauses a print running from the card; the firmware holds it, not the host, so it
        // outlives this page and nothing here has to be kept to resume it.
        pauseSdPrint: () => send(at('/sd/pause'), {}),

        // M24 after a pause - see printFile's own comment on what M24 means after an M23/M25. There
        // is no event that says a print is paused rather than running (M27 answers the same either
        // way), so this is offered whenever a print is open and not gated on a paused state.
        resumeSdPrint: () => send(at('/sd/resume'), {}),

        // M524. Aborts a print running from the card. Does not touch the heaters or fan - see
        // StopSdPrint.java for why.
        stopSdPrint: () => send(at('/sd/stop'), {}),

        // M28, the file, M29. Resolves when the transfer has started, not finished - watch the
        // stream for SdUploadProgressed and treat any state but UPLOADING as the end. fileId names
        // something uploaded to /api-files first (see files.upload); an extension is not required,
        // since the server adds one if missing and the first progress event names what it became.
        // The machine takes nothing else until M29 - disable other controls while it runs.
        //
        // `binary` asks for Marlin's binary file transfer instead of the ASCII M28 stream, and is
        // required rather than defaulted: a caller that has not thought about which protocol it
        // wants is a caller picking one by accident. The server answers 409 if the firmware did not
        // report BINARY_FILE_TRANSFER, so it is the authority and the browser's capability check is
        // only courtesy; the mode that actually ran comes back on SdUploadProgressed.binary.
        //
        // `trim` asks for comments and blank lines to be left out of what reaches the card, and is
        // required for the same reason - except that it only decides anything for a binary
        // transfer, since the ASCII path strips them unconditionally. What actually ran comes back
        // on SdUploadProgressed.trimmed, which is therefore not an echo of this.
        //
        // `preheat` asks for the file's own first-layer temperatures to be set while the transfer
        // runs, which is minutes of heating taken off the front of the print. The server resolves
        // them from the stored file and does nothing at all if it named none, so this is a hint and
        // never a temperature: there is no way to say *what* to heat to from here. What it actually
        // heated comes back on SdUploadProgressed.preheat.
        //
        // No card name: the server writes the file under the short name it gave it when it landed
        // (GcodeFile.shortName), and that is what comes back on SdUploadProgressed.file.
        uploadToCard: (fileId: string, binary: boolean, trim: boolean, preheat: boolean) =>
            send(at('/sd/upload'), {fileId, binary, trim, preheat}),

        // A stop, not a cancel: the content ends but M29 still goes out, leaving a short closed file
        // (safe to delete, not to print). Expect state: 'CANCELLED'.
        cancelCardUpload: () => send(at('/sd/upload/cancel'), {}),

        // M112, at the one priority above everything else on the wire - including an M28 transfer
        // holding it exclusively, which is why this is not one of the commands above. Answers a
        // ControlOutcome like cancelCardUpload does, so a refusal arrives as a RequestFailed
        // carrying the server's own sentence; nothing in the body is read here.
        emergencyStop: () => send(at('/emergency-stop'), {}),

        // The Terminal tab's typed line (#135), and the one call on this surface carrying G-code
        // rather than a description of an intent. It is a narrow exception, not the escape hatch the
        // comment above rules out: a control with a shape keeps its own endpoint, and posting
        // `M106 S200` here to do what setFanSpeed does would be a defect.
        //
        // Resolving means queued, not delivered: what actually went on the wire arrives on
        // watchTerminal as a SENT line, framed, which is better evidence and needs no reply here.
        // The three refusals are 400 for a line that must never reach a wire, 409 for no link and
        // 404 for no such machine; each carries a sentence written for whoever typed it, which
        // RequestFailed.message already holds - show it rather than a status.
        sendLine: (line: string) => send(at('/terminal'), {line}),
    }
}

// ---------------------------------------------------------------- stored files

// The server's own G-code store, where a file goes before it can go to a card. Deliberately not
// multipart: the body is the bytes and the name travels in a header (see GcodeFileController), so
// the same stored file can be sent to several machines without being uploaded again.
export const files = {
    all: () => getJson<GcodeFile[]>('/api-files'),

    one: (id: string) => getJson<GcodeFile>(`/api-files/${id}`),

    // sizeBytes in the response is the denominator an SD transfer's progress bar divides by.
    upload: async (file: File): Promise<GcodeFile> => {
        const response = await request('/api-files', {
            method: 'POST',
            // A header value cannot carry a character above U+00FF - fetch throws on `Ёлка.gcode`
            // before anything is sent - so the name travels percent-encoded, and says so (#218).
            headers: {
                'X-File-Name': encodeURIComponent(file.name),
                'X-File-Name-Encoding': 'uri',
                'Content-Type': 'application/octet-stream',
            },
            body: file,
        })
        return await response.json() as GcodeFile
    },

    remove: (id: string) =>
        request(`/api-files/${id}`, {method: 'DELETE'}).then(() => undefined),

    /**
     * Every key the slicer wrote for one file - see {@link FileMetadata} for what the values may be.
     *
     * Deliberately not part of `all()`: it is 15-20 strings per file, which a listing of twenty
     * files has no use for. Ask for one file, when somebody asks to see it.
     */
    metadata: (id: string) => getJson<FileMetadata>(`/api-files/${id}/metadata`),

    // An address for an <img src>, not a fetch: the browser loads and caches it itself, and the
    // server marks it immutable since a stored file's picture never changes.
    thumbnailUrl: (id: string) => `/api-files/${id}/thumbnail`,
}

// ---------------------------------------------------------------- people

export const users = {
    /** ADMIN only. Never carries a password hash - see `UserController.Account`. */
    all: () => getJson<Account[]>('/api-users'),
    add: (account: { username: string; password: string; role: string }) =>
        send('/api-users', account),
    changePassword: (username: string, password: string) =>
        send(`/api-users/${encodeURIComponent(username)}/password`, {password}, 'PUT'),
    remove: (username: string) =>
        request(`/api-users/${encodeURIComponent(username)}`, {method: 'DELETE'})
            .then(() => undefined),
}

// ---------------------------------------------------------------- streams

type Listener = (message: EventMessage) => void

// A component that subscribes must release this in onUnmounted - the same rule the backend applies
// to sockets and reactors.
export interface Subscription {
    close(): void
}

function subscribe(url: string, onMessage: Listener, onReopen?: () => void): Subscription {
    const source = new EventSource(url, {withCredentials: true})

    const listener = (e: MessageEvent) => {
        try {
            onMessage(JSON.parse(e.data) as EventMessage)
        } catch (error) {
            console.warn(`{${url}} unreadable message`, error)
        }
    }
    source.addEventListener('message', listener)
    // Every `open` after the first is EventSource's own reconnect, after the server ended the stream.
    let opened = false
    const reopened = () => {
        if (opened) {
            onReopen?.()
        }
        opened = true
    }
    source.addEventListener('open', reopened)
    source.addEventListener('error', () => {
        // EventSource reconnects by itself; a closed one means the server refused us, which after
        // a session expiry is what a logged-out browser gets.
        if (source.readyState === EventSource.CLOSED) {
            console.warn(`{${url}} closed by the server`)
        }
    })

    return {
        close() {
            source.removeEventListener('message', listener)
            source.removeEventListener('open', reopened)
            source.close()
        },
    }
}

// Every machine's events on one subscription (plan item D2) - opening one per printer instead is
// the mistake this prevents, since /api-printer/{id}/stream instantiates a reactor as a side
// effect. Begins with a snapshot of every machine, so a page draws itself from the stream alone
// rather than listing first and subscribing after, which leaves a gap where an event goes missing.
export function watchFarm(onMessage: Listener, onReopen?: () => void): Subscription {
    return subscribe('/api-farm/stream', onMessage, onReopen)
}

// ---------------------------------------------------------------- the printer stream pool

// One machine, for a page that is looking at exactly that machine - except that a Monitor page is
// three islands (Overview, Storage, Settings) all looking at the *same* machine, and Bootstrap
// keeps every tab pane in the DOM from load, so all three mount - and all three used to call
// `watchPrinter` - at once (#166). This pool shares one `EventSource` per uuid across every such
// caller: the first subscribe opens it, each later one for the same uuid only adds a listener, and
// `close()` removes only that caller's own listener. The connection itself closes when the last
// subscriber for that uuid releases it, never before - so one island unmounting (or the Terminal
// tab's own stream, which is a different endpoint entirely) never tears down the others' feed.
interface PooledStream {
    source: EventSource
    listeners: Set<Listener>
}

const printerStreams = new Map<string, PooledStream>()

function openPrinterStream(uuid: string): PooledStream {
    const url = `/api-printer/${uuid}/stream`
    const source = new EventSource(url, {withCredentials: true})
    const listeners = new Set<Listener>()

    source.addEventListener('message', (e: MessageEvent) => {
        let message: EventMessage
        try {
            message = JSON.parse(e.data) as EventMessage
        } catch (error) {
            console.warn(`{${url}} unreadable message`, error)
            return
        }
        // Every caller sharing this connection gets the message independently - one listener's own
        // failure must not stop the others on the pool from receiving it.
        for (const listener of listeners) {
            try {
                listener(message)
            } catch (error) {
                console.warn(`{${url}} listener failed`, error)
            }
        }
    })
    source.addEventListener('error', () => {
        // EventSource reconnects by itself; a closed one means the server refused us, which after
        // a session expiry is what a logged-out browser gets.
        if (source.readyState === EventSource.CLOSED) {
            console.warn(`{${url}} closed by the server`)
        }
    })

    const pooled: PooledStream = {source, listeners}
    printerStreams.set(uuid, pooled)
    return pooled
}

/** One machine, for a page that is looking at exactly that machine - see the pool above this. */
export function watchPrinter(uuid: string, onMessage: Listener): Subscription {
    const pooled = printerStreams.get(uuid) ?? openPrinterStream(uuid)
    pooled.listeners.add(onMessage)

    return {
        close() {
            pooled.listeners.delete(onMessage)
            if (pooled.listeners.size === 0) {
                pooled.source.close()
                printerStreams.delete(uuid)
            }
        },
    }
}

/**
 * One machine's raw wire lines, both directions, as `TerminalTraffic` - the console's stream.
 *
 * A genuinely separate connection from {@link watchPrinter} rather than a second copy of it: this is
 * a different endpoint carrying what the monitor stream deliberately leaves out (the lines no decoder
 * claimed, the acknowledgements held back as flow control) at a volume that has no business being
 * fanned out to the farm-wide dashboard. The one-stream-per-farm rule is about not opening the *same*
 * stream N times; this is not that.
 *
 * Unlike every other stream here it **replays a bounded scrollback** - the server's last 256 lines -
 * because a console's content is its scrollback, so the first burst a listener receives is history.
 * Nothing is persisted: the live session is the whole of it (#135 point 3).
 */
export function watchTerminal(uuid: string, onMessage: Listener): Subscription {
    return subscribe(`/api-printer/${uuid}/terminal/stream`, onMessage)
}
