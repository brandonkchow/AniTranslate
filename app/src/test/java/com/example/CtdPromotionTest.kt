package com.example

import com.example.pipeline.detect.DetectedRegion
import com.example.pipeline.detect.DetectorPostProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for sub-threshold promotion by comic-text-detector mask cover.
 *
 * A detector candidate below the operating threshold is promoted into the region
 * list only when letter-mask pixels cover its box; without cover it stays rejected,
 * and above-threshold candidates never consult the mask. Masks here are synthetic
 * [BooleanArray] page maps, the same type the wipe-stage text mask returns.
 */
class CtdPromotionTest {

    private companion object {
        const val W = 100
        const val H = 100
        const val THRESHOLD = 0.50f
        const val BUBBLE = 0L
        const val TEXT_BUBBLE = 1L
        const val TEXT_FREE = 2L

        val LABELS = arrayOf("bubble", "text_bubble", "text_free")

        /** Quarter-aligned pixel box (25,25)-(50,50): exact in float, 625 px. */
        val BOX_PX = floatArrayOf(25f, 25f, 50f, 50f)

        /** Disjoint quarter-aligned pixel box (60,60)-(80,80), 400 px. */
        val BOX2_PX = floatArrayOf(60f, 60f, 80f, 80f)
    }

    private data class Raw(val labels: LongArray, val boxes: FloatArray, val scores: FloatArray)

    private fun rawOf(vararg scores: Float, label: Long = TEXT_BUBBLE): Raw {
        val n = scores.size
        val boxes = FloatArray(n * 4) { BOX_PX[it % 4] }
        return Raw(
            labels = LongArray(n) { label },
            boxes = boxes,
            scores = scores
        )
    }

    /** Mask with the first [pixels] of the candidate rect set, nothing else. */
    private fun maskWith(
        pixels: Int,
        x1: Int = 25, y1: Int = 25, x2: Int = 50, y2: Int = 50
    ): BooleanArray {
        val mask = BooleanArray(W * H)
        var set = 0
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                if (set >= pixels) return mask
                mask[y * W + x] = true
                set++
            }
        }
        return mask
    }

    private fun rawBoxed(vararg boxAndScore: Pair<FloatArray, Float>, label: Long = TEXT_BUBBLE): Raw {
        val n = boxAndScore.size
        val boxes = FloatArray(n * 4)
        boxAndScore.forEachIndexed { i, (box, _) -> box.copyInto(boxes, i * 4) }
        return Raw(
            labels = LongArray(n) { label },
            boxes = boxes,
            scores = FloatArray(n) { boxAndScore[it].second }
        )
    }

    private fun run(
        raw: Raw,
        provider: (() -> BooleanArray?)?,
        promotions: MutableList<Pair<DetectedRegion, Float>> = mutableListOf()
    ): List<DetectedRegion> =
        DetectorPostProcess.regionsFromRawOutput(
            labels = raw.labels,
            boxes = raw.boxes,
            scores = raw.scores,
            numQueries = raw.scores.size,
            labelNames = LABELS,
            srcWidth = W,
            srcHeight = H,
            scoreThreshold = THRESHOLD,
            promotionFloor = DetectorPostProcess.PROMOTION_FLOOR,
            ctdMaskProvider = provider,
            onPromotion = { region, coverage -> promotions += region to coverage }
        )

    @Test
    fun `candidate at 0_455 with covering mask is promoted`() {
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.455f), { maskWith(625) }, promotions)
        assertEquals(1, out.size)
        assertEquals(0.455f, out[0].score, 0.0f)
        assertEquals(1, promotions.size)
        assertEquals(1.0f, promotions[0].second, 0.001f)
    }

    @Test
    fun `candidate at 0_346 with covering mask is promoted`() {
        val out = run(rawOf(0.346f), { maskWith(625) })
        assertEquals(1, out.size)
        assertEquals(0.346f, out[0].score, 0.0f)
    }

    @Test
    fun `candidate below threshold with no mask cover stays rejected`() {
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.40f), { maskWith(0) }, promotions)
        assertTrue(out.isEmpty())
        assertTrue(promotions.isEmpty())
    }

    @Test
    fun `candidate above threshold is unaffected and never consults the mask`() {
        var calls = 0
        val out = run(rawOf(0.75f), { calls++; maskWith(0) })
        assertEquals(1, out.size)
        assertEquals(0, calls)
    }

    @Test
    fun `candidate below the floor stays rejected even with full cover`() {
        val out = run(rawOf(0.20f), { maskWith(625) })
        assertTrue(out.isEmpty())
    }

    @Test
    fun `cover below the required fraction stays rejected`() {
        // 31 of 625 px = 4.96% < 5%.
        val out = run(rawOf(0.40f), { maskWith(31) })
        assertTrue(out.isEmpty())
    }

    @Test
    fun `cover at the required fraction is promoted`() {
        // 32 of 625 px = 5.12% >= 5%.
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.40f), { maskWith(32) }, promotions)
        assertEquals(1, out.size)
        assertEquals(1, promotions.size)
    }

    @Test
    fun `mask of the wrong size fails closed`() {
        val out = run(rawOf(0.40f), { BooleanArray(10) { true } })
        assertTrue(out.isEmpty())
    }

    @Test
    fun `missing mask fails closed`() {
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.40f), null, promotions)
        assertTrue(out.isEmpty())
        assertTrue(promotions.isEmpty())
    }

    @Test
    fun `bubble-label band candidate with full cover stays rejected`() {
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.40f, label = BUBBLE), { maskWith(625) }, promotions)
        assertTrue(out.isEmpty())
        assertTrue(promotions.isEmpty())
    }

    @Test
    fun `text_free band candidate with cover is promoted`() {
        val out = run(rawOf(0.40f, label = TEXT_FREE), { maskWith(625) })
        assertEquals(1, out.size)
        assertEquals("text_free", out[0].label)
    }

    @Test
    fun `promoted candidate overlapping a kept same-label region is suppressed`() {
        val promotions = mutableListOf<Pair<DetectedRegion, Float>>()
        val out = run(rawOf(0.75f, 0.40f), { maskWith(625) }, promotions)
        assertEquals(1, out.size)
        assertEquals(0.75f, out[0].score, 0.0f)
        assertTrue(promotions.isEmpty())
    }

    @Test
    fun `promoted candidate clear of kept regions is kept alongside them`() {
        val mask = maskWith(400, x1 = 60, y1 = 60, x2 = 80, y2 = 80)
        val out = run(rawBoxed(BOX_PX to 0.75f, BOX2_PX to 0.40f), { mask })
        assertEquals(2, out.size)
    }

    @Test
    fun `mask provider is invoked at most once across band candidates`() {
        var calls = 0
        val out = run(rawOf(0.40f, 0.42f, 0.35f), { calls++; maskWith(625) })
        // Three paired queries over one box: one segmentation, one surviving region.
        assertEquals(1, out.size)
        assertEquals(1, calls)
    }
}
