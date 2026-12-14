<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import ConnectionBadge from './ConnectionBadge.vue'
import FanControl from './FanControl.vue'
import MotionControl from './MotionControl.vue'
import TemperatureControl, {BED_PRESETS, HOTEND_PRESETS} from './TemperatureControl.vue'
import {files as fileStore, printer, RequestFailed, watchPrinter, type Subscription} from '../api/client'
import type {
    ConnectionState,
    ConnectionStateChanged,
    EventMessage,
    FarmRole,
    GcodeFile,
    HeaterReading,
    PositionRs,
    SdCurrentFile,
    SdPrinting,
    TemperatureRs,
} from '../api/types'
import {isTemperature, isUsable} from '../api/types'
import {clock, estimate, filamentUsed, sliceSummary, timeOfDay} from '../format'
import {printingFile} from '../storage'

/**
 * One machine: where its connection is, what it is reading, and the controls that change that.
 *
 * This page is the only place a per-printer stream is opened. Opening the same stream from a list
 * is what plan item D2 forbids - each subscription instantiates a reactor server-side - but here the
 * page is that one machine, so the cost is the point.
 *
 * Commands are offered only once the machine has proved it takes them (`IDLE`/`BUSY`, not merely
 * `ONLINE` - a socket with nothing plugged in also satisfies that). `target`/`power` are nullable in
 * a reading, so a control renders "-" rather than a zero the firmware never claimed. `M500` and the
 * rest of the EEPROM operations live on the Settings tab now, gated on `Cap:EEPROM`; the button
 * moved rather than being copied, and a test asserts the string is absent from here.
 *
 * A print running from the card is *observed* here rather than owned (#147): `SdPrinting` is `M27`'s
 * answer, which the farm asks for on a timer while connected, so a print started from the Storage
 * tab, from another browser or from the printer's own screen all look the same from here. That is
 * what the progress figures below are honest about and what the controls are gated on.
 *
 * **The card-print island exists only while `sdPrinting !== null`** (#201), which reverses the
 * earlier choice to keep it - and its Resume - up at all times. The claim that justified that was
 * wrong about this firmware: a **paused print is still reported as printing**, with the position
 * frozen, so there is no state in which an operator needs a Resume that no `SdPrinting` accompanies.
 * Measured 2026-12-10 against MarlinSim bugfix-2.1.x:
 *
 * ```
 * >> M25     << //action:notification Print Paused / //action:pause
 * >> M27     << SD printing byte 164/269      (x5 over 7 s, position frozen)
 * >> M27 C   << Current file: CUR.GCO         (named throughout)
 * >> M24     << //action:resume
 * >> M27     << SD printing byte 250/269      (moving again)
 * ```
 *
 * The host polls every three seconds, so a page opened on a paused print gets the island, and Resume
 * with it, within one period. The known cost is that first period: between the page opening and the
 * first poll landing there is no island at all, even for a machine that is printing. Stated rather
 * than patched - a spinner or a placeholder there would be a guess about a machine nobody has asked
 * yet.
 *
 * **What is printing** comes from `SdCurrentFile` (`M27 C`), which `:backend:core` asks for only
 * while a print is running: it restates the same name every poll, arrives up to three seconds *after*
 * the first `SdPrinting` - so the bar renders nameless for that window - and simply stops at the end,
 * which is why the name is dropped on `SdNotPrinting` and on `OFFLINE` beside `sdPrinting` itself.
 * The name is the card's DOS 8.3 spelling, so `storage.ts`'s `printingFile` matches it against
 * `shortName` as well as `name`; `GET /api-files` is fetched once on mount (the store is the farm's,
 * not this machine's) and a refusal leaves the island working without the detail. A name nothing
 * matches is ordinary - a print started from the printer's own screen - and reads as a fact.
 *
 * **Two figures for "left", and the slicer's wins where there is one**: remaining =
 * `estimatedSeconds × (1 - position/size)`, falling back to the byte rate measured here. Not because
 * it is better arithmetic - bytes through a file are not linear in time, since first layers are dense
 * and infill is sparse - but because it is *stable*: the byte rate is measured only since this tab
 * opened and resets on every reload, while the slicer's estimate survives a refresh and is there for
 * the first sample. Which one is showing is labelled, since they can disagree by a lot.
 */

const props = withDefaults(defineProps<{
    uuid: string
    name: string
    role?: FarmRole
}>(), {role: 'VIEWER'})

const mayControl = computed(() => props.role === 'OPERATOR' || props.role === 'ADMIN')

const state = ref<ConnectionState>('OFFLINE')
const attempt = ref(0)
const reason = ref<string | null>(null)

// The last reading of each sensor, or nulls until the machine reports one.
const unknown: HeaterReading = {current: 0, target: null, power: null}
const hotend = ref<HeaterReading>(unknown)
const bed = ref<HeaterReading>(unknown)
const position = ref<Record<string, number>>({})

// What this page last asked the fan for - Marlin does not report fan speed (see FanControl). Reset
// when the link drops, since a remembered value would describe a machine since power-cycled.
const fanSpeed = ref<number | null>(null)

// The last `M27` that said something is printing, or null for the machine's other answer. Reset when
// the link drops, for the same reason `position` and `fanSpeed` above are.
const sdPrinting = ref<SdPrinting | null>(null)

// What the card says it has open (`M27 C`), and the server's own files to look it up in - see the
// component doc for why the name lags the bar and when it is dropped.
const currentFile = ref<string | null>(null)
const stored = ref<GcodeFile[]>([])

// The print's own clock and the last position sample it was measured against, exactly as
// StorageTab.vue measures an upload. `rate` is bytes a second, null until two samples exist to
// divide.
const startedAt = ref<number | null>(null)
const sample = ref<{ bytes: number; at: number } | null>(null)
const rate = ref<number | null>(null)

const failure = ref<string | null>(null)
const api = printer(props.uuid)

const live = computed(() => isUsable(state.value))
const controlsEnabled = computed(() => mayControl.value && live.value)

const percent = computed(() => {
    const progress = sdPrinting.value
    if (!progress || progress.size <= 0) {
        return 0
    }
    return Math.min(100, Math.round((progress.position / progress.size) * 100))
})

/**
 * Elapsed since this tab started watching, which is **not** elapsed since the print started: a print
 * may already have been under way when the page opened, including one begun from the printer's own
 * screen, and nothing on the stream says when it began. So this counts from the first `SdPrinting`
 * seen here, and `remaining` divides what is left of the file by the last two samples' rate - the
 * same arithmetic StorageTab.vue does for an upload, where the figure is exact because the click that
 * started it was in that component.
 *
 * The honest fix is not here: it needs Marlin's `M31`, whose `Print time` line reaches the host as an
 * unstructured `EchoMessage` (HandshakeProbe's capture) with no typed reply behind it - so a correct
 * answer begins with a `ReportPrintTime` reply in `:gcode`, not with more arithmetic in this file.
 */
const elapsed = computed(() => {
    const started = startedAt.value
    const last = sample.value
    return started === null || last === null ? null : clock((last.at - started) / 1000)
})

// The stored file this print is reading, matched on both names (`storage.ts`), and null for a print
// whose name has not arrived yet or that nothing stored accounts for.
const printedFile = computed(() => printingFile(stored.value, currentFile.value))

// What a person uploaded, falling back to the only name there is. The card's own spelling is offered
// as a title where the two differ, so neither name is hidden.
const shownName = computed(() => printedFile.value?.name ?? currentFile.value)
const cardSpelling = computed(() =>
    printedFile.value && printedFile.value.name !== currentFile.value ? currentFile.value : null)

// Null for a file nothing was read from, and the caption renders nothing rather than an apology for
// it - see `sliceSummary`, whose whole reason for existing apart from `fileDetail` is this call site.
const summary = computed(() => printedFile.value ? sliceSummary(printedFile.value) : null)

// Only while bytes are still moving: a rate measured before a pause stopped being true, and dividing
// by it would count a stalled print down to zero.
const measuredSeconds = computed(() => {
    const progress = sdPrinting.value
    const perSecond = rate.value
    if (!progress || perSecond === null || perSecond <= 0) {
        return null
    }
    const left = progress.size - progress.position
    return left <= 0 ? null : left / perSecond
})

// The slicer's own estimate, scaled by how much of the file is left to read - see the component doc
// for why this wins over the measured rate above.
const slicerSeconds = computed(() => {
    const progress = sdPrinting.value
    const total = printedFile.value?.slice.estimatedSeconds ?? null
    if (!progress || total === null || progress.size <= 0) {
        return null
    }
    const left = total * (1 - progress.position / progress.size)
    return left <= 0 ? null : left
})

const leftSeconds = computed(() => slicerSeconds.value ?? measuredSeconds.value)
const left = computed(() => clock(leftSeconds.value))
const leftSource = computed(() => slicerSeconds.value !== null ? 'slicer' : 'measured')

// A bare `(slicer)` is a label only to somebody who read this file, so the parenthetical carries the
// sentence the component doc gives at length - which figure it is, and therefore why the two disagree.
const leftTitle = computed(() => slicerSeconds.value !== null
    ? 'The slicer\'s own estimate for this file, scaled by how much of it is still to read.'
    : 'The byte rate measured in this tab since it was opened, over what is left of the file.')

// Measured from the last sample rather than from render time: the same instant the rest of these
// figures describe, and one that changes only when a reading does.
const eta = computed(() => {
    const seconds = leftSeconds.value
    const last = sample.value
    return seconds === null || last === null ? null : timeOfDay(last.at + seconds * 1000)
})

function forgetProgress() {
    startedAt.value = null
    sample.value = null
    rate.value = null
}

function track(progress: SdPrinting) {
    const at = Date.now()
    if (startedAt.value === null) {
        startedAt.value = at
    }
    const previous = sample.value
    if (previous !== null) {
        const seconds = (at - previous.at) / 1000
        const bytes = progress.position - previous.bytes
        // A sample that moved nothing says nothing about the rate - a paused print answers the same
        // position every three seconds - so the previous reading stands rather than becoming 0 B/s.
        if (seconds > 0 && bytes > 0) {
            rate.value = bytes / seconds
        }
    }
    sample.value = {bytes: progress.position, at}
}

function onMessage(message: EventMessage) {
    if (message.id !== props.uuid) {
        return
    }
    if (isTemperature(message.type)) {
        const event = message.event as TemperatureRs
        hotend.value = event.hotend ?? unknown
        bed.value = event.bed ?? unknown
        return
    }
    switch (message.type) {
        case 'ConnectionStateChanged': {
            const event = message.event as ConnectionStateChanged
            state.value = event.to
            attempt.value = event.attempt
            reason.value = event.reason
            if (event.to === 'OFFLINE') {
                // A machine that went away kept none of this. Showing a position from before the
                // disconnection would be worse than showing none: it reads as current.
                position.value = {}
                fanSpeed.value = null
                sdPrinting.value = null
                currentFile.value = null
                forgetProgress()
            }
            break
        }
        case 'PositionRs': {
            position.value = {...(message.event as PositionRs).axes}
            break
        }
        case 'SdPrinting': {
            // A fresh sequence starts its own clock: the figures are relative to when this tab began
            // watching this print, and a previous print's rate says nothing about this one.
            if (sdPrinting.value === null) {
                forgetProgress()
            }
            const event = message.event as SdPrinting
            sdPrinting.value = event
            track(event)
            break
        }
        case 'SdCurrentFile': {
            // Restated every poll with the same name, so this is an assignment and not an append.
            currentFile.value = (message.event as SdCurrentFile).file
            break
        }
        case 'SdNotPrinting': {
            sdPrinting.value = null
            // Nothing sends a final `SdCurrentFile(null)` reliably, so this is where the name goes.
            currentFile.value = null
            forgetProgress()
            break
        }
        default:
            break
    }
}

async function guarded(work: () => Promise<unknown>) {
    try {
        await work()
        failure.value = null
    } catch (error) {
        if (error instanceof RequestFailed && error.status !== 401) {
            failure.value = error.message
        }
    }
}

const connect = () => guarded(() => api.connect())
const disconnect = () => guarded(() => api.disconnect())
const setHotend = (temp: number) => guarded(() => api.setHotendTarget(0, temp))
const setBed = (temp: number) => guarded(() => api.setBedTarget(temp))
const readNow = () => guarded(() => api.reportTemperature())
const readPosition = () => guarded(() => api.requestPosition())

const home = (axes: { x?: boolean; y?: boolean; z?: boolean }) =>
    // Ask where it ended up: homing moves the machine, and nothing reports position unasked.
    guarded(async () => {
        await api.home(axes)
        await api.requestPosition()
    })

const jog = (move: { x?: number; y?: number; z?: number; e?: number; feedRate: number }) =>
    guarded(async () => {
        await api.move({...move, relative: true})
        await api.requestPosition()
    })

const pausePrint = () => guarded(() => api.pauseSdPrint())
const resumePrint = () => guarded(() => api.resumeSdPrint())

function stopPrint() {
    if (!window.confirm('Stop the print on the card?\n\nThe part is lost and the print cannot be '
            + 'continued. The heaters are left as they are.')) {
        return
    }
    void guarded(() => api.stopSdPrint())
}

// No confirmation, deliberately: an emergency stop is pressed when something is already going wrong,
// and a dialog in front of it would be a second thing to get past. The machine needs a reset
// afterwards - M112 halts the firmware, it does not pause it.
const emergencyStop = () => guarded(() => api.emergencyStop())

const setFan = (speed: number) => guarded(async () => {
    await api.setFanSpeed(speed)
    fanSpeed.value = speed
})

let subscription: Subscription | null = null

onMounted(async () => {
    subscription = watchPrinter(props.uuid, onMessage)
    // The stream announces transitions; this asks where the machine is *now*, which matters when
    // the page is opened against a machine that has been quietly idle for an hour.
    await guarded(async () => {
        const status = await api.connection()
        state.value = status.state
        attempt.value = status.attempt
        reason.value = status.reason
    })
    // The farm's file store, not this machine's card, so once is enough and nothing is asked of the
    // printer. Guarded like everything else: a refusal leaves the bar working without file detail.
    await guarded(async () => {
        stored.value = await fileStore.all()
    })
})

onUnmounted(() => {
    subscription?.close()
    subscription = null
})
</script>

<template>
  <div class="card-header monitor-head">
    <h3 class="card-title mb-0">{{ name }}</h3>
    <span class="uuid">{{ uuid }}</span>
    <ConnectionBadge :state="state" :attempt="attempt" :reason="reason"/>
    <div v-if="mayControl" class="tools">
      <button type="button" class="btn btn-sm btn-primary"
              :disabled="live" @click="connect()">Connect
      </button>
      <button type="button" class="btn btn-sm btn-outline-danger"
              :disabled="state === 'OFFLINE'" @click="disconnect()">Disconnect
      </button>
      <!-- Solid rather than outlined, and set apart from the print controls below: this is not
           the gentle end of a print. Gated on the link and the role only - never on a print
           being believed to be running, since that belief is what an emergency stop is for. -->
      <button type="button" class="btn btn-sm btn-danger ms-2"
              :disabled="!controlsEnabled" @click="emergencyStop()"
              title="M112. Halts the firmware at once, ahead of anything queued. The machine needs a reset afterwards.">
        Emergency stop
      </button>
    </div>
  </div>

  <div class="card-body">
    <div v-if="failure" class="alert alert-warning" role="alert">{{ failure }}</div>

    <div v-if="!live" class="alert alert-secondary" role="alert">
      <span v-if="state === 'ONLINE'">
        A socket is open, but the firmware has not acknowledged anything yet — controls stay off
        until it does.
      </span>
      <span v-else-if="state === 'CONNECTING'">Connecting…</span>
      <span v-else>This machine is not connected.</span>
    </div>

    <!-- Nothing is printing, so there is nothing to say: a paused print is still reported as
         printing (see the component doc), so this is never hiding a Resume somebody needs. -->
    <section v-if="sdPrinting !== null" class="panel">
      <div class="panel-head">
        <h4 class="card-title">Printing from the card</h4>
        <div v-if="mayControl" class="btn-group btn-group-sm ms-auto">
          <button type="button" class="btn btn-outline-secondary"
                  :disabled="!controlsEnabled" @click="pausePrint()">Pause
          </button>
          <button type="button" class="btn btn-outline-secondary"
                  :disabled="!controlsEnabled" @click="resumePrint()">Resume
          </button>
          <button type="button" class="btn btn-outline-danger"
                  :disabled="!controlsEnabled" @click="stopPrint()">Stop
          </button>
        </div>
      </div>

      <div class="print-row">
        <span class="num pct">{{ percent }}<span class="unit">%</span></span>
        <div class="progress flex-grow-1" role="progressbar" :aria-valuenow="percent"
             aria-valuemin="0" aria-valuemax="100" aria-label="Card print progress">
          <div class="progress-bar" :style="{width: percent + '%'}"></div>
        </div>
        <!-- "Watched" and not "elapsed": see the elapsed computed for why this view cannot say
             when the print began. Which "left" is showing is named, since the slicer's figure and
             the measured rate can disagree by a lot - see the component doc. -->
        <span v-if="elapsed" class="num small text-muted">
          {{ elapsed }} watched<template v-if="left"> · ~{{ left }} left <span class="src"
              :title="leftTitle">({{ leftSource }})</span><template
              v-if="eta"> · about {{ eta }}</template></template>
          <template v-else> · estimating…</template>
        </span>
      </div>

      <!-- What is printing, as soon as the card says - up to one poll after the bar appears. -->
      <div v-if="shownName" class="print-file">
        <!-- The slicer's own preview, read when the file was stored, linked to the full size as the
             Storage tab's rows link theirs. -->
        <a v-if="printedFile?.thumbnail" :href="fileStore.thumbnailUrl(printedFile.id)"
           target="_blank" rel="noopener">
          <img :src="fileStore.thumbnailUrl(printedFile.id)" :alt="`Preview of ${shownName}`"
               class="thumb" loading="lazy"/>
        </a>
        <div class="about">
          <span class="name" :title="cardSpelling
                ? `On the card as ${cardSpelling} - this firmware lists DOS 8.3 names, so that is what the card calls it.`
                : undefined">{{ shownName }}</span>
          <!-- The same helpers and therefore the same wording as the Storage tab's own columns. The
               two figures read "not stated", never "0 min" - two separate facts a slicer may each
               have omitted, which is exactly what those columns show. The summary after them is
               omitted entirely when there is none, rather than being a third way of saying it. -->
          <span v-if="printedFile" class="meta">
            <span :class="printedFile.slice.estimatedSeconds === null
                  ? 'text-muted fst-italic' : 'num'">{{ estimate(printedFile.slice) }}</span>
            ·
            <span :class="printedFile.slice.filamentMillimetres === null
                  ? 'text-muted fst-italic' : 'num'">{{ filamentUsed(printedFile.slice) }}</span>
            <template v-if="summary"> · {{ summary }}</template>
          </span>
          <!-- A fact, not a failure: a print started from the printer's own screen names a file
               this server never held. -->
          <span v-else class="meta">Not one of the server's files, so there is no slicer summary
            for it.</span>
        </div>
      </div>
    </section>

    <div class="monitor-grid">
      <section class="panel">
        <div class="panel-head">
          <h4 class="card-title">Heaters &amp; fan</h4>
          <button type="button" class="btn btn-sm btn-ghost ms-auto"
                  :disabled="!controlsEnabled" @click="readNow()">
            Read temperatures now
          </button>
        </div>

        <TemperatureControl
            name="Nozzle"
            :current="hotend.current"
            :target="hotend.target"
            :power="hotend.power"
            :presets="HOTEND_PRESETS"
            :max="350"
            :can-control="controlsEnabled"
            @change="setHotend"
        />

        <TemperatureControl
            name="Bed"
            :current="bed.current"
            :target="bed.target"
            :power="bed.power"
            :presets="BED_PRESETS"
            :max="120"
            :can-control="controlsEnabled"
            @change="setBed"
        />

        <FanControl
            :speed="fanSpeed"
            :can-control="controlsEnabled"
            @change="setFan"
        />
      </section>

      <section class="panel">
        <div class="panel-head">
          <h4 class="card-title">Motion</h4>
          <button type="button" class="btn btn-sm btn-ghost ms-auto"
                  :disabled="!controlsEnabled" @click="readPosition()">
            Read position
          </button>
        </div>
        <MotionControl
            :position="position"
            :can-control="controlsEnabled"
            @home="home"
            @jog="jog"
        />
      </section>
    </div>
  </div>
</template>
