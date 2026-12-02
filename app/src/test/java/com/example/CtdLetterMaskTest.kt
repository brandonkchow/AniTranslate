package com.example

import com.example.pipeline.wipe.CtdLetterMask
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for the threaded letter mask.
 *
 * Detection computes the letter mask once per page; the wipe stage reuses that
 * same mask instead of running the segmentation a second time. The two stages
 * work at different resolutions (working copy vs full-size original), so reuse
 * resamples the stored mask to the wipe size.
 */
class CtdLetterMaskTest {

    @Test
    fun `same size returns identical content`() {
        val mask = booleanArrayOf(true, false, false, true)
        val out = CtdLetterMask(mask, 2, 2).resizedTo(2, 2)
        assertTrue(out!!.contentEquals(booleanArrayOf(true, false, false, true)))
    }

    @Test
    fun `same size returns a copy not an alias`() {
        val mask = booleanArrayOf(true, false, false, true)
        val out = CtdLetterMask(mask, 2, 2).resizedTo(2, 2)
        out!![0] = false
        assertTrue(mask[0])
    }

    @Test
    fun `upscale repeats nearest pixels`() {
        val out = CtdLetterMask(booleanArrayOf(true, false, false, true), 2, 2)
            .resizedTo(4, 4)
        val expected = booleanArrayOf(
            true, true, false, false,
            true, true, false, false,
            false, false, true, true,
            false, false, true, true
        )
        assertTrue(out!!.contentEquals(expected))
    }

    @Test
    fun `downscale samples the top-left of each cell`() {
        val src = BooleanArray(16)
        src[0] = true
        val out = CtdLetterMask(src, 4, 4).resizedTo(2, 2)
        assertTrue(out!!.contentEquals(booleanArrayOf(true, false, false, false)))
    }

    @Test
    fun `full mask stays full across resolutions`() {
        val out = CtdLetterMask(BooleanArray(32 * 24) { true }, 32, 24)
            .resizedTo(64, 48)
        assertTrue(out!!.size == 64 * 48 && out.all { it })
    }

    @Test
    fun `size mismatch fails closed with null`() {
        assertNull(CtdLetterMask(BooleanArray(3), 2, 2).resizedTo(2, 2))
    }

    @Test
    fun `bad target size fails closed with null`() {
        assertNull(CtdLetterMask(BooleanArray(4), 2, 2).resizedTo(0, 2))
        assertNull(CtdLetterMask(BooleanArray(4), 2, 2).resizedTo(2, -1))
    }

    @Test
    fun `bad stored size fails closed with null`() {
        assertFalse(CtdLetterMask(BooleanArray(4), 0, 2).resizedTo(2, 2) != null)
    }
}
