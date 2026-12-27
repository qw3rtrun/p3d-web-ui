// @vitest-environment happy-dom
import {describe, expect, it} from 'vitest'
import {mount} from '@vue/test-utils'
import MeshHeatmap from './MeshHeatmap.vue'

/**
 * (happy-dom drops `color-mix()` from inline styles, so the scale is asserted through the cells'
 * `data-pole`/`data-share`, which are what the background is computed from.)
 *
 * The three things about the heatmap a reader trusts without checking: which way up the bed is,
 * that an unprobed point is not drawn as a level one, and that the scale is symmetric about zero.
 */

// rows[0] is the front of the bed, as the firmware prints it.
const MESH = [
    [0.05, -0.025, null],
    [0.01, 0, -0.1],
]

const cells = (rows: (number | null)[][]) =>
    mount(MeshHeatmap, {props: {rows}}).findAll('.mesh-cell')

describe('MeshHeatmap', () => {
    it('draws the front row at the bottom', () => {
        const labels = cells(MESH).map(c => c.attributes('aria-label'))

        expect(labels[0]).toBe('column 0, row 1 from the front: +0.010 mm')
        expect(labels[3]).toBe('column 0, row 0 from the front: +0.050 mm')
    })

    it('hatches an unprobed point and says so, rather than drawing it as zero', () => {
        const unprobed = cells(MESH)[5]

        expect(unprobed.classes()).toContain('unprobed')
        expect(unprobed.text()).toBe('—')
        expect(unprobed.attributes('aria-label')).toContain('not probed')
        expect(unprobed.attributes('data-share')).toBeUndefined()
    })

    it('scales both ways to the larger extreme, so the deepest point is the full pole', () => {
        const all = cells(MESH)
        // -0.1 is the larger magnitude: it takes 100% of the low pole, +0.05 only half of the high.
        expect([all[2].attributes('data-pole'), all[2].attributes('data-share')]).toEqual(['low', '100'])
        expect([all[3].attributes('data-pole'), all[3].attributes('data-share')]).toEqual(['high', '50'])
        // zero is the neutral midpoint: no share of either pole
        expect(all[1].attributes('data-share')).toBe('0')
    })

    it('states the range across probed points only', () => {
        const text = mount(MeshHeatmap, {props: {rows: MESH}}).text()

        expect(text).toContain('Range 0.150 mm')
        expect(text).toContain('2 × 3 points')
    })

    it('draws a flat mesh neutral instead of dividing by zero', () => {
        const flat = cells([[0, 0], [0, 0]])

        for (const cell of flat) {
            expect(cell.attributes('data-share')).toBe('0')
        }
    })
})
