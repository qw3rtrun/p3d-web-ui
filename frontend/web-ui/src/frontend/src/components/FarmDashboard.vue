<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import ConnectionBadge from './ConnectionBadge.vue'
import {farm, printer, RequestFailed, watchFarm, type Subscription} from '../api/client'
import type {
    ConnectionStateChanged,
    ConnectionState,
    Descriptor,
    EventMessage,
    FarmRole,
    MachineJoinedFarm,
    SdPrinting,
    TemperatureRs,
} from '../api/types'
import {isLinked, isTemperature, isUsable} from '../api/types'

/**
 * Every printer in the farm, live, on **one** subscription - plan item D2.
 *
 * The obvious build is one `EventSource` per row. That is the thing D2 exists to prevent:
 * `/api-printer/{id}/stream` instantiates a reactor as a side effect, so forty rows would open
 * forty sockets to render a page that is only looking. `/api-farm/stream` opens nothing.
 */

const props = withDefaults(defineProps<{ role?: FarmRole }>(), {role: 'VIEWER'})

const mayControl = computed(() => props.role === 'OPERATOR' || props.role === 'ADMIN')
const mayAdminister = computed(() => props.role === 'ADMIN')

interface Row {
    uuid: string
    name: string
    host: string
    port: number
    state: ConnectionState
    attempt: number
    reason: string | null
    hotend: number | null
    bed: number | null
    // The last `M27` that said something is printing from the card, or null for the other answer -
    // a percentage beside the badge, not a second progress UI (#147). The farm stream's opening
    // snapshot carries the last one if the machine has one; otherwise a row reads null until an `M27`.
    printing: { position: number; size: number } | null
}

const rows = ref<Record<string, Row>>({})
const failure = ref<string | null>(null)
const loading = ref(true)

/** Alphabetical, so a row does not move when a printer happens to speak. */
const ordered = computed(() =>
    Object.values(rows.value).sort((a, b) => a.name.localeCompare(b.name)))

const anyMachines = computed(() => ordered.value.length > 0)

function blank(uuid: string, name = 'unknown'): Row {
    return {
        uuid, name, host: '', port: 0,
        state: 'OFFLINE', attempt: 0, reason: null,
        hotend: null, bed: null, printing: null,
    }
}

/** The page head's one-line census, so a glance says how the farm is without reading tiles. */
const census = computed(() => {
    const all = ordered.value
    return {
        total: all.length,
        printing: all.filter(row => progressOf(row) !== null).length,
        usable: all.filter(row => isUsable(row.state)).length,
        failed: all.filter(row => row.state === 'ERROR').length,
        offline: all.filter(row => row.state === 'OFFLINE').length,
    }
})

/** The tile header's state dot - the same reading as ConnectionBadge, in the theme's state colours. */
function toneOf(row: Row): string {
    if (row.state === 'ERROR') return 't-err'
    if (progressOf(row) !== null) return 'text-primary'
    if (isUsable(row.state)) return 't-ok'
    if (row.state === 'CONNECTING') return 't-warn'
    if (isLinked(row.state)) return 't-info'
    return 't-off'
}

/** A row's print as a whole percentage, or null when the row is not printing. */
function progressOf(row: Row): number | null {
    const printing = row.printing
    if (printing === null || printing.size <= 0) {
        return null
    }
    return Math.min(100, Math.round((printing.position / printing.size) * 100))
}

function rowFor(uuid: string): Row {
    const existing = rows.value[uuid]
    if (existing) {
        return existing
    }
    const created = blank(uuid)
    rows.value[uuid] = created
    return created
}

function adopt(machine: Descriptor, withState = true) {
    const row = rowFor(machine.uuid)
    row.name = machine.name
    row.host = machine.connection.host
    row.port = machine.connection.port
    // The roster's `state` is its own record of the last transition core announced. The stream is
    // more current, so it only fills in a row the stream has not spoken about yet.
    if (withState && row.state === 'OFFLINE' && machine.state) {
        row.state = machine.state
    }
}

function onMessage(message: EventMessage) {
    if (isTemperature(message.type)) {
        // A machine with no bed sensor reports none, so this is the one place that has to say
        // "unknown" rather than read `.current` off a null - which is what the old flattened
        // record hid by sending zeroes.
        const event = message.event as TemperatureRs
        const row = rowFor(message.id)
        row.hotend = event.hotend?.current ?? null
        row.bed = event.bed?.current ?? null
        return
    }
    switch (message.type) {
        case 'ConnectionStateChanged': {
            const event = message.event as ConnectionStateChanged
            const row = rowFor(message.id)
            row.state = event.to
            row.attempt = event.attempt
            row.reason = event.reason
            if (event.to === 'OFFLINE') {
                // Nothing will contradict a stale percentage: no M27 is asked of a machine the farm
                // has let go, so the chip would sit there claiming a print nobody is watching.
                row.printing = null
            }
            break
        }
        case 'SdPrinting': {
            rowFor(message.id).printing = message.event as SdPrinting
            break
        }
        case 'SdNotPrinting': {
            rowFor(message.id).printing = null
            break
        }
        case 'MachineJoinedFarm': {
            // A printer registered while this page was open - D2's done-when.
            const event = message.event as MachineJoinedFarm
            rowFor(message.id).name = event.name
            // The join carries a name but not an address; the roster has the rest.
            void refresh()
            break
        }
        case 'MachineLeftFarm': {
            delete rows.value[message.id]
            break
        }
        default:
            // Most events are not this page's business - job progress, firmware reports. Ignoring
            // them is correct; logging each one would drown the console on a busy farm.
            break
    }
}

async function refresh(reconnected = false) {
    try {
        const roster = await farm.all()
        if (reconnected) {
            const known = new Set(roster.map(machine => machine.uuid))
            Object.keys(rows.value).filter(uuid => !known.has(uuid)).forEach(uuid => delete rows.value[uuid])
            // The new connection's snapshot speaks for every machine's state; the roster may lag it.
            roster.forEach(machine => adopt(machine, false))
        } else {
            roster.forEach(machine => adopt(machine))
        }
        failure.value = null
    } catch (error) {
        if (error instanceof RequestFailed && error.status !== 401) {
            failure.value = error.message
        }
    }
}

// The card does not need removing here: deleting publishes MachineLeftFarm, and the farm stream
// this page already holds carries it, so the row disappears for every open dashboard.
async function remove(row: Row) {
    const warning = [
        `Remove ${row.name} from the farm?`,
        'It stops being monitored and any queued job for it is left without a machine. '
        + 'The printer itself is not touched.',
    ].join('\n\n')

    if (!window.confirm(warning)) {
        return
    }
    try {
        await farm.remove(row.uuid)
        failure.value = null
    } catch (error) {
        if (error instanceof RequestFailed && error.status !== 401) {
            failure.value = error.message
        }
    }
}

async function act(uuid: string, action: 'connect' | 'disconnect') {
    try {
        await (action === 'connect' ? printer(uuid).connect() : printer(uuid).disconnect())
        failure.value = null
    } catch (error) {
        if (error instanceof RequestFailed && error.status !== 401) {
            failure.value = error.message
        }
    }
}

let subscription: Subscription | null = null

onMounted(async () => {
    // Subscribe before listing: the other order leaves a gap where an event is lost, and the row
    // stays stale until that printer next speaks - which for an idle machine could be never.
    // A reconnect re-lists: its snapshot cannot carry a MachineLeftFarm missed while disconnected.
    subscription = watchFarm(onMessage, () => void refresh(true))
    await refresh()
    loading.value = false
})

onUnmounted(() => {
    subscription?.close()
    subscription = null
})
</script>

<template>
  <div>
    <!-- One line, not a heading block: the page title, the census, and the one primary action. -->
    <div class="page-head">
      <h3>Farm</h3>
      <span v-if="anyMachines" class="summary">
        {{ census.total }} machines · <span class="t-ok">{{ census.usable }} usable</span>
        · {{ census.printing }} printing
        <template v-if="census.failed"> · <span class="t-err">{{ census.failed }} error</span></template>
        · {{ census.offline }} offline
      </span>
      <div class="tools">
        <a v-if="mayAdminister" class="btn btn-sm btn-primary" href="/printers/add.html">Add a printer</a>
      </div>
    </div>

    <div v-if="failure" class="alert alert-warning" role="alert">{{ failure }}</div>

    <div v-if="loading" class="text-muted">Loading the farm…</div>

    <div v-else-if="!anyMachines" class="card">
      <div class="card-body">
        <h4 class="card-title">No printers yet</h4>
        <p class="card-subtitle">
          <span v-if="mayAdminister">Add one to start watching it.</span>
          <span v-else>An administrator has not registered any machines.</span>
        </p>
      </div>
    </div>

    <!-- Tiles in an auto-fill grid (#190): about 120px each, seven across at 1920px, so a farm
         fits one window. -->
    <div v-else class="tiles">
      <div v-for="row in ordered" :key="row.uuid" class="card tile">
        <div class="card-header">
          <span class="dot" :class="toneOf(row)"></span>
          <a :href="`/printers/${row.uuid}`">{{ row.name }}</a>
          <span class="badges">
            <!-- A badge rather than a second progress bar - the printer's own page has the full one. -->
            <span v-if="progressOf(row) !== null" class="badge bg-primary"
                  title="Printing from the card. Open the printer for the full progress.">
              <span class="num">{{ progressOf(row) }}%</span>
            </span>
            <ConnectionBadge :state="row.state" :attempt="row.attempt" :reason="row.reason"/>
          </span>
        </div>

        <div class="card-body">
          <div class="readouts">
            <div class="readout">
              <span class="lbl"><span class="marker t-hotend"></span>Nozzle</span>
              <span v-if="row.hotend !== null" class="value">{{ row.hotend.toFixed(1) }}<span class="unit">°C</span></span>
              <span v-else class="value text-muted">—</span>
            </div>
            <div class="readout text-end">
              <span class="lbl"><span class="marker t-bed"></span>Bed</span>
              <span v-if="row.bed !== null" class="value">{{ row.bed.toFixed(1) }}<span class="unit">°C</span></span>
              <span v-else class="value text-muted">—</span>
            </div>
          </div>

          <div class="foot">
            <span class="host">{{ row.host }}<template v-if="row.port">:{{ row.port }}</template></span>
            <span v-if="mayControl" class="actions">
              <button type="button" class="btn btn-sm btn-primary" :disabled="isUsable(row.state)"
                      @click="act(row.uuid, 'connect')">Connect
              </button>
              <button type="button" class="btn btn-sm btn-outline-danger" :disabled="row.state === 'OFFLINE'"
                      @click="act(row.uuid, 'disconnect')">Disconnect
              </button>
              <template v-if="mayAdminister">
                <a class="btn btn-sm" :href="`/printers/${row.uuid}/edit.html`">Edit</a>
                <button type="button" class="btn btn-sm btn-outline-danger"
                        @click="remove(row)">Remove</button>
              </template>
            </span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
