package com.example

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.pipeline.typeset.Typesetter
import com.example.pipeline.wipe.EnclosureMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class TypesetterEnclosureRobolectricTest {

    @Test
    fun `typesetBubbles fits to enclosure interior when present and names unclipped units`() {
        val w = 400
        val h = 400
        val lum = FloatArray(w * h) { 0.1f }
        // Closed white enclosure at x=50..250, y=50..250 (201x201) with interior ink
        for (y in 50..250) {
            for (x in 50..250) {
                lum[y * w + x] = 0.95f
            }
        }
        for (y in 120..160) {
            for (x in 140..150) {
                lum[y * w + x] = 0.05f
            }
        }
        val encMap = EnclosureMap.build(lum, w, h)
        assertEquals(1, encMap.enclosures.size)

        // Unit 1 has a tight detector box [0.20, 0.20, 0.45, 0.45] (100x100) inside the larger 201x201 enclosure.
        // Unit 2 sits on dark background [0.75, 0.75, 0.95, 0.95] with no enclosure.
        val b1 = Bubble(
            id = 1,
            text = "あ",
            translated = "What are you doing right now?!",
            box = listOf(0.20f, 0.20f, 0.45f, 0.45f),
            type = "bubble",
            fontSizeSp = 18f
        )
        val b2 = Bubble(
            id = 2,
            text = "い",
            translated = "Hey!",
            box = listOf(0.75f, 0.75f, 0.95f, 0.95f),
            type = "bubble",
            fontSizeSp = 18f
        )

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

        val rectOnly = runBlocking { Typesetter.typesetBubbles(ctx, bmp, listOf(b1, b2)) }
        val withEnc = runBlocking { Typesetter.typesetBubbles(ctx, bmp, listOf(b1, b2), enclosureMap = encMap) }

        val rectSize1 = rectOnly.outcomes[1]!!.fontSizePx
        val encSize1 = withEnc.outcomes[1]!!.fontSizePx
        assertTrue(
            "enclosure (201x201) should allow larger or equal font size than tight 100x100 detector box: rect=$rectSize1 enc=$encSize1",
            encSize1 > rectSize1
        )
        assertEquals(listOf(2), withEnc.unclippedUnitIds)
    }
}
