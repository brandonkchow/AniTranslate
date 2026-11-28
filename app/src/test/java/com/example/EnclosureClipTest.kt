package com.example

import com.example.pipeline.wipe.EnclosureMap
import com.example.pipeline.wipe.MaskComposite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Enclosure-clip contract (ENC01):
 * - A CTD-mask pixel inside the detector box AND inside the measured enclosure MUST be erased.
 * - A CTD-mask pixel inside the detector box but OUTSIDE the measured enclosure must NOT be erased.
 * - A unit with no closed enclosure keeps today's box-only behaviour and is named in unclippedUnitIds.
 */
class EnclosureClipTest {

    @Test
    fun `eraseMaskClipped clips to enclosure intersection and names unclipped units`() {
        val w = 100
        val h = 100
        // Luminance grid: dark background (0.1f) with one closed white bubble at x=20..50, y=20..50
        // containing a dark ink stroke at x=30..35, y=30..40 so EnclosureMap accepts it.
        val lum = FloatArray(w * h) { 0.1f }
        for (y in 20..50) {
            for (x in 20..50) {
                lum[y * w + x] = 0.95f
            }
        }
        for (y in 30..40) {
            for (x in 30..35) {
                lum[y * w + x] = 0.05f
            }
        }
        val encMap = EnclosureMap.build(lum, w, h)
        assertEquals(1, encMap.enclosures.size)

        // Unit 1: detector box [0.15, 0.15, 0.70, 0.70] (x=15..70, y=15..70)
        //   Covers the enclosure (20..50) AND extends outside it (e.g. 60, 60).
        // Unit 2: detector box [0.75, 0.75, 0.95, 0.95] (x=75..95, y=75..95)
        //   Sitting on dark background -> no closed enclosure.
        val boxes = listOf(
            floatArrayOf(0.15f, 0.15f, 0.70f, 0.70f),
            floatArrayOf(0.75f, 0.75f, 0.95f, 0.95f)
        )
        val unitIds = listOf(1, 2)

        val seg = BooleanArray(w * h)
        seg[35 * w + 32] = true // inside box 1 AND inside enclosure
        seg[60 * w + 60] = true // inside box 1 but OUTSIDE enclosure
        seg[85 * w + 85] = true // inside box 2 (no enclosure)

        val result = MaskComposite.eraseMaskClipped(
            seg = seg,
            pixels = null,
            w = w,
            h = h,
            boxes = boxes,
            unitIds = unitIds,
            enclosureMap = encMap
        )

        assertTrue("mask pixel inside box and enclosure must be erased", result.erase[35 * w + 32])
        assertFalse("mask pixel inside box but outside enclosure must NOT be erased", result.erase[60 * w + 60])
        assertTrue("unit with no enclosure keeps today's box-only behaviour", result.erase[85 * w + 85])
        assertEquals("unclipped unit id must be named", listOf(2), result.unclippedUnitIds)
    }
}
