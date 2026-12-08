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
      <span class="lbl"><span class="marker t-fan"></span>Part fan</span>
      <span class="value">{{ percent }}<span class="unit">%</span><span v-if="running" class="target">requested</span></span>
    </div>

    <div class="ctl-slider">
      <label for="fan-speed" class="visually-hidden">Fan speed</label>
      <!-- Holds the place of the heaters' target box, so all three sliders start in one column. -->
      <span class="ctl-spacer" aria-hidden="true"></span>
      <input
          id="fan-speed"
          v-model.number="percent"
          type="range"
          class="form-range"
          min="0"
          max="100"
          step="5"
          :disabled="!canControl"
          @mousedown="editing = true"
          @touchstart="editing = true"
          @change="apply(percent)"
      />
    </div>

    <div class="btn-group btn-group-sm">
      <button type="button" class="btn btn-outline-secondary"
              :disabled="!canControl" @click="apply(50)"><span class="num">50%</span>
      </button>
      <button type="button" class="btn btn-outline-secondary"
              :disabled="!canControl" @click="apply(100)">Full
      </button>
      <button type="button" class="btn btn-outline-secondary"
              :disabled="!canControl" @click="apply(0)">Off
      </button>
    </div>
  </div>
</template>
