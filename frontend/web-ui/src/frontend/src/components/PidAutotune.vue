<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import {HOTEND_PRESETS} from './TemperatureControl.vue'
import {printer, RequestFailed, watchPrinter, type Subscription} from '../api/client'
import type {
    ConnectionState,
    ConnectionStateChanged,
    EventMessage,
    FarmRole,
    HeaterReading,
    PidTuneFailed,
    PidTuneFinished,
    PidTuneResult,
    TemperatureRs,
} from '../api/types'
import {isTemperature, isUsable} from '../api/types'
import {useSessionScope} from '../session'

/**
 * PID autotune for the hotend: run `M303`, watch it, and then - separately - write the constants it
 * measured into the machine.
 *
 * This is the path `SettingsTab.vue` defers to. That tab shows `M301` read-only because editing a
 * thermal loop by text box is how a heater runs away; the loop is measured by a cycle, not typed, and
 * this is that cycle. Measured against MarlinSim `Marlin bugfix-2.1.x (Nov 18 2026 11:55:10)` on
 * 2026-11-30 - the captures are in `PidAutotuneProbe`'s class javadoc and in issue #178.
 *
 * **Hotend only, permanently** (issue #180 holds the rest). `M303 E-1` answers `PID Autotune failed!
 * Bad heater id` and `M304` answers `echo:Unknown command`, so this build has no bed PID at all -
 * there is no heater selector here and no disabled bed option, because an option that can only be
 * refused is worse than its absence. The `heater: 0` on the wire is the only value there is.
 *
 * **There is no Cancel button, and that is a measurement rather than an omission.** `M108` was written
 * 29 s into a live 10-cycle run and the run went on to 10/10 and finished normally; `M104 S0` was
 * written into two live runs and neither aborted. Both were merely *queued* - a run blocks the command
 * queue, and the three `ok`s (the autotune's, the `M105`'s, the `M108`'s) arrived within 5 ms of each
 * other at the end, in order, nothing lost. So **the only real abort is the emergency stop** -
 * `client.ts`'s `printer(uuid).emergencyStop()`, Marlin's `M112` written out of band past the send
 * window - which halts the whole machine and needs a reconnect. The warning says that before a run
 * starts rather than offering a button that would lie.
 *
 * The same measurement is why everything here is disabled while a run is open: a second `M303`, or any
 * other control, would sit in the queue and run afterwards against a machine nobody is watching.
 *
 * **A run becomes "running" when the POST resolves, not when `PidTuneStarted` arrives.** Deliberate:
 * the start line is not sent for every run - a refusal that never entered the routine (`Bad heater id`
 * in 4 ms, `S500` in 6 ms) answers `PidTuneFailed` with no `PidTuneStarted` before it - so waiting for
 * it would leave Start live across a window in which a second press queues a second autotune. The POST
 * resolving means accepted-and-queued, which is the earliest honest moment; `PidTuneStarted` then
 * confirms the routine was entered and `PidTuneFailed` resolves the other case.
 *
 * **A run this page did not start is still shown.** The stream belongs to the machine and not to this
 * panel, so an `M303` from another tab - or typed into the Terminal tab, which is how the events above
 * were measured - arrives here too, and it must: Start has to stay off while the machine is busy
 * whoever made it busy. What is not guessed is that run's figures. The target and cycle count on
 * screen are the ones this page sent or nothing at all, so a foreign run shows a cycle count with no
 * denominator and says where it came from, rather than captioning somebody else's run with numbers
 * typed here.
 *
 * **Progress is live and the `ok` is last**, so a readout is possible from the wire alone: the
 * firmware writes a heater-state line roughly every 2 s throughout (` T:209.37 /0.00 B:25.00 /0.00
 * @:0 B@:0`, decoding to `BareTemperatureRs` exactly as an `M155` report does) and one `bias:` line
 * per cycle. Two consequences for what is drawn:
 *
 * - **The current temperature only.** The target reads `/0.00` for the whole run - an autotune drives
 *   the heater without setting one - so "current of target" has nothing to show and there is no
 *   progress bar against a temperature.
 * - **Cycles are counted, not read.** `PidTuneCycle.cycle`/`of` carry `1/3` and `2/3` and then
 *   **null** on the final cycle, which carries `Ku:`/`Tu:` instead - the numbering is missing exactly
 *   where a progress readout most needs it. The denominator is what this page asked for, captured when
 *   the run started so a later edit to the input cannot retitle a run in flight.
 *
 * Both halves of that are measured from a browser's own stream and not only from the probe's socket:
 * a `M303 E0 C3 S200` driven through this farm's own `/api-printer/{id}` produced one
 * `PidTuneStarted`, three `PidTuneCycle`, one `PidTuneResult` (`kp 32.68 ki 10.48 kd 25.49`), one
 * `PidTuneFinished` and **53 `BareTemperatureRs`** - the hotend climbing 114 C to the 209.37 C
 * overshoot and settling on 200 - every one of them reading `"target":0.00`. So the readout has live
 * readings and no target to show them against. A run with no readings at all would show a cycle count
 * and no temperature rather than break.
 *
 * **Apply is separate because the firmware stores nothing by itself** - `M503`'s
 * `M301 P22.20 I1.08 D114.00` was byte-identical before and after a *completed* run, and the
 * completion notice says to copy the numbers out by hand. So a result is a measurement until an
 * operator decides to keep it, which is the whole point of the feature. `M303 … U1` ("use the
 * result") was never sent and is UNMEASURED; if it works it would remove this step, not merely
 * shorten it.
 *
 * **"Apply & Save" is literal, and measured through the endpoint rather than assumed of it.** One
 * POST to `/pid/apply` carries both halves: `M503` read `M301 P46.30 I15.23 D35.19`, a POST of the
 * run's own `{44.56, 14.28, 34.75}` was answered `//action:notification Settings Stored`, and the
 * next `M503` read `M301 P44.56 I14.28 D34.75`. So this is not the live-memory-only write that the
 * Settings tab's setters are, and nothing here has to send an `M500` of its own behind it.
 *
 * **Apply disables again once used.** A stale result must not be re-appliable: the constants belong
 * to the thermal state they were measured in, and a second press after somebody changed a fan duct or
 * a nozzle would write a number nothing measured. What was written stays on screen - "already
 * applied" is a different sentence from "no result yet" on purpose, since both would otherwise read as
 * a dead button.
 *
 * **A result is discarded across a reconnect** (`useSessionScope`, `src/session.ts`), along with a run
 * in progress. This is the `LevelBedCorners` case rather than the `SettingsTab` one, so there is no
 * `PreviousSession` badge: a result is not the last true thing the machine said about itself, it is a
 * measurement of a thermal loop that may have been power-cycled or reflashed - what comes back on the
 * same address may be a different firmware, and applying yesterday's constants to it is writing a
 * guess. A run in flight is worse: its answer was addressed to a session that is over. The operator's
 * target and cycle count *are* kept; those are their intent, not the machine's state.
 *
 * **Timings are the simulator's.** 3 cycles took 58,839 ms and 10 cycles 95,740 ms, not proportional:
 * the first cycle costs ~40 s (a 209 C overshoot decaying back past 200 C at ~0.3 C/s) and each later
 * one ~6 s, which is what `Tu: 6.08` says. Real hardware is minutes per cycle, so nothing here is
 * bounded by a timer - a run that never answers is ended by the link failing, not by this page
 * guessing a duration.
 */

const props = withDefaults(defineProps<{
    uuid: string
    role?: FarmRole
}>(), {role: 'VIEWER'})

// 200 °C rather than PLA's 210: every run that completed in the capture used `S200` (from 175.56,
// 190.00 and 218.33 C), and no other target has ever finished on this wire. The presets are offered
// beside it because the material is what an operator thinks in.
const DEFAULT_TARGET = 200

// Marlin's own default, exposed rather than hardcoded. The one measured C5 run failed as a `timeout`
// from exactly 190.00 C, which is a guard on the starting temperature and not on the cycle count -
// C3 and C10 both completed - so the default stands, and typing another number is one keystroke.
const DEFAULT_CYCLES = 5

const MAX_TARGET = 350

// Below 3 a run reports no constants at all: the first `Kp:` line arrives on cycle 3 (a C10 run
// emitted eight, for cycles 3..10). The ceiling is this page's own - ~6 s per cycle after the first
// on the simulator, minutes on hardware - and not a firmware limit.
const MIN_CYCLES = 3
const MAX_CYCLES = 20

const mayControl = computed(() => props.role === 'OPERATOR' || props.role === 'ADMIN')

const api = printer(props.uuid)

const state = ref<ConnectionState>('OFFLINE')
const live = computed(() => isUsable(state.value))
const controlsEnabled = computed(() => mayControl.value && live.value)

const failure = ref<string | null>(null)

// ---------------------------------------------------------------- the operator's figures

// What was typed, sanitised into the computed below it - a cleared number input hands back an empty
// string rather than a number (the `indent` pattern in LevelBedCorners.vue).
const targetTyped = ref(DEFAULT_TARGET)
const cyclesTyped = ref(DEFAULT_CYCLES)

const target = computed(() => {
    const wanted = Number.isFinite(targetTyped.value) ? targetTyped.value : DEFAULT_TARGET
    return Math.min(Math.max(Math.round(wanted), 1), MAX_TARGET)
})

const cycles = computed(() => {
    const wanted = Number.isFinite(cyclesTyped.value) ? cyclesTyped.value : DEFAULT_CYCLES
    return Math.min(Math.max(Math.round(wanted), MIN_CYCLES), MAX_CYCLES)
})

const clamped = computed(() =>
    target.value !== targetTyped.value || cycles.value !== cyclesTyped.value)

// ---------------------------------------------------------------- the run

type Phase = 'idle' | 'running' | 'finished' | 'failed'

const phase = ref<Phase>('idle')
const starting = ref(false)

// What *this* page asked for, captured when it asked - the inputs cannot supply it later, since they
// unlock again once a run ends. Null means the run on screen was not started here (another tab, or
// the Terminal tab typing an M303), in which case its target and cycle count are genuinely unknown
// and are not guessed from this page's own inputs.
const run = ref<{ target: number; cycles: number } | null>(null)
const cyclesDone = ref(0)

// The latest constants: a provisional estimate while running, the measured answer once finished.
const result = ref<PidTuneResult | null>(null)
// What `applyPidConstants` actually wrote, which is what disables Apply until a fresh run.
const applied = ref<PidTuneResult | null>(null)
const applying = ref(false)

const finishedMessage = ref<string | null>(null)
const failedReason = ref<string | null>(null)

const unknown: HeaterReading = {current: 0, target: null, power: null}
const hotend = ref<HeaterReading>(unknown)
const reported = ref(false)

const startEnabled = computed(() =>
    controlsEnabled.value && phase.value !== 'running' && !starting.value)

const startLabel = computed(() => {
    if (phase.value === 'running') {
        return 'Running…'
    }
    return starting.value ? 'Starting…' : 'Start autotune'
})

const applyEnabled = computed(() =>
    controlsEnabled.value && phase.value === 'finished'
    && result.value !== null && applied.value === null && !applying.value)

// Only the callback is taken: nothing here survives a session boundary to wear a `PreviousSession`
// badge - see the class doc.
const {observe} = useSessionScope(props.uuid, () => {
    reset()
    hotend.value = unknown
    reported.value = false
})

function reset() {
    phase.value = 'idle'
    starting.value = false
    run.value = null
    cyclesDone.value = 0
    result.value = null
    applied.value = null
    applying.value = false
    finishedMessage.value = null
    failedReason.value = null
}

function onMessage(message: EventMessage) {
    if (message.id !== props.uuid) {
        return
    }
    observe(message)
    // Two type strings for one reading, and a run's own heater-state lines arrive as the unsolicited
    // one - match the family by helper, never by name.
    if (isTemperature(message.type)) {
        hotend.value = (message.event as TemperatureRs).hotend ?? unknown
        reported.value = true
        return
    }
    switch (message.type) {
        case 'ConnectionStateChanged':
            state.value = (message.event as ConnectionStateChanged).to
            // A halt or a lost link arrives here, and a run's answer will now never come. Said as
            // this host's conclusion rather than as a firmware failure, since the firmware said
            // nothing: `failedReason` holds verbatim words only.
            if (!live.value && phase.value === 'running') {
                reset()
                failure.value = 'The link to this machine stopped being usable part-way through the'
                    + ' run, so its result will never arrive. Start again once it is back.'
            }
            break

        case 'PidTuneStarted':
            // A run nobody on this page asked for - the stream is the machine's, not this panel's,
            // and an M303 from another tab or the Terminal arrives here too. Reflect it (the machine
            // really is busy and Start really must stay off) but claim nothing about its figures.
            if (phase.value !== 'running' && !starting.value) {
                reset()
            }
            phase.value = 'running'
            starting.value = false
            break

        case 'PidTuneCycle':
            cyclesDone.value += 1
            break

        case 'PidTuneResult':
            result.value = message.event as PidTuneResult
            break

        case 'PidTuneFinished':
            phase.value = 'finished'
            starting.value = false
            finishedMessage.value = (message.event as PidTuneFinished).message
            break

        case 'PidTuneFailed':
            phase.value = 'failed'
            starting.value = false
            failedReason.value = (message.event as PidTuneFailed).reason
            // A failed run leaves nothing applicable, including whatever a part-finished one reported.
            result.value = null
            break

        default:
            break
    }
}

// ---------------------------------------------------------------- commands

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

function start() {
    reset()
    starting.value = true
    run.value = {target: target.value, cycles: cycles.value}
    void guarded(async () => {
        try {
            await api.startPidAutotune({heater: 0, target: target.value, cycles: cycles.value})
            // Accepted and queued is the earliest honest moment to stop offering Start - see the
            // class doc for why PidTuneStarted is not waited for.
            phase.value = 'running'
        } finally {
            starting.value = false
        }
    })
}

function applyResult() {
    const measured = result.value
    if (measured === null) {
        return
    }
    applying.value = true
    void guarded(async () => {
        try {
            await api.applyPidConstants(measured)
            applied.value = measured
        } finally {
            applying.value = false
        }
    })
}

let subscription: Subscription | null = null

onMounted(async () => {
    subscription = watchPrinter(props.uuid, onMessage)
    // The stream announces transitions; this asks where the machine is now, which is the only way to
    // learn the state of one that has been quietly idle since before this row was expanded.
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

    <p class="text-muted">
      Measures the hotend's heating loop (<code>M303</code>) and reports the Kp, Ki and Kd it arrives
      at. Nothing is changed until you apply the result. The bed cannot be autotuned on this
      firmware, so this is the nozzle only.
    </p>

    <div v-if="!live" class="alert alert-secondary py-2" role="alert">
      <span v-if="state === 'ONLINE'">
        A socket is open, but the firmware has not acknowledged anything yet - the controls stay off
        until it does.
      </span>
      <span v-else-if="state === 'CONNECTING'">Connecting…</span>
      <span v-else>This machine is not connected, so nothing can be tuned.</span>
    </div>

    <!-- Shown whatever the phase: it is the warning before a run, and the answer during one. -->
    <div class="alert alert-warning py-2" role="alert">
      <strong>A run cannot be stopped once it has started.</strong>
      The firmware takes no interruption - a <code>M108</code> or a <code>M104 S0</code> sent during a
      run is queued and acted on afterwards, not obeyed - so the only way out is the
      <strong>emergency stop</strong>, which halts the whole machine and needs a reconnect. The
      machine will also not answer anything else until the run ends.
    </div>

    <!-- The figures. -->
    <div class="row g-3 align-items-end">
      <div class="col-auto">
        <label for="pid-target" class="form-label mb-1">Target temperature (°C)</label>
        <input id="pid-target" v-model.number="targetTyped" type="number" min="1" :max="MAX_TARGET"
               step="5" class="form-control form-control-sm"
               :disabled="!mayControl || phase === 'running'"/>
      </div>
      <div class="col-auto">
        <div class="btn-group btn-group-sm">
          <button v-for="preset in HOTEND_PRESETS" :key="preset.label" type="button"
                  class="btn btn-outline-danger"
                  :disabled="!mayControl || phase === 'running'"
                  @click="targetTyped = preset.value">
            {{ preset.label }} {{ preset.value }}°
          </button>
        </div>
      </div>
      <div class="col-auto">
        <label for="pid-cycles" class="form-label mb-1">Cycles</label>
        <input id="pid-cycles" v-model.number="cyclesTyped" type="number" :min="MIN_CYCLES"
               :max="MAX_CYCLES" step="1" class="form-control form-control-sm"
               :disabled="!mayControl || phase === 'running'"/>
      </div>
      <div v-if="mayControl" class="col-auto">
        <button type="button" class="btn btn-sm btn-primary text-white"
                :disabled="!startEnabled" @click="start()">
          {{ startLabel }}
        </button>
      </div>
      <div class="col-12">
        <p class="text-muted small mb-0">
          Tune at the temperature you print at. More cycles means a longer run - on the simulator
          3 cycles took 59 s and 10 took 96 s, and <strong>real hardware is minutes per cycle</strong>,
          so those figures size the shape of it and not your machine. Fewer than {{ MIN_CYCLES }}
          cycles report no constants at all.
        </p>
        <p v-if="clamped" class="text-warning small mb-0">
          Using {{ target }} °C and {{ cycles }} cycles - a figure outside what this control accepts
          was brought back inside it.
        </p>
        <p v-if="!mayControl" class="text-muted small mb-0">
          Read-only for your role: the run and the result are visible, starting one is not.
        </p>
      </div>
    </div>

    <!-- Live progress. -->
    <div v-if="phase === 'running'" class="mt-3 pt-3 border-top">
      <div class="d-flex align-items-center gap-3 flex-wrap mb-2">
        <h5 v-if="run" class="mb-0">Autotuning at {{ run.target }} °C</h5>
        <h5 v-else class="mb-0">An autotune is running on this machine</h5>
        <span class="badge bg-primary">
          {{ cyclesDone }}<span v-if="run"> of {{ run.cycles }}</span> cycles
        </span>
        <!-- The current reading alone: an autotune drives the heater without setting a target. -->
        <span v-if="reported" class="text-muted">
          Nozzle now <strong>{{ hotend.current.toFixed(1) }} °C</strong>
        </span>
        <span v-else class="text-muted">No reading yet.</span>
      </div>
      <p v-if="!run" class="text-muted small mb-2">
        It was not started from this panel - another tab, or a typed <code>M303</code> in the Terminal
        - so its target and cycle count are not known here. The machine will not answer anything else
        until it ends.
      </p>
      <p v-if="result" class="mb-0">
        <span class="badge bg-secondary me-2">provisional</span>
        Kp {{ result.kp }}, Ki {{ result.ki }}, Kd {{ result.kd }} — the latest cycle's working
        figures, not the answer. They converge as the run goes on, and nothing can be applied until
        it finishes.
      </p>
      <p v-else class="text-muted mb-0">
        Heating, then one cycle at a time. The first constants appear on cycle {{ MIN_CYCLES }}.
      </p>
    </div>

    <!-- The measured answer, and the one thing that writes it to the machine. -->
    <div v-else-if="phase === 'finished'" class="mt-3 pt-3 border-top">
      <h5 class="mb-1">Measured constants</h5>
      <p class="text-muted small mb-2">
        From {{ cyclesDone }} cycle(s)<span v-if="run"> at {{ run.target }} °C</span>.
        <span v-if="finishedMessage">The firmware said: <em>{{ finishedMessage }}</em></span>
      </p>

      <div v-if="result" class="d-flex align-items-center gap-4 flex-wrap mb-3">
        <div>
          <span class="text-muted">Kp</span>
          <strong class="ms-1 fs-5">{{ result.kp }}</strong>
        </div>
        <div>
          <span class="text-muted">Ki</span>
          <strong class="ms-1 fs-5">{{ result.ki }}</strong>
        </div>
        <div>
          <span class="text-muted">Kd</span>
          <strong class="ms-1 fs-5">{{ result.kd }}</strong>
        </div>
        <button v-if="mayControl" type="button" class="btn btn-sm btn-warning"
                :disabled="!applyEnabled" @click="applyResult()">
          {{ applying ? 'Applying…' : 'Apply & Save' }}
        </button>
      </div>
      <p v-else class="text-muted">
        The run finished without reporting constants, so there is nothing to apply.
      </p>

      <!-- Said in words, not by a greyed button: "already applied" and "no result yet" are different. -->
      <div v-if="applied" class="alert alert-success py-2 mb-0" role="alert">
        Written to the machine and saved: <code>Kp {{ applied.kp }} Ki {{ applied.ki }}
        Kd {{ applied.kd }}</code>. Run another autotune to apply a new measurement - the same result
        cannot be written twice, since it describes the machine as it was when it was measured.
      </div>
      <p v-else-if="result" class="text-muted small mb-0">
        An autotune changes nothing by itself; the machine still holds its old constants until you
        apply these.
      </p>
    </div>

    <!-- The firmware's own words, verbatim. -->
    <div v-else-if="phase === 'failed'" class="mt-3 pt-3 border-top">
      <div class="alert alert-danger py-2 mb-2" role="alert">
        The machine refused the autotune: <strong>{{ failedReason }}</strong>
      </div>
      <p v-if="failedReason && failedReason.toLowerCase().includes('temperature too high')"
         class="text-muted mb-0">
        That is about the nozzle's temperature <em>right now</em>, not the one you asked for: the same
        200 °C request was refused at 230 °C and ran at 218 °C, and a 20 °C request was refused
        outright at 200 °C. Let the hotend cool and try again.
      </p>
      <p v-else class="text-muted mb-0">
        Nothing was changed. Those are the firmware's own words, passed through unaltered.
      </p>
    </div>
  </div>
</template>
