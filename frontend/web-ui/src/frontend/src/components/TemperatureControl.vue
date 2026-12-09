<script lang="ts">
/**
 * The shape of a preset button, and the material presets themselves.
 *
 * A plain `<script>` rather than `<script setup>`, which may not carry a value export.
 *
 * The presets are shared because two surfaces need the same numbers: the monitor page's overview and
 * `LevelBedCorners`, which preheats before levelling - screws set on cold metal are wrong once the
 * bed and nozzle expand, so the temperature to level at *is* the printing temperature for the
 * material, which is what these are.
 */

export interface Preset {
    label: string
    value: number
}

export const HOTEND_PRESETS: Preset[] = [
    {label: 'PLA', value: 210},
    {label: 'PETG', value: 230},
    {label: 'ABS', value: 250},
]

export const BED_PRESETS: Preset[] = [
    {label: 'PLA', value: 60},
    {label: 'PETG', value: 75},
    {label: 'ABS', value: 80},
]
</script>

<script setup lang="ts">
import {computed, ref, watch} from 'vue'

/**
 * One heater: what it reads, what it is aiming at, and the controls to change that.
 *
 * Ported from the POC's `temperature-control.js`, since deleted, fixing two of its bugs: the target
 * input no longer fights the machine, since it is adopted from an incoming reading only while the
 * operator is not touching it (see `editing`) rather than always, which used to yank the slider out
 * from under a drag; and `presets` is typed and non-optional, where the POC read
 * `presets[presetIndex]` before anything set the index - an undefined dereference on first render
 * for an empty list.
 *
 * `target` is nullable and null is not zero: a build reporting no target at all is not a heater told
 * to cool, a distinction `:gcode`'s reading keeps that the record it replaced used to flatten away.
 */

const props = withDefaults(defineProps<{
    name: string
    current: number
    // 0 means off, null means it did not say - see the class doc above.
    target: number | null
    // Marlin's PWM scale, 0..127. Null when the firmware does not report it.
    power?: number | null
    presets?: Preset[]
    max?: number
    // An operator may heat; a viewer may only watch. The server enforces this regardless.
    canControl?: boolean
}>(), {
    power: null,
    presets: () => [],
    max: 350,
    canControl: false,
})

const emit = defineEmits<{ change: [target: number] }>()

const input = ref(props.target ?? 0)
const editing = ref(false)

// Adopt the machine's target, but not while somebody is setting one - see the class doc above.
watch(() => props.target, (next) => {
    if (!editing.value) {
        input.value = next ?? 0
    }
})

const heating = computed(() => (props.target ?? 0) > 0)

// Marlin reports 0..127; a percentage is what a person reads.
const powerPercent = computed(() => Math.round(((props.power ?? 0) / 127) * 100))

// Within this many degrees of the target a heater counts as there: Marlin's own M109/M190 settle
// window is of the same order, and a reading that wobbles a degree either side is not news.
const AT_TARGET_BAND = 2
// Off, but still too hot to touch: worth saying, since a bed at 55 °C looks the same as one at 25.
const WARM = 40

type State = { word: string, tone: '' | 't-warn' | 't-ok' }

// The word beside the name, and the colour the reading takes from it - state is never colour alone.
const state = computed<State>(() => {
    const target = props.target ?? 0
    if (target <= 0) {
        return {word: props.current >= WARM ? 'Cooling' : 'Off', tone: ''}
    }
    if (Math.abs(props.current - target) <= AT_TARGET_BAND) {
        return {word: 'At target', tone: 't-ok'}
    }
    return props.current < target
        ? {word: 'Heating', tone: 't-warn'}
        : {word: 'Cooling', tone: ''}
})

const series = computed(() => props.name === 'Bed' ? 't-bed' : 't-hotend')

function percentOf(value: number): string {
    return `${Math.min(Math.max(value / props.max, 0), 1) * 100}%`
}

// The track: solid to what the heater reads, faint on to what it was told, a tick per preset.
const currentWidth = computed(() => percentOf(props.current))
const targetWidth = computed(() => percentOf(props.target ?? 0))
const ticks = computed(() => props.presets.map(p => ({label: p.label, left: percentOf(p.value)})))

function apply(value: number) {
    const clamped = Math.min(Math.max(Math.round(value), 0), props.max)
    input.value = clamped
    editing.value = false
    emit('change', clamped)
}

function off() {
    apply(0)
}
</script>

<template>
  <div class="ctl-row">
    <div class="readout">
      <span class="lbl">
        <span class="marker" :class="series"></span>{{ name }}
        <span class="ctl-state" :class="state.tone">{{ state.word }}</span>
        <span v-if="(power ?? 0) > 0" class="ctl-power" title="Heater power">{{ powerPercent }}%</span>
      </span>
      <span class="value" :class="state.tone">{{ current.toFixed(1) }}<span class="unit">°C</span><span v-if="heating" class="target">&rarr;{{ target }}</span></span>
    </div>

    <label :for="`${name}-target`" class="visually-hidden">{{ name }} target</label>
    <input
        :id="`${name}-target`"
        v-model.number="input"
        type="number"
        class="form-control form-control-sm"
        min="0"
        :max="max"
        :disabled="!canControl"
        @focus="editing = true"
        @change="apply(input)"
    />

    <div class="ctl-track" :class="[series, {idle: !heating}]">
      <div class="rail" aria-hidden="true">
        <div class="fill to-target" :style="{width: targetWidth}"></div>
        <div class="fill" :style="{width: currentWidth}"></div>
        <span v-for="tick in ticks" :key="tick.label" class="tick" :style="{left: tick.left}"></span>
      </div>
      <input
          v-model.number="input"
          type="range"
          class="ctl-range"
          min="0"
          :max="max"
          step="5"
          :aria-label="`${name} target`"
          :disabled="!canControl"
          @mousedown="editing = true"
          @touchstart="editing = true"
          @change="apply(input)"
      />
    </div>

    <div class="btn-group btn-group-sm ctl-presets">
      <button
          v-for="preset in presets"
          :key="preset.label"
          type="button"
          class="btn btn-outline-secondary"
          :class="{active: target === preset.value}"
          :aria-pressed="target === preset.value"
          :disabled="!canControl"
          @click="apply(preset.value)"
      >
        {{ preset.label }} <span class="num">{{ preset.value }}</span>
      </button>
    </div>
    <button type="button" class="btn btn-sm btn-outline-secondary ctl-off"
            :disabled="!canControl" @click="off()">
      Off
    </button>
  </div>
</template>
