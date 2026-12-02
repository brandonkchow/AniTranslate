package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.pipeline.wipe.CtdLetterMask
import com.example.pipeline.wipe.CtdModelManager
import com.example.pipeline.wipe.MaskWiper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The wipe stage must reuse the detection-time letter mask instead of running
 * the segmentation a second time. No model file is present in this
 * environment, so a successful wipe proves the reuse path never touched the
 * model: the segment path would return null and fail the page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MaskWiperReuseTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    /** White page with a black ink block exactly inside the bubble box. */
    private fun testBitmap(w: Int = 64, h: Int = 48): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        for (y in h / 4 until 3 * h / 4) {
            for (x in w / 4 until 3 * w / 4) {
                bmp.setPixel(x, y, Color.BLACK)
            }
        }
        return bmp
    }

    private fun bubble() = Bubble(
        id = 1,
        text = "x",
        box = listOf(0.25f, 0.25f, 0.75f, 0.75f)
    )

    @Test
    fun `wipe with threaded mask succeeds without a downloaded model`() = runBlocking {
        val ctx = context()
        assertFalse(CtdModelManager.getInstance(ctx).isDownloaded)
        val src = testBitmap()
        val out = MaskWiper.wipeBubbles(
            ctx, src, listOf(bubble()),
            reuseLetterMask = CtdLetterMask(BooleanArray(64 * 48) { true }, 64, 48)
        )
        assertNotNull(out)
        assertEquals(64, out!!.width)
        assertEquals(48, out.height)
        assertEquals(Color.WHITE, out.getPixel(32, 24))
    }

    @Test
    fun `wipe resamples a threaded mask from another resolution`() = runBlocking {
        val ctx = context()
        assertFalse(CtdModelManager.getInstance(ctx).isDownloaded)
        val src = testBitmap()
        val out = MaskWiper.wipeBubbles(
            ctx, src, listOf(bubble()),
            reuseLetterMask = CtdLetterMask(BooleanArray(32 * 24) { true }, 32, 24)
        )
        assertNotNull(out)
        assertEquals(Color.WHITE, out!!.getPixel(32, 24))
    }
}
