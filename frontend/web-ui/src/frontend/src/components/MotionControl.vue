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
 * so asking on a timer would compete with a print for the planner. The page asks once after a move
 * and whenever a person presses "Read position" in the panel's header.
 *
 * The step is a mode - pick 10, then every arrow moves 10 - and a mode nobody can see is how a
 * nozzle meets the bed. So every arrow prints what one press of it does, "Z−10", not just which
 * way it points.
 */
const props = withDefaults(defineProps<{
    // Keyed by axis letter, from PositionRs. Empty until the machine is asked.
    position?: Record<string, number>
    canControl?: boolean
}>(), {position: () => ({}), canControl: false})

const emit = defineEmits<{
    home: [axes: { x?: boolean; y?: boolean; z?: boolean }]
    jog: [move: { x?: number; y?: number; z?: number; e?: number; feedRate: number }]
}>()

// Millimetres per press. 0.1 for levelling, 100 to cross the bed. The same steps double as E
// amounts - 1mm nudges for priming, 100mm is more filament than anyone jogs in one press, but a
// second step scale would be one more thing on the panel for a number nobody will need.
const STEPS = [0.1, 1, 10, 100]
const step = ref(10)

// Z moves slower than X/Y: a Z leadscrew is geared far lower than the belts, and driving it at an
// XY feedrate asks for steps the motor cannot take, which it loses silently. E is slower still -
// pushing filament faster than the hotend can melt it grinds the filament against the gear instead
// of moving it.
const XY_FEEDRATE = 3000
const Z_FEEDRATE = 600
const E_FEEDRATE = 300

// Always all four, so the grid does not reflow when the first reply lands: a missing reading is a
// dash, never 0 - zero is a real place to be.
const axes = computed(() => ['X', 'Y', 'Z', 'E'].map(axis => {
    const value = props.position[axis]
    return {axis, text: value === undefined ? '—' : value.toFixed(2), known: value !== undefined}
}))

const known = computed(() => axes.value.some(a => a.known))

// What one press of an arrow does, as printed on it. U+2212 is a minus sign, the width of the plus.
function move(axis: string, direction: 1 | -1): string {
    return `${axis}${direction > 0 ? '+' : '−'}${step.value}`
}

type Arrow = { axis: 'x' | 'y' | 'z', direction: 1 | -1, icon: 'up' | 'down' | 'left' | 'right' }

// The XY pad, read as the bed from above; nulls are the empty corners.
const PAD: (Arrow | 'home' | null)[] = [
    null, {axis: 'y', direction: 1, icon: 'up'}, null,
    {axis: 'x', direction: -1, icon: 'left'}, 'home', {axis: 'x', direction: 1, icon: 'right'},
    null, {axis: 'y', direction: -1, icon: 'down'}, null,
]

// Stroke paths in a 14px box, one per direction, and the house for home.
const ICONS = {
    up: 'M7 12V2M3 6l4-4 4 4',
    down: 'M7 2v10M3 8l4 4 4-4',
    left: 'M12 7H2M6 3L2 7l4 4',
    right: 'M2 7h10M8 3l4 4-4 4',
    home: 'M2 7l5-4.5L12 7M3.5 6v6h7V6',
}

function jog(axis: 'x' | 'y' | 'z' | 'e', direction: 1 | -1) {
    const feedRate = axis === 'z' ? Z_FEEDRATE : axis === 'e' ? E_FEEDRATE : XY_FEEDRATE
    emit('jog', {[axis]: step.value * direction, feedRate})
}
</script>

<template>
  <div class="motion">
    <!-- Where it is -->
    <div class="motion-position" role="group" aria-label="Position">
      <div v-for="a in axes" :key="a.axis" class="readout">
        <span class="lbl">{{ a.axis }}</span>
        <span class="value" :class="{'text-muted': !a.known}">{{ a.text }}<span v-if="a.known" class="unit">mm</span></span>
      </div>
      <span v-if="!known" class="motion-hint">Not read yet — Read position asks the machine.</span>
    </div>

    <!-- Jog: the bed from above, then Z beside it with its own home -->
    <div class="motion-jog">
      <div class="jog-pad" role="group" aria-label="Jog X and Y">
        <template v-for="(cell, i) in PAD" :key="i">
          <span v-if="cell === null"></span>
          <button v-else-if="cell === 'home'" type="button" class="btn btn-outline-primary jog-btn"
                  :disabled="!canControl" aria-label="Home X and Y" title="Home X and Y"
                  @click="emit('home', {x: true, y: true})">
            <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.home"/></svg>
            <span class="jog-label">XY</span>
          </button>
          <button v-else type="button" class="btn btn-outline-secondary jog-btn"
                  :disabled="!canControl" :aria-label="move(cell.axis.toUpperCase(), cell.direction) + ' mm'"
                  @click="jog(cell.axis, cell.direction)">
            <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS[cell.icon]"/></svg>
            <span class="jog-label">{{ move(cell.axis.toUpperCase(), cell.direction) }}</span>
          </button>
        </template>
      </div>

      <div class="jog-z" role="group" aria-label="Jog Z">
        <button type="button" class="btn btn-outline-secondary jog-btn"
                :disabled="!canControl" :aria-label="move('Z', 1) + ' mm'" @click="jog('z', 1)">
          <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.up"/></svg>
          <span class="jog-label">{{ move('Z', 1) }}</span>
        </button>
        <button type="button" class="btn btn-outline-primary jog-btn"
                :disabled="!canControl" aria-label="Home Z" title="Home Z" @click="emit('home', {z: true})">
          <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.home"/></svg>
          <span class="jog-label">Z</span>
        </button>
        <button type="button" class="btn btn-outline-secondary jog-btn"
                :disabled="!canControl" :aria-label="move('Z', -1) + ' mm'" @click="jog('z', -1)">
          <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.down"/></svg>
          <span class="jog-label">{{ move('Z', -1) }}</span>
        </button>
      </div>

      <!-- Filament: retract pulls it up and away, extrude feeds it down into the hotend. -->
      <div class="jog-e" role="group" aria-label="Jog filament">
        <button type="button" class="btn btn-outline-secondary jog-btn"
                :disabled="!canControl" :aria-label="'Retract ' + step + ' mm'" title="Retract"
                @click="jog('e', -1)">
          <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.up"/></svg>
          <span class="jog-label">{{ move('E', -1) }}</span>
        </button>
        <button type="button" class="btn btn-outline-secondary jog-btn"
                :disabled="!canControl" :aria-label="'Extrude ' + step + ' mm'" title="Extrude"
                @click="jog('e', 1)">
          <svg width="14" height="14" viewBox="0 0 14 14" aria-hidden="true"><path :d="ICONS.down"/></svg>
          <span class="jog-label">{{ move('E', 1) }}</span>
        </button>
      </div>
    </div>

    <div class="motion-opts">
      <div>
        <span class="lbl d-block mb-1">Step per press, mm</span>
        <div class="btn-group motion-steps" role="group" aria-label="Step per press">
          <button
              v-for="size in STEPS"
              :key="size"
              type="button"
              class="btn btn-outline-secondary num"
              :class="{active: step === size}"
              :aria-pressed="step === size"
              @click="step = size"
          >
            {{ size }}
          </button>
        </div>
      </div>
      <div>
        <span class="lbl d-block mb-1">Home</span>
        <div class="btn-group" role="group" aria-label="Home axes">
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
      <span class="motion-hint">Z moves at <span class="num">{{ Z_FEEDRATE }}</span> mm/min, X/Y at <span class="num">{{ XY_FEEDRATE }}</span>, filament at <span class="num">{{ E_FEEDRATE }}</span>.</span>
    </div>
  </div>
</template>
