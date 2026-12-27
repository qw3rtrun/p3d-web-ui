<script setup lang="ts">
import {computed, ref} from 'vue'

/**
 * A bed leveling mesh as a heatmap: one cell per probe point, coloured by how far that point sits
 * above or below the probe's reference height.
 *
 * **Diverging, centred on zero, symmetric.** Zero is a meaningful midpoint - it is the height the
 * firmware measures everything against - so the scale is two hues around a neutral (`--p3d-mesh-low`
 * blue for below, `--p3d-mesh-high` red for above, `--p3d-mesh-mid` for level) and runs to the same
 * magnitude both ways, the larger of the two extremes. An asymmetric scale would paint a bed that is
 * 0.02 mm low and 0.20 mm high with equally strong ends, which is exactly the wrong impression. The
 * poles were checked with the dataviz palette validator in both themes (see `p3d.css`).
 *
 * **Front at the bottom.** `rows[0]` is the front of the bed, so the rows are drawn reversed: the
 * picture is the bed seen from above, standing at the front of the machine.
 *
 * **A point never probed is hatched and says so** - never drawn as zero, which is the colour a level
 * point wears.
 *
 * **Identity is never colour alone**: each cell carries its value as text while the grid is small
 * enough to read (up to `LABELLED_COLUMNS` columns), every cell is focusable with the same readout on
 * hover and focus, and the range line above states the numbers that matter.
 */

const props = defineProps<{
    rows: (number | null)[][]
}>()

// Past this many columns the numbers no longer fit a cell at phone width; the readout still has them.
const LABELLED_COLUMNS = 9

// The scale never collapses to nothing: a perfectly flat mesh is still drawn neutral, not divided by 0.
const SMALLEST_SCALE = 0.01

const columns = computed(() => props.rows[0]?.length ?? 0)

const probed = computed(() =>
    props.rows.flat().filter((v): v is number => v !== null && Number.isFinite(v)))

const lowest = computed(() => probed.value.length ? Math.min(...probed.value) : null)
const highest = computed(() => probed.value.length ? Math.max(...probed.value) : null)
const spread = computed(() =>
    lowest.value === null || highest.value === null ? null : highest.value - lowest.value)

const scale = computed(() => Math.max(
    SMALLEST_SCALE, Math.abs(lowest.value ?? 0), Math.abs(highest.value ?? 0)))

interface Cell {
    x: number
    y: number
    value: number | null
}

// Back row on top, front row at the bottom.
const drawn = computed<Cell[][]>(() => props.rows
    .map((row, y) => row.map((value, x) => ({x, y, value})))
    .reverse())

const labelled = computed(() => columns.value <= LABELLED_COLUMNS)

const mm = (value: number) => (value > 0 ? '+' : value < 0 ? '−' : '±') + Math.abs(value).toFixed(3)

// Where on the scale a value sits: which pole, and how far toward it, 0..100.
function position(value: number): { pole: 'low' | 'high'; share: number } {
    const t = Math.max(-1, Math.min(1, value / scale.value))
    return {pole: t < 0 ? 'low' : 'high', share: Math.round(Math.abs(t) * 100)}
}

function fill(value: number | null): Record<string, string> {
    if (value === null) {
        return {}
    }
    const {pole, share} = position(value)
    return {
        background: `color-mix(in oklab, var(--p3d-mesh-${pole}) ${share}%, var(--p3d-mesh-mid))`,
        color: share > 55 ? 'var(--p3d-mesh-ink-strong)' : 'var(--p3d-ink)',
    }
}

function describe(cell: Cell): string {
    const where = `column ${cell.x}, row ${cell.y} from the front`
    return cell.value === null ? `${where}: not probed` : `${where}: ${mm(cell.value)} mm`
}

const pointed = ref<Cell | null>(null)
</script>

<template>
  <div class="mesh">
    <p v-if="spread !== null" class="mb-2">
      <strong>Range {{ spread.toFixed(3) }} mm</strong>
      <span class="text-muted ms-2">
        lowest {{ mm(lowest!) }} mm · highest {{ mm(highest!) }} mm ·
        {{ rows.length }} × {{ columns }} points
      </span>
    </p>
    <p v-else class="text-muted mb-2">The mesh has no probed points.</p>

    <div class="mesh-frame">
      <span class="mesh-edge">Back</span>
      <div class="mesh-grid" role="group" :aria-label="`Bed mesh, ${rows.length} rows by ${columns} columns`"
           :style="{gridTemplateColumns: `auto repeat(${columns}, minmax(0, 1fr))`}"
           @pointerleave="pointed = null">
        <template v-for="row in drawn" :key="row[0]?.y">
          <span class="mesh-axis" aria-hidden="true">{{ row[0]?.y }}</span>
          <div v-for="cell in row" :key="`${cell.x}-${cell.y}`"
               class="mesh-cell" :class="{unprobed: cell.value === null}"
               :style="fill(cell.value)"
               :data-pole="cell.value === null ? undefined : position(cell.value).pole"
               :data-share="cell.value === null ? undefined : position(cell.value).share" tabindex="0" :aria-label="describe(cell)"
               @pointerenter="pointed = cell" @focus="pointed = cell" @blur="pointed = null">
            <template v-if="labelled">{{ cell.value === null ? '—' : mm(cell.value) }}</template>
          </div>
        </template>
        <span aria-hidden="true"></span>
        <span v-for="x in columns" :key="`x${x}`" class="mesh-axis text-center" aria-hidden="true">{{ x - 1 }}</span>
      </div>
      <span class="mesh-edge">Front · X increases to the right</span>
    </div>

    <p class="small mb-2 mesh-readout" aria-live="polite">
      <template v-if="pointed">{{ describe(pointed) }}</template>
      <span v-else class="text-muted">Point at a cell for its value.</span>
    </p>

    <div class="mesh-legend" aria-hidden="true">
      <div class="mesh-ramp"></div>
      <div class="d-flex justify-content-between small text-muted">
        <span>{{ mm(-scale) }} mm (low)</span>
        <span>±0.000</span>
        <span>{{ mm(scale) }} mm (high)</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mesh {
    max-width: 32rem;
}

.mesh-frame {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 4px;
}

.mesh-edge {
    font-size: 0.8rem;
    color: var(--p3d-ink-3);
}



.mesh-grid {
    display: grid;
    gap: 2px;
    align-items: center;
    width: 100%;
}

.mesh-axis {
    font-size: 0.75rem;
    color: var(--p3d-ink-3);
    padding-right: 4px;
}


.mesh-cell {
    aspect-ratio: 1;
    min-height: 2.25rem;
    display: flex;
    align-items: center;
    justify-content: center;
    border-radius: 4px;
    font-size: 0.7rem;
    font-variant-numeric: tabular-nums;
    cursor: default;
}

.mesh-cell:focus-visible {
    outline: none;
    box-shadow: var(--p3d-focus);
}

.mesh-cell.unprobed {
    color: var(--p3d-ink-3);
    background: repeating-linear-gradient(
        45deg, var(--p3d-inset), var(--p3d-inset) 4px, var(--p3d-border) 4px, var(--p3d-border) 6px);
}

.mesh-readout {
    min-height: 1.5em;
    margin-top: 0.5rem;
}

.mesh-ramp {
    height: 10px;
    border-radius: 4px;
    background: linear-gradient(to right, var(--p3d-mesh-low), var(--p3d-mesh-mid), var(--p3d-mesh-high));
}
</style>
