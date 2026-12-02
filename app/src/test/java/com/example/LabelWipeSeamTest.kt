package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.pipeline.wipe.CtdLetterMask
import com.example.pipeline.wipe.MaskWiper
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
 * The label wipe invariant at the [MaskWiper] seam: a diagram label that
 * reaches the wipe directly — the editor re-render path — keeps its
 * original pixels bit-identical and takes no wipe decision entry, while a
 * sibling dialogue unit on the same page still wipes. The label box holds
 * stroke ink plus a speck, fully covered by the threaded letter mask, so a
 * wipe would visibly destroy it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class LabelWipeSeamTest {

    private val white = Color.WHITE
    private val black = Color.BLACK
    private val w = 100
    private val h = 100

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun labelUnit() = Bubble(
        5, "diagram", listOf(0.20f, 0.30f, 0.50f, 0.50f),
        vertical = false, type = "floating", textClass = TextClass.LABEL
    )

    private fun dialogueUnit() = Bubble(6, "speech", listOf(0.55f, 0.30f, 0.85f, 0.50f))

    /** White page: stroke ink in the label box, two bars in the dialogue box. */
    private fun inkedPage(): IntArray {
        val px = IntArray(w * h) { white }
        fun fill(x1: Int, y1: Int, x2: Int, y2: Int) {
            for (y in y1 until y2) for (x in x1 until x2) px[y * w + x] = black
        }
        fill(24, 34, 30, 42)
        fill(33, 34, 39, 42)
        fill(42, 34, 46, 38)
        fill(35, 44, 37, 46)
        fill(60, 34, 70, 42)
        fill(73, 34, 80, 42)
        return px
    }

    private fun segCovering(x1: Int, y1: Int, x2: Int, y2: Int, seg: BooleanArray) {
        for (y in y1 until y2) for (x in x1 until x2) seg[y * w + x] = true
    }

    private fun wipe(src: Bitmap, bubbles: List<Bubble>): MaskWiper.WipeResult? = runBlocking {
        val seg = BooleanArray(w * h)
        segCovering(22, 32, 48, 48, seg)
        segCovering(58, 32, 82, 48, seg)
        MaskWiper.wipeBubblesWithDecisions(
            context(), src, bubbles,
            tierOverride = WipeTier.STANDARD,
            reuseLetterMask = CtdLetterMask(seg, w, h)
        )
    }

    @Test
    fun `label pixels stay bit-identical while a sibling dialogue wipes`() {
        val px = inkedPage()
        val src = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val result = wipe(src, listOf(labelUnit(), dialogueUnit()))
        assertNotNull(result)
        result!!

        val after = IntArray(w * h)
        result.bitmap.getPixels(after, 0, w, 0, 0, w, h)
        var changed = 0
        for (y in 30 until 50) for (x in 20 until 50) {
            if (px[y * w + x] != after[y * w + x]) changed++
        }
        assertEquals("every label-box pixel must survive the wipe", 0, changed)
        assertEquals("label stroke ink must survive", black, result.bitmap.getPixel(25, 38))
        assertEquals("dialogue ink must still wipe", white, result.bitmap.getPixel(65, 38))
    }

    @Test
    fun `label units take no wipe decision entry`() {
        val src = Bitmap.createBitmap(inkedPage(), w, h, Bitmap.Config.ARGB_8888)
        val result = wipe(src, listOf(labelUnit(), dialogueUnit()))
        assertNotNull(result)
        result!!
        assertTrue(
            "label must have no wipe decision, was ${result.decisions}",
            result.decisions.none { it.unitId == 5 }
        )
        assertTrue(
            "sibling dialogue keeps its decision",
            result.decisions.any { it.unitId == 6 }
        )
    }
}
