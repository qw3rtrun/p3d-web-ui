<script setup lang="ts">
import {computed, ref, watch} from 'vue'

/**
 * The part-cooling fan.
 *
 * The unit conversion is the whole job of this component: Marlin's fan speed is 0..255 PWM and a
 * person thinks in percent, so the percentage lives here and only one unit ever travels to the
 * machine.
 *
 * There is no reported fan speed to mirror - Marlin does not report one the way it reports a
 * temperature - so what is shown is what this page last asked for: honest for a control nobody else
 * is touching, wrong the moment a print's own `M106` changes it, which is why the label says
 * "requested" rather than pretending to be a reading.
 */
const props = withDefaults(defineProps<{
    // 0..255, Marlin's scale. Null when nothing has asked for a speed this session.
    speed?: number | null
    canControl?: boolean
}>(), {speed: null, canControl: false})

const emit = defineEmits<{ change: [speed: number] }>()

const MAX = 255

const percent = ref(toPercent(props.speed))
const editing = ref(false)

function toPercent(speed: number | null): number {
    return speed === null ? 0 : Math.round((speed / MAX) * 100)
}

watch(() => props.speed, (next) => {
    if (!editing.value) {
        percent.value = toPercent(next)
    }
})

const running = computed(() => (props.speed ?? 0) > 0)

// Three slots like the heaters' three materials, so the preset columns line up row to row.
const PRESETS = [25, 50, 100]

// No reading to draw, so the track fills to what was requested.
const requestedWidth = computed(() => `${toPercent(props.speed)}%`)
const requestedPercent = computed(() => toPercent(props.speed))

function apply(value: number) {
    const clamped = Math.min(Math.max(Math.round(value), 0), 100)
    percent.value = clamped
    editing.value = false
    // Round-trip through the machine's own scale so the number sent is the number meant.
    emit('change', Math.round((clamped / 100) * MAX))
}
</script>

<template>
  <div class="ctl-row">
    <div class="readout">
      <span class="lbl">
        <span class="marker t-fan"></span>Part fan
        <span class="ctl-state">{{ running ? 'Requested' : 'Off' }}</span>
      </span>
      <span class="value">{{ requestedPercent }}<span class="unit">%</span></span>
    </div>

    <label for="fan-speed-box" class="visually-hidden">Fan speed, percent</label>
    <input
        id="fan-speed-box"
        v-model.number="percent"
        type="number"
        class="form-control form-control-sm"
        min="0"
        max="100"
        :disabled="!canControl"
        @focus="editing = true"
        @change="apply(percent)"
    />

    <div class="ctl-track t-fan" :class="{idle: !running}">
      <div class="rail" aria-hidden="true">
        <div class="fill" :style="{width: requestedWidth}"></div>
        <span v-for="p in PRESETS" :key="p" class="tick" :style="{left: `${p}%`}"></span>
      </div>
      <input
          id="fan-speed"
          v-model.number="percent"
          type="range"
          class="ctl-range"
          min="0"
          max="100"
          step="5"
          aria-label="Fan speed"
          :disabled="!canControl"
          @mousedown="editing = true"
          @touchstart="editing = true"
          @change="apply(percent)"
      />
    </div>

    <div class="btn-group btn-group-sm ctl-presets">
      <button
          v-for="p in PRESETS"
          :key="p"
          type="button"
          class="btn btn-outline-secondary"
          :class="{active: running && requestedPercent === p}"
          :aria-pressed="running && requestedPercent === p"
          :disabled="!canControl"
          @click="apply(p)"
      ><span class="num">{{ p }}%</span></button>
    </div>
    <button type="button" class="btn btn-sm btn-outline-secondary ctl-off"
            :disabled="!canControl" @click="apply(0)">
      Off
    </button>
  </div>
</template>
