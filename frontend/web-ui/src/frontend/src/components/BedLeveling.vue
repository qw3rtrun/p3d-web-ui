<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import MeshHeatmap from './MeshHeatmap.vue'
import TemperatureControl, {BED_PRESETS, HOTEND_PRESETS} from './TemperatureControl.vue'
import {printer, RequestFailed, watchPrinter, type Subscription} from '../api/client'
import type {
    BedMeshReport,
    ConnectionState,
    ConnectionStateChanged,
    EventMessage,
    FarmRole,
    HeaterReading,
    TemperatureRs,
} from '../api/types'
import {isTemperature, isUsable} from '../api/types'
import {useSessionScope} from '../session'

/**
 * Automatic bed leveling with a probe (a BLTouch, a 3DTouch, anything Marlin calls `HAS_BED_PROBE`):
 * preheat, home, run `G29`, and optionally save the mesh with `M500`.
 *
 * **Offered only on a machine that reported `Cap:Z_PROBE` and `Cap:AUTOLEVEL`** - the row in
 * `CalibrationTab` is gated on `data-auto-leveling`, rendered from `MachineProfile.hasAutoBedLeveling()`,
 * and the aggregate refuses a `G29` without them whatever the page shows. No `Cap:` line names a
 * BLTouch specifically; a probe is a probe.
 *
 * **UNMEASURED end to end.** MarlinSim answers `G29` with `echo:Unknown command`, so nothing here has
 * watched a real pass on this farm's wire. What the panel assumes is Marlin's documented behaviour:
 *
 * - **The `G29` is bare**, so the grid and probe points are the machine's own `Configuration.h` - see
 *   `LevelBed.java` for why no word is sent.
 * - **Progress is the connection going `BUSY` and back.** A pass holds the command queue for as long
 *   as the probe takes and Marlin answers `echo:busy: processing` every couple of seconds meanwhile,
 *   which the aggregate turns into `BUSY`. It leaves `BUSY` only once the notices have been quiet for
 *   `ConnectionLifecycle.DEFAULT_BUSY_TIMEOUT` (10 s) and another reply arrives, so "done" lands that
 *   long after the pass's own `ok` and the duration shown is an upper bound. The stream says
 *   nothing about which command a state answers, so - exactly as `LevelBedCorners` attributes a
 *   `PositionRs` to its own `G28` - this is a heuristic, bounded by the pass being the only thing in
 *   the queue. A machine that never goes `BUSY` within `NO_START_MS` is reported rather than left
 *   "Probing…": the POST answers 200 even when the aggregate refuses (busy, printing, autotuning),
 *   and a refusal is otherwise invisible here.
 * - **There is no cancel**, as with an autotune: the pass runs to its `ok`. The emergency stop
 *   (`M112`) is the only way out and it halts the whole machine.
 * - **A failed probe halts the firmware** (`Error:Probing Failed`, then `!!`), which faults the
 *   connection; that arrives as a `ConnectionStateChanged` out of the usable states, and ends the pass
 *   here as failed.
 * - **The mesh is drawn from `BedMeshReport`**, which the server folds from the grid Marlin prints
 *   at the end of a bilinear pass and for `M420 V1` (Read the mesh). The server keeps the last one,
 *   so a panel opened after the pass is handed it on subscribe. A UBL build prints a different
 *   report, which is not read - its mesh stays in the Terminal tab, raw.
 *
 * **Homing is the corners wizard's rule, for the corners wizard's reason** - see `LevelBedCorners`:
 * `M114` answers a position whether or not the machine is homed, so `homed` is this host's belief
 * from the `PositionRs` that `G28` sends before its `ok`. Marlin's probing `G29` also refuses an
 * unhomed machine itself (`homing_needed_error()`), so the gate here is a courtesy in front of the
 * firmware's own rather than the only one.
 *
 * Across a reconnect `homed` and a pass in flight are discarded with no `PreviousSession` badge, as
 * in `LevelBedCorners`: a power cycle loses the home and the mesh in RAM alike.
 */

const props = withDefaults(defineProps<{
    uuid: string
    role?: FarmRole
    // `data-eeprom`, as a string; only decides whether Save is offered.
    eeprom?: string
}>(), {role: 'VIEWER', eeprom: 'false'})

// Measured for G28 at 6778 ms on the simulator (see LevelBedCorners); a silent machine is reported.
const HOMING_MS = 60_000
// Marlin's DEFAULT_KEEPALIVE_INTERVAL is 2 s; five of them with no `busy:` is a pass that never began.
const NO_START_MS = 10_000

const mayControl = computed(() => props.role === 'OPERATOR' || props.role === 'ADMIN')
const canSave = computed(() => props.eeprom === 'true')

const api = printer(props.uuid)

const state = ref<ConnectionState>('OFFLINE')
const live = computed(() => isUsable(state.value))
const controlsEnabled = computed(() => mayControl.value && live.value)

const failure = ref<string | null>(null)
const notice = ref<string | null>(null)

const unknown: HeaterReading = {current: 0, target: null, power: null}
const hotend = ref<HeaterReading>(unknown)
const bedHeater = ref<HeaterReading>(unknown)

const homing = ref(false)
const homed = ref(false)

// A pass this page started: `probing` from the POST until the machine is IDLE again after BUSY.
const probing = ref(false)
const startedBusy = ref(false)
const startedAt = ref<number | null>(null)
const finished = ref<{ seconds: number } | null>(null)
const saved = ref(false)
const mesh = ref<BedMeshReport | null>(null)
const reading = ref(false)

const probeEnabled = computed(() =>
    controlsEnabled.value && homed.value && !homing.value && !probing.value)

const {observe} = useSessionScope(props.uuid, () => {
    homed.value = false
    homing.value = false
    probing.value = false
    startedBusy.value = false
    finished.value = null
    saved.value = false
    mesh.value = null
    reading.value = false
    hotend.value = unknown
    bedHeater.value = unknown
})

function onMessage(message: EventMessage) {
    if (message.id !== props.uuid) {
        return
    }
    observe(message)
    if (isTemperature(message.type)) {
        const event = message.event as TemperatureRs
        hotend.value = event.hotend ?? unknown
        bedHeater.value = event.bed ?? unknown
        return
    }
    switch (message.type) {
        case 'ConnectionStateChanged':
            state.value = (message.event as ConnectionStateChanged).to
            if (!live.value) {
                // A halt (a probe that failed to trigger) or a lost link: not homed, not probed.
                if (probing.value) {
                    failure.value = 'The connection stopped during the pass - a probe that fails to '
                        + 'trigger halts the firmware. Nothing was measured; reconnect and home again.'
                }
                homed.value = false
                homing.value = false
                probing.value = false
                break
            }
            if (probing.value && state.value === 'BUSY') {
                startedBusy.value = true
            } else if (probing.value && startedBusy.value && state.value === 'IDLE') {
                probing.value = false
                finished.value = {seconds: Math.round((Date.now() - (startedAt.value ?? Date.now())) / 1000)}
            }
            break

        case 'BedMeshReport':
            mesh.value = message.event as BedMeshReport
            reading.value = false
            break

        case 'PositionRs':
            // The homed heuristic, and its limits, are LevelBedCorners' - see its class doc.
            if (homing.value) {
                homing.value = false
                homed.value = true
            }
            break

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

const preheatNozzle = (temp: number) => guarded(() => api.setHotendTarget(0, temp))
const preheatBed = (temp: number) => guarded(() => api.setBedTarget(temp))

function home() {
    homing.value = true
    homed.value = false
    void guarded(async () => {
        try {
            await api.home({})
        } catch (error) {
            homing.value = false
            throw error
        }
        window.setTimeout(() => {
            if (homing.value) {
                homing.value = false
                failure.value = 'The machine did not report a position, so it is not known to be homed.'
            }
        }, HOMING_MS)
    })
}

function probe() {
    probing.value = true
    startedBusy.value = false
    startedAt.value = Date.now()
    finished.value = null
    saved.value = false
    notice.value = null
    void guarded(async () => {
        try {
            await api.levelBed()
        } catch (error) {
            probing.value = false
            throw error
        }
        window.setTimeout(() => {
            if (probing.value && !startedBusy.value) {
                probing.value = false
                notice.value = 'The machine never reported being busy, so no pass is known to have '
                    + 'run. The server refuses one while the machine is printing, autotuning or '
                    + 'already busy - the Terminal tab shows what it answered.'
            }
        }, NO_START_MS)
    })
}

// No timeout: a build that answers M420 V1 with nothing readable just leaves the button usable again.
function readMesh() {
    reading.value = true
    void guarded(async () => {
        try {
            await api.readBedMesh()
        } finally {
            reading.value = false
        }
    })
}

function save() {
    void guarded(async () => {
        await api.storeSettings()
        saved.value = true
    })
}

let subscription: Subscription | null = null

onMounted(async () => {
    subscription = watchPrinter(props.uuid, onMessage)
    await guarded(async () => {
        state.value = (await api.connection()).state
    })
})

onUnmounted(() => {
    subscription?.close()
    subscription = null
})
</script>

<template>
  <div>
    <div v-if="failure" class="alert alert-warning py-2" role="alert">{{ failure }}</div>
    <div v-if="notice" class="alert alert-info py-2" role="status">{{ notice }}</div>

    <p class="text-muted">
      The probe touches the bed at the grid points set in the firmware and builds a mesh the machine
      compensates with while it prints. Level the corners by hand first if the bed is far out: a
      mesh corrects small deviations, not a tilted bed.
    </p>

    <!-- 1. Preheat - the bed expands as it heats, so a mesh taken cold is off at printing temperature. -->
    <div class="mb-3">
      <h6 class="mb-1">Preheat</h6>
      <p class="text-muted small mb-0">
        Probe at the bed temperature you print at. Keep the nozzle below oozing temperature, or a
        string of filament under it skews the measurements. Setting a target does not wait for it.
      </p>
      <TemperatureControl
          name="Nozzle"
          :current="hotend.current"
          :target="hotend.target"
          :power="hotend.power"
          :presets="HOTEND_PRESETS"
          :max="350"
          :can-control="controlsEnabled && !probing"
          @change="preheatNozzle"
      />
      <TemperatureControl
          name="Bed"
          :current="bedHeater.current"
          :target="bedHeater.target"
          :power="bedHeater.power"
          :presets="BED_PRESETS"
          :max="120"
          :can-control="controlsEnabled && !probing"
          @change="preheatBed"
      />
    </div>

    <!-- 2. Home -->
    <div class="d-flex align-items-center gap-3 flex-wrap mb-3 pt-3 border-top">
      <button type="button" class="btn btn-sm btn-primary text-white"
              :disabled="!controlsEnabled || homing || probing" @click="home()">
        {{ homing ? 'Homing…' : 'Home all axes' }}
      </button>
      <span v-if="homing" class="text-muted">Homing takes a few seconds.</span>
      <span v-else-if="homed" class="badge bg-success"
            title="The firmware reports no homed flag, so this is tracked by this host since the last G28.">homed</span>
      <span v-else class="text-muted">Home first: the firmware refuses to probe an unhomed machine.</span>
    </div>

    <!-- 3. Probe -->
    <div class="mb-3 pt-3 border-top">
      <div class="d-flex align-items-center gap-3 flex-wrap mb-2">
        <button type="button" class="btn btn-sm btn-primary text-white"
                :disabled="!probeEnabled" @click="probe()">
          {{ probing ? 'Probing…' : 'Probe the bed (G29)' }}
        </button>
        <span v-if="probing" class="text-muted">
          {{ startedBusy ? 'The machine is probing.' : 'Waiting for the machine to start…' }}
        </span>
        <span v-else-if="finished" class="badge bg-success">
          done, in under {{ finished.seconds }} s
        </span>
      </div>
      <p class="text-muted small mb-0">
        A pass takes from under a minute to several, depending on the grid, and it cannot be
        cancelled - only the emergency stop halts it, and that halts the whole machine.
      </p>
    </div>

    <!-- 4. The mesh -->
    <div class="mb-3 pt-3 border-top">
      <div class="d-flex align-items-center gap-3 flex-wrap mb-2">
        <h6 class="mb-0">Mesh</h6>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!controlsEnabled || probing || reading" @click="readMesh()"
                title="M420 V1 - print the mesh the firmware holds, measured now or loaded from EEPROM">
          Read the mesh
        </button>
      </div>
      <MeshHeatmap v-if="mesh" :rows="mesh.rows"/>
      <p v-else class="text-muted small mb-0">
        No mesh yet. Probe the bed, or read the one the machine already holds.
      </p>
    </div>

    <!-- 5. Save -->
    <div v-if="canSave && mayControl" class="pt-3 border-top">
      <div class="d-flex align-items-center gap-3 flex-wrap mb-2">
        <button type="button" class="btn btn-sm btn-outline-primary"
                :disabled="!controlsEnabled || !finished || probing || saved" @click="save()">
          Save the mesh (M500)
        </button>
        <span v-if="saved" class="badge bg-success">saved</span>
      </div>
      <p class="text-muted small mb-0">
        The mesh is in the machine's memory only until it is saved, and saving stores every other
        live setting with it. A print uses a saved mesh when its start G-code enables leveling after
        homing (<code>M420 S1</code> after <code>G28</code>).
      </p>
    </div>
  </div>
</template>
