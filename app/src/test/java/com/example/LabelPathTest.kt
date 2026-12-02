package com.example

import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.pipeline.PagePipeline
import com.example.pipeline.detect.LabelCandidates
import com.example.pipeline.typeset.LabelNotes
import com.example.pipeline.typeset.Typesetter
import com.example.pipeline.wipe.EnclosureMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for the diagram-label path: label candidates derived from
 * letter-mask components the detector never boxed, adjacent note placement,
 * and the wipe wiring seam that keeps label pixels bit-identical.
 */
class LabelPathTest {

    private companion object {
        const val W = 200
        const val H = 200
    }

    private fun blankMask(): BooleanArray = BooleanArray(W * H)

    private fun fill(mask: BooleanArray, x1: Int, y1: Int, x2: Int, y2: Int) {
        for (y in y1 until y2) for (x in x1 until x2) mask[y * W + x] = true
    }

    /** Two small horizontal glyph blocks with a narrow gap: one label-like cluster. */
    private fun labelMask(): BooleanArray = blankMask().also {
        fill(it, 40, 60, 52, 68)
        fill(it, 56, 60, 68, 68)
    }

    private fun derive(
        mask: BooleanArray,
        units: List<List<Float>> = emptyList(),
        enclosures: List<EnclosureMap.Enclosure> = emptyList()
    ): List<List<Float>> = LabelCandidates.derive(mask, W, H, units, enclosures)

    // ---- Candidate derivation ----

    @Test
    fun `label-like cluster outside every unit yields one candidate`() {
        val out = derive(labelMask())
        assertEquals(1, out.size)
        val box = out.single()
        assertEquals(0.20f, box[0], 0.001f)
        assertEquals(0.30f, box[1], 0.001f)
        assertEquals(0.345f, box[2], 0.001f)
        assertEquals(0.34f, box[3], 0.001f)
    }

    @Test
    fun `tall dialogue column yields no candidate`() {
        val mask = blankMask().also {
            fill(it, 100, 20, 108, 36)
            fill(it, 100, 40, 108, 56)
            fill(it, 100, 60, 108, 76)
        }
        assertTrue(derive(mask).isEmpty())
    }

    @Test
    fun `large sfx block yields no candidate`() {
        val mask = blankMask().also {
            fill(it, 20, 100, 60, 124)
        }
        assertTrue(derive(mask).isEmpty())
    }

    @Test
    fun `cluster covered by an existing unit yields no candidate`() {
        val covering = listOf(listOf(0.10f, 0.20f, 0.50f, 0.50f))
        assertTrue(derive(labelMask(), units = covering).isEmpty())
    }

    @Test
    fun `cluster inside an enclosure yields no candidate`() {
        val enclosure = EnclosureMap.Enclosure(
            id = 1,
            area = 1000,
            pixelBounds = intArrayOf(20, 40, 100, 100),
            normalizedBounds = listOf(0.10f, 0.20f, 0.50f, 0.50f)
        )
        assertTrue(derive(labelMask(), enclosures = listOf(enclosure)).isEmpty())
    }

    @Test
    fun `speckle line yields no candidate`() {
        val mask = blankMask().also {
            fill(it, 10, 10, 13, 11)
        }
        assertTrue(derive(mask).isEmpty())
    }

    @Test
    fun `empty mask yields no candidate`() {
        assertTrue(derive(blankMask()).isEmpty())
    }

    @Test
    fun `wrong-sized mask fails closed`() {
        assertTrue(LabelCandidates.derive(BooleanArray(10) { true }, W, H, emptyList()).isEmpty())
    }

    // ---- Note placement ----

    @Test
    fun `note sits above the label by default`() {
        val label = Typesetter.PlacedRect(300f, 400f, 500f, 460f)
        val note = LabelNotes.placeNote(
            label = label, noteWidth = 160f, noteHeight = 50f,
            pageWidth = 800f, pageHeight = 800f, obstacles = listOf(label), gap = 8f
        )
        assertNotNull(note)
        assertEquals(Typesetter.PlacedRect(320f, 342f, 480f, 392f), note)
    }

    @Test
    fun `note falls below when above would leave the page`() {
        val label = Typesetter.PlacedRect(300f, 10f, 500f, 70f)
        val note = LabelNotes.placeNote(
            label = label, noteWidth = 160f, noteHeight = 50f,
            pageWidth = 800f, pageHeight = 800f, obstacles = listOf(label), gap = 8f
        )
        assertNotNull(note)
        assertEquals(Typesetter.PlacedRect(320f, 78f, 480f, 128f), note)
    }

    @Test
    fun `note uses the gutter when above and below are blocked`() {
        val label = Typesetter.PlacedRect(300f, 400f, 500f, 460f)
        val obstacles = listOf(
            label,
            Typesetter.PlacedRect(200f, 300f, 600f, 395f),
            Typesetter.PlacedRect(200f, 465f, 600f, 560f)
        )
        val note = LabelNotes.placeNote(
            label = label, noteWidth = 160f, noteHeight = 50f,
            pageWidth = 800f, pageHeight = 800f, obstacles = obstacles, gap = 8f
        )
        assertNotNull(note)
        assertEquals(Typesetter.PlacedRect(508f, 405f, 668f, 455f), note)
        assertFalse(note!!.intersects(label))
    }

    @Test
    fun `note is refused when every candidate is blocked`() {
        val label = Typesetter.PlacedRect(300f, 400f, 500f, 460f)
        val obstacles = listOf(
            label,
            Typesetter.PlacedRect(200f, 300f, 600f, 395f),
            Typesetter.PlacedRect(200f, 465f, 600f, 560f),
            Typesetter.PlacedRect(505f, 350f, 700f, 510f),
            Typesetter.PlacedRect(100f, 350f, 295f, 510f)
        )
        assertNull(
            LabelNotes.placeNote(
                label = label, noteWidth = 160f, noteHeight = 50f,
                pageWidth = 800f, pageHeight = 800f, obstacles = obstacles, gap = 8f
            )
        )
    }

    // ---- Wipe wiring seam ----

    @Test
    fun `wipe input excludes labels and keeps every other class`() {
        val units = listOf(
            Bubble(1, "speech", listOf(0.1f, 0.1f, 0.3f, 0.3f), textClass = TextClass.DIALOGUE),
            Bubble(2, "card", listOf(0.5f, 0.1f, 0.7f, 0.2f), textClass = TextClass.INFO),
            Bubble(3, "sfx", listOf(0.1f, 0.5f, 0.2f, 0.6f), textClass = TextClass.SKIP),
            Bubble(
                4, "diagram", listOf(0.5f, 0.5f, 0.6f, 0.54f),
                vertical = false, type = "floating", textClass = TextClass.LABEL
            )
        )
        val wipeInput = PagePipeline.wipeUnits(units)
        assertEquals(listOf(1, 2, 3), wipeInput.map { it.id })
        assertTrue(wipeInput.none { it.textClass == TextClass.LABEL })
    }
}
