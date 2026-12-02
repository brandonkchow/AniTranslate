package com.example

import com.example.pipeline.detect.LabelCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Glyph-stroke falsifiers for diagram-label candidacy: every fixture is
 * built from disconnected stroke bars with gaps (plus a dakuten-scale
 * speck), the shape real letter-mask ink takes, never solid rectangles.
 */
class LabelCoverageTest {

    private companion object {
        const val W = 200
        const val H = 200
    }

    private fun blankMask(): BooleanArray = BooleanArray(W * H)

    private fun fill(mask: BooleanArray, x1: Int, y1: Int, x2: Int, y2: Int) {
        for (y in y1 until y2) for (x in x1 until x2) mask[y * W + x] = true
    }

    private fun derive(
        mask: BooleanArray,
        units: List<List<Float>> = emptyList()
    ): List<List<Float>> = LabelCandidates.derive(mask, W, H, units)

    /** Three bars per row, two rows 2px apart: one spaced label with a speck above. */
    private fun spacedLabelMask(): BooleanArray = blankMask().also {
        for (y1 in intArrayOf(60, 66)) {
            fill(it, 40, y1, 46, y1 + 4)
            fill(it, 49, y1, 55, y1 + 4)
            fill(it, 58, y1, 64, y1 + 4)
        }
        fill(it, 50, 56, 52, 58)
    }

    @Test
    fun `one spaced two-row label yields exactly one candidate`() {
        val out = derive(spacedLabelMask())
        assertEquals(1, out.size)
        val box = out.single()
        assertEquals(0.20f, box[0], 0.001f)
        assertEquals(0.30f, box[1], 0.001f)
        assertEquals(0.32f, box[2], 0.001f)
        assertEquals(0.35f, box[3], 0.001f)
    }

    @Test
    fun `two distinct nearby labels yield two candidates`() {
        val mask = blankMask().also {
            for (x1 in intArrayOf(30, 39, 48)) fill(it, x1, 60, x1 + 6, 66)
            for (x1 in intArrayOf(70, 79, 88)) fill(it, x1, 60, x1 + 6, 66)
        }
        assertEquals(2, derive(mask).size)
    }

    @Test
    fun `small horizontal sfx strokes yield no candidate by the height ceiling`() {
        val mask = blankMask().also {
            fill(it, 40, 60, 48, 72)
            fill(it, 52, 60, 60, 72)
        }
        assertTrue(derive(mask).isEmpty())
        // The gate that rejects it is the cluster-height ceiling alone:
        // every other gate passes for this box by construction.
        val w = 20f / W
        val h = 12f / H
        assertTrue(w in LabelCandidates.MIN_WIDTH..LabelCandidates.MAX_WIDTH)
        assertTrue("sfx stroke height must exceed the label ceiling", h > LabelCandidates.MAX_HEIGHT)
        assertTrue(w / h >= LabelCandidates.MIN_ASPECT)
        assertTrue(w * h <= LabelCandidates.MAX_AREA)
    }

    /**
     * Dialogue clipped past its detector box: 110 of 180 ink pixels sit
     * inside the unit box (61%) while the cluster centre sits outside it.
     * Covered ink yields no candidate.
     */
    @Test
    fun `cluster mostly inside a unit box is covered though its centre is outside`() {
        val mask = blankMask().also {
            fill(it, 38, 60, 45, 70)
            fill(it, 48, 60, 55, 70)
            fill(it, 58, 60, 62, 65)
            fill(it, 65, 60, 69, 65)
        }
        val unit = listOf(0.15f, 0.25f, 0.26f, 0.40f)
        // Calibration premise: centre outside, majority of ink inside.
        val cx = (38f + 69f) / 2f / W
        assertTrue("centre must sit outside the box edge", cx > unit[2])
        assertTrue("majority of ink must sit inside the box", 110.0 / 180.0 >= 0.5)
        assertTrue(derive(mask, units = listOf(unit)).isEmpty())
    }

    /**
     * Label row next to a handled unit whose box edge slices the row's
     * middle: the centre lands inside the box but only 64 of 200 ink
     * pixels do (32%). Mostly-outside ink stays a candidate.
     */
    @Test
    fun `cluster mostly outside a unit box stays a candidate though its centre is inside`() {
        val mask = blankMask().also {
            for (x1 in intArrayOf(40, 48, 56, 64, 72)) fill(it, x1, 60, x1 + 5, 68)
        }
        val unit = listOf(0.275f, 0.25f, 0.335f, 0.40f)
        // Calibration premise: centre inside, minority of ink inside.
        val cx = (40f + 77f) / 2f / W
        assertTrue("centre must sit inside the box edge", cx > unit[0] && cx < unit[2])
        assertTrue("minority of ink must sit inside the box", 64.0 / 200.0 < 0.5)
        assertEquals(1, derive(mask, units = listOf(unit)).size)
    }
}
