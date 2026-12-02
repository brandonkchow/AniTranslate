package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.pipeline.wipe.CtdLetterMask
import com.example.pipeline.wipe.MaskWiper
import com.example.pipeline.wipe.WipeGate
import com.example.pipeline.wipe.WipeTier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shipped wipe seam: [MaskWiper.wipeBubblesWithDecisions] end to
 * end, bitmap in, bitmap out. A threaded letter mask stands in for the
 * segmentation (as in MaskWiperReuseTest), so no model is needed; the
 * tier is pinned to Standard so the fill is the deterministic
 * nearest-survivor composite. Each test names the loop it kills:
 * deleting that loop turns it red.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class WipeSeamTest {

    private val white = Color.WHITE
    private val black = Color.BLACK
    private val w = 100
    private val h = 100

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    /** White page with a 1px dark wall rect at 10..89 on every side. */
    private fun walledPage(): IntArray {
        val px = IntArray(w * h) { white }
        for (x in 10..89) {
            px[10 * w + x] = black
            px[89 * w + x] = black
        }
        for (y in 10..89) {
            px[y * w + 10] = black
            px[y * w + 89] = black
        }
        return px
    }

    private fun fill(px: IntArray, x1: Int, y1: Int, x2: Int, y2: Int) {
        for (y in y1 until y2) for (x in x1 until x2) px[y * w + x] = black
    }

    private fun segCovering(x1: Int, y1: Int, x2: Int, y2: Int): BooleanArray {
        val seg = BooleanArray(w * h)
        for (y in y1 until y2) for (x in x1 until x2) seg[y * w + x] = true
        return seg
    }

    private fun wipe(
        src: Bitmap,
        bubbles: List<Bubble>,
        seg: BooleanArray
    ): MaskWiper.WipeResult? = runBlocking {
        MaskWiper.wipeBubblesWithDecisions(
            context(), src, bubbles,
            tierOverride = WipeTier.STANDARD,
            reuseLetterMask = CtdLetterMask(seg, w, h)
        )
    }

    @Test
    fun widenedUncoveredInkIsErasedInOutput() {
        // Kills the widen-apply loop: without it the mask-missed
        // letters survive in the output bitmap.
        // Letters 30..69 x 40..59 (800px, art-scaled at 40px wide so
        // the glyph safety net leaves them alone); the mask covers
        // cols 30..51, the field shape of a half-missed shout.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val src = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))

        val result = wipe(src, listOf(unit), segCovering(30, 40, 52, 60))
        assertNotNull(result)
        result!!
        val decision = result.decisions.single { it.unitId == 7 }
        assertTrue("half-masked unit must widen: $decision", decision is WipeGate.UnitWipe.Widened)

        val out = result.bitmap
        assertEquals("covered letters must be wiped", white, out.getPixel(35, 50))
        assertEquals("uncovered letters must be wiped by the widened rect", white, out.getPixel(65, 50))
    }

    @Test
    fun residueAboveCapWidensEndToEnd() {
        // Kills the enclosure-map build condition: the unit clears the
        // cover fraction (98.1%) but leaves 15 uncovered pixels, so the
        // map must still be built for the widen path. Without it the
        // unit flags unrenderable and its residue survives untouched.
        // The cleared 7x5 hole shrinks under the 2px mask dilation to
        // a 5x3 = 15px survivor; a smaller hole would dilate shut and
        // clear the cap by accident.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val src = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val seg = segCovering(30, 40, 70, 60)
        for (y in 40 until 45) for (x in 63 until 70) seg[y * w + x] = false

        val result = wipe(src, listOf(unit), seg)
        assertNotNull(result)
        result!!
        val decision = result.decisions.single { it.unitId == 7 }
        assertTrue("15 uncovered pixels must widen end to end: $decision", decision is WipeGate.UnitWipe.Widened)
        assertEquals("residue must be wiped by the widened rect", white, result.bitmap.getPixel(67, 41))
    }

    @Test
    fun flaggedUnitKeepsPixelsBitIdentical() {
        // Kills the unrenderable erase-clearing loop: unit 2's box
        // overlaps unit 1's erase region (x 50..60), so without the
        // clearing its letters there would be wiped.
        // Unit 1 letters 30..47 x 40..59, fully masked. Unit 2 letters
        // 52..83 x 40..59 inside the balloon plus 92..95 x 40..59 on
        // open paper outside, so unit 2 flags unrenderable.
        val px = walledPage()
        fill(px, 30, 40, 48, 60)
        fill(px, 52, 40, 84, 60)
        fill(px, 92, 40, 96, 60)
        val src = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val before = IntArray(w * h)
        src.getPixels(before, 0, w, 0, 0, w, h)
        val a = Bubble(1, "text", listOf(0.20f, 0.30f, 0.60f, 0.70f))
        val b = Bubble(2, "text", listOf(0.50f, 0.30f, 1.00f, 0.70f))

        val result = wipe(src, listOf(a, b), segCovering(30, 40, 58, 60))
        assertNotNull(result)
        result!!
        val da = result.decisions.single { it.unitId == 1 }
        val db = result.decisions.single { it.unitId == 2 }
        assertTrue("unit 1 is fully masked: $da", da is WipeGate.UnitWipe.AsMasked)
        assertTrue("unit 2 letters leave the balloon, must flag: $db", db is WipeGate.UnitWipe.Unrenderable)

        val out = result.bitmap
        val after = IntArray(w * h)
        out.getPixels(after, 0, w, 0, 0, w, h)
        var changed = 0
        for (y in 30 until 70) for (x in 50 until 100) {
            if (before[y * w + x] != after[y * w + x]) changed++
        }
        assertEquals("flagged unit must keep every pixel in its box", 0, changed)
        assertEquals("kept unit must keep its letters", black, out.getPixel(55, 50))
        assertEquals("wiped unit must lose its letters", white, out.getPixel(35, 50))
    }
}
