<script setup lang="ts">
import {computed, ref} from 'vue'
import type {FarmRole} from '../api/types'
import BedLeveling from './BedLeveling.vue'
import LevelBedCorners from './LevelBedCorners.vue'
import PidAutotune from './PidAutotune.vue'

/**
 * The Calibration tab: a list of the calibrations this farm can drive, one row each.
 *
 * Two rows on every machine and a third on one with a probe, and each was the evidence the shape
 * works: adding PID autotune (#178) and then Bed Leveling (issue #174's `G29`) was a row and a child
 * component, with nothing here restructured. The rows are written out rather than driven from a
 * registry on purpose: each calibration takes the props it needs - the corners take a bed size,
 * autotune takes none, the probe takes whether it may save - and a registry would force every future
 * one into a single prop shape.
 *
 * **A row's body mounts only while that row is open** - `v-if`, not `v-show`. A calibration panel is
 * not inert markup: `LevelBedCorners` subscribes to the printer's stream and asks the machine where
 * it is, so a collapsed one must open no stream and run no logic. That is also why Bootstrap's own
 * `Collapse` is not used here and the open row is a `ref` instead: `Collapse` animates by measuring
 * the element it is opening, and with `v-if` the body does not exist when that measurement is taken,
 * so the two would fight over the same element. The `ref` is needed regardless, since one row open
 * at a time is a decision about state rather than about markup - what is left is Bootstrap's
 * accordion classes, driven by `:class` and a click handler.
 *
 * **A row may be gated on the machine, and only Bed Leveling is.** It needs a probe - `data-auto-leveling`
 * is `MachineProfile.hasAutoBedLeveling()` (`Cap:Z_PROBE` and `Cap:AUTOLEVEL`) rendered by the server -
 * so on a machine without one the row is absent rather than present and refused. The tab stays
 * ungated: the other two rows work on any machine.
 *
 * Note that this island itself mounts on page load whatever tab is showing, because Bootstrap keeps
 * every tab pane in the DOM from the start - which is the whole reason the `v-if` above matters.
 */

const props = withDefaults(defineProps<{
    uuid: string
    role?: FarmRole
    // `data-` attributes, so strings - passed straight down and parsed by the child that needs them.
    bedX?: string
    bedY?: string
    bedZ?: string
    autoLeveling?: string
    eeprom?: string
}>(), {role: 'VIEWER', autoLeveling: 'false', eeprom: 'false'})

const hasProbe = computed(() => props.autoLeveling === 'true')

const open = ref<string | null>(null)

const toggle = (row: string) => open.value = open.value === row ? null : row
</script>

<template>
  <div class="pt-3">
    <h4 class="card-title mb-1">Calibration</h4>
    <p class="card-subtitle mb-3">Procedures that move the machine. Open one to use it.</p>

    <div class="accordion" id="calibration-accordion">
      <div class="accordion-item">
        <h2 class="accordion-header">
          <button class="accordion-button" type="button"
                  :class="{collapsed: open !== 'bed-corners'}"
                  :aria-expanded="open === 'bed-corners'" aria-controls="calibration-bed-corners"
                  @click="toggle('bed-corners')">
            Level Bed Corners
          </button>
        </h2>
        <div id="calibration-bed-corners" class="accordion-collapse collapse"
             :class="{show: open === 'bed-corners'}">
          <div class="accordion-body">
            <LevelBedCorners v-if="open === 'bed-corners'"
                             :uuid="props.uuid" :role="props.role"
                             :bed-x="props.bedX" :bed-y="props.bedY" :bed-z="props.bedZ"/>
          </div>
        </div>
      </div>

      <div v-if="hasProbe" class="accordion-item">
        <h2 class="accordion-header">
          <button class="accordion-button" type="button"
                  :class="{collapsed: open !== 'bed-leveling'}"
                  :aria-expanded="open === 'bed-leveling'" aria-controls="calibration-bed-leveling"
                  @click="toggle('bed-leveling')">
            Bed Leveling (probe)
          </button>
        </h2>
        <div id="calibration-bed-leveling" class="accordion-collapse collapse"
             :class="{show: open === 'bed-leveling'}">
          <div class="accordion-body">
            <BedLeveling v-if="open === 'bed-leveling'"
                         :uuid="props.uuid" :role="props.role" :eeprom="props.eeprom"/>
          </div>
        </div>
      </div>

      <div class="accordion-item">
        <h2 class="accordion-header">
          <button class="accordion-button" type="button"
                  :class="{collapsed: open !== 'pid-autotune'}"
                  :aria-expanded="open === 'pid-autotune'" aria-controls="calibration-pid-autotune"
                  @click="toggle('pid-autotune')">
            PID Autotune (hotend)
          </button>
        </h2>
        <div id="calibration-pid-autotune" class="accordion-collapse collapse"
             :class="{show: open === 'pid-autotune'}">
          <div class="accordion-body">
            <!-- No bed dimensions: this one tunes a heater, not a geometry. -->
            <PidAutotune v-if="open === 'pid-autotune'" :uuid="props.uuid" :role="props.role"/>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
