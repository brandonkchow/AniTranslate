package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.pipeline.typeset.Typesetter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Label sidecar round-trip and note rendering: a translated diagram label
 * typesets as an adjacent note, its own pixels stay bit-identical, and paint
 * never lands outside the decided note rect.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class LabelNoteTest {

    private fun whiteBitmap(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        return bmp
    }

    private fun typeset(bmp: Bitmap, bubbles: List<Bubble>): Typesetter.TypesetResult {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return runBlocking { Typesetter.typesetBubbles(context, bmp, bubbles) }
    }

    /** Non-white pixel count inside the normalized [box]. */
    private fun inkInBox(bmp: Bitmap, box: List<Float>): Int {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val x1 = (box[0] * w).toInt().coerceIn(0, w)
        val y1 = (box[1] * h).toInt().coerceIn(0, h)
        val x2 = (box[2] * w).toInt().coerceIn(0, w)
        val y2 = (box[3] * h).toInt().coerceIn(0, h)
        var ink = 0
        for (y in y1 until y2) for (x in x1 until x2) {
            if (px[y * w + x] != Color.WHITE) ink++
        }
        return ink
    }

    /** Every non-white pixel must sit inside [rect] (page pixels). */
    private fun inkOutsideRect(bmp: Bitmap, rect: Typesetter.PlacedRect): Int {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        var outside = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (px[y * w + x] == Color.WHITE) continue
            val inside = x + 0.5f >= rect.left && x + 0.5f <= rect.right &&
                y + 0.5f >= rect.top && y + 0.5f <= rect.bottom
            if (!inside) outside++
        }
        return outside
    }

    @Test
    fun `label class round-trips through sidecar json and stays translatable`() {
        val original = listOf(
            Bubble(
                4, "外と内", listOf(0.5f, 0.5f, 0.6f, 0.54f),
                vertical = false, translated = "Outside and inside",
                type = "floating", textClass = TextClass.LABEL
            )
        )
        val parsed = Bubble.parseListFromJson(Bubble.listToJsonString(original))
        assertEquals(1, parsed.size)
        assertEquals(TextClass.LABEL, parsed[0].textClass)
        assertEquals("Outside and inside", parsed[0].translated)
        assertFalse("LABEL units are translated, never skipped", parsed[0].isNonBalloon)
    }

    @Test
    fun `translated label typesets as an adjacent note and keeps its own pixels`() {
        val box = listOf(0.30f, 0.40f, 0.50f, 0.46f)
        val label = Bubble(
            1, "中空の餌", box,
            vertical = false, translated = "Hollow bait",
            type = "floating", textClass = TextClass.LABEL
        )
        val bmp = whiteBitmap(800, 800)
        val result = typeset(bmp, listOf(label))

        val outcome = result.outcomes.getValue(1)
        assertFalse("placed note must not be reported", outcome.reported)
        assertNotNull(outcome.rect)
        val note = outcome.rect!!
        // Above the label by default, adjacent, never touching its pixels.
        assertTrue("note must sit above the label ($note)", note.bottom <= 0.40f * 800)
        val labelRect = Typesetter.PlacedRect(0.30f * 800, 0.40f * 800, 0.50f * 800, 0.46f * 800)
        assertFalse("note must never overlap the label box ($note)", note.intersects(labelRect))

        assertEquals("label pixels must stay bit-identical", 0, inkInBox(result.bitmap, box))
        assertTrue("note rect must carry paint", inkInBox(result.bitmap, listOf(
            note.left / 800f, note.top / 800f, note.right / 800f, note.bottom / 800f
        )) > 0)
        assertEquals("nothing may paint outside the note rect", 0, inkOutsideRect(result.bitmap, note))
    }

    @Test
    fun `blank translation reports a zero-size outcome unlike a placed note`() {
        val box = listOf(0.30f, 0.40f, 0.50f, 0.46f)
        val blank = Bubble(
            1, "中空の餌", box,
            vertical = false, translated = "",
            type = "floating", textClass = TextClass.LABEL
        )
        val blankOutcome = typeset(whiteBitmap(800, 800), listOf(blank)).outcomes.getValue(1)
        assertTrue(blankOutcome.reported)
        assertEquals(null, blankOutcome.rect)
        assertEquals(0f, blankOutcome.fontSizePx, 0.001f)

        val translated = blank.copy(translated = "Hollow bait")
        val placed = typeset(whiteBitmap(800, 800), listOf(translated)).outcomes.getValue(1)
        assertNotNull(placed.rect)
        assertTrue(placed.fontSizePx >= placed.minReadablePx)
    }

    @Test
    fun `label without translation paints nothing`() {
        val box = listOf(0.30f, 0.40f, 0.50f, 0.46f)
        val label = Bubble(
            1, "中空の餌", box,
            vertical = false, translated = "",
            type = "floating", textClass = TextClass.LABEL
        )
        val bmp = whiteBitmap(800, 800)
        val result = typeset(bmp, listOf(label))

        val outcome = result.outcomes.getValue(1)
        assertTrue("untranslated label must be reported, never painted", outcome.reported)
        val px = IntArray(800 * 800)
        result.bitmap.getPixels(px, 0, 800, 0, 0, 800, 800)
        assertTrue("no paint anywhere", px.all { it == Color.WHITE })
    }
}
