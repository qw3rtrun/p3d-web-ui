<script setup lang="ts">
import {computed, ref} from 'vue'

/**
 * Homing, jogging, and where the machine says it is.
 *
 * Jogging is relative, what the buttons mean: an operator pressing "X +10" knows nothing about the
 * current position, and a host computing an absolute target would be wrong whenever its idea of the
 * position was stale. The server sends the `G91`/`G90` mode switch around the move, so nothing here
 * has to know the machine has modes. Only the axis being jogged is sent - an omitted axis is not
 * zero, since zero in relative mode means "do not move this axis".
 *
 * The position is not polled: Marlin has no auto-report for it the way `M155` does for temperature,
 * so asking on a timer would compete with a print for the planner. This asks once after a move and
 * whenever a person presses refresh.
 */
const props = withDefaults(defineProps<{
    // Keyed by axis letter, from PositionRs. Empty until the machine is asked.
    position?: Record<string, number>
    canControl?: boolean
}>(), {position: () => ({}), canControl: false})

const emit = defineEmits<{
    home: [axes: { x?: boolean; y?: boolean; z?: boolean }]
    jog: [move: { x?: number; y?: number; z?: number; feedRate: number }]
    readPosition: []
}>()

// Millimetres per press. 0.1 for levelling, 100 to cross the bed.
const STEPS = [0.1, 1, 10, 100]
const step = ref(10)

// Z moves slower than X/Y: a Z leadscrew is geared far lower than the belts, and driving it at an
// XY feedrate asks for steps the motor cannot take, which it loses silently.
const XY_FEEDRATE = 3000
const Z_FEEDRATE = 600

const axes = computed(() => ['X', 'Y', 'Z', 'E']
    .filter(axis => props.position[axis] !== undefined)
    .map(axis => ({axis, value: props.position[axis]})))

const known = computed(() => axes.value.length > 0)

function jog(axis: 'x' | 'y' | 'z', direction: 1 | -1) {
    emit('jog', {
        [axis]: step.value * direction,
        feedRate: axis === 'z' ? Z_FEEDRATE : XY_FEEDRATE,
    })
}
</script>

<template>
  <div class="motion">
    <!-- Where it is -->
    <div class="position">
      <template v-if="known">
        <div v-for="a in axes" :key="a.axis" class="readout">
          <span class="lbl">{{ a.axis }}</span>
          <span class="value">{{ a.value.toFixed(2) }}</span>
        </div>
      </template>
      <span v-else class="text-muted">Position unknown — ask the machine.</span>
      <button type="button" class="btn btn-sm btn-ghost ms-auto"
              :disabled="!canControl" @click="emit('readPosition')">
        Read position
      </button>
    </div>

    <div class="motion-grid">
      <!-- Jog -->
      <div class="jog" role="group" aria-label="Jog X and Y">
        <span></span>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('y', 1)">&uarr; Y
        </button>
        <span></span>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('x', -1)">&larr; X
        </button>
        <button type="button" class="btn btn-sm btn-outline-primary"
                :disabled="!canControl" @click="emit('home', {x: true, y: true})"
                title="Home X and Y">&#8962;
        </button>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('x', 1)">X &rarr;
        </button>
        <span></span>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('y', -1)">&darr; Y
        </button>
        <span></span>
      </div>

      <div class="jog-z" role="group" aria-label="Jog Z">
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('z', 1)">&uarr; Z
        </button>
        <button type="button" class="btn btn-sm btn-outline-secondary"
                :disabled="!canControl" @click="jog('z', -1)">&darr; Z
        </button>
      </div>

      <div class="motion-opts">
        <div>
          <span class="lbl d-block mb-1">Step, mm</span>
          <div class="btn-group btn-group-sm">
            <button
                v-for="size in STEPS"
                :key="size"
                type="button"
                class="btn num"
                :class="step === size ? 'btn-secondary' : 'btn-outline-secondary'"
                :aria-pressed="step === size"
                @click="step = size"
            >
              {{ size }}
            </button>
          </div>
        </div>
        <div>
          <span class="lbl d-block mb-1">Home</span>
          <div class="btn-group btn-group-sm">
            <button type="button" class="btn btn-primary"
                    :disabled="!canControl" @click="emit('home', {})">All
            </button>
            <button type="button" class="btn btn-outline-primary"
                    :disabled="!canControl" @click="emit('home', {x: true})">X
            </button>
            <button type="button" class="btn btn-outline-primary"
                    :disabled="!canControl" @click="emit('home', {y: true})">Y
            </button>
            <button type="button" class="btn btn-outline-primary"
                    :disabled="!canControl" @click="emit('home', {z: true})">Z
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
