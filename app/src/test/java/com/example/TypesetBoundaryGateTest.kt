package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import androidx.test.core.app.ApplicationProvider
import com.example.data.models.Bubble
import com.example.pipeline.typeset.Typesetter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Boundary gate falsifiers: English must stay inside its own unit's
 * enclosure, must never overlap a neighbour unit's placed text, must
 * occupy a large bubble sensibly, and must be reported (not painted
 * outside) when it cannot fit.
 *
 * Each test asserts placed rects / painted pixels, not just sizes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class TypesetBoundaryGateTest {

    private fun whiteBitmap(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        return bmp
    }

    /** Coordinates of non-white pixels inside [box] (normalised). */
    private fun inkInBox(bmp: Bitmap, box: List<Float>): Set<Int> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val x1 = (box[0] * w).toInt().coerceIn(0, w)
        val y1 = (box[1] * h).toInt().coerceIn(0, h)
        val x2 = (box[2] * w).toInt().coerceIn(0, w)
        val y2 = (box[3] * h).toInt().coerceIn(0, h)
        val out = mutableSetOf<Int>()
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                if (px[y * w + x] != Color.WHITE) out += y * w + x
            }
        }
        return out
    }

    private fun typeset(bmp: Bitmap, bubbles: List<Bubble>): Typesetter.TypesetResult {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return runBlocking { Typesetter.typesetBubbles(context, bmp, bubbles) }
    }

    /** Page-wide ink coordinates. */
    private fun inkOnPage(bmp: Bitmap): Set<Int> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = mutableSetOf<Int>()
        for (i in px.indices) {
            if (px[i] != Color.WHITE) out += i
        }
        return out
    }

    /** Erode [ink] by a 2px Chebyshev margin so edge antialiasing cannot flake the test. */
    private fun erode2(ink: Set<Int>, w: Int, h: Int): Set<Int> {
        val out = mutableSetOf<Int>()
        for (p in ink) {
            val x = p % w
            val y = p / w
            var ok = true
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h || (ny * w + nx) !in ink) {
                        ok = false
                        break
                    }
                }
                if (!ok) break
            }
            if (ok) out += p
        }
        return out
    }

    @Test
    fun `neighbour overlap shrinks or reports the second unit instead of painting over the first`() {
        // Two narrow units stacked vertically with an overlap sliver;
        // each text fills its own box, so the preferred centred blocks
        // collide in the sliver. The gate must shrink the second unit
        // until its block clears the first, or report it — never paint
        // one unit's text over the other's.
        val box1 = listOf(0.10f, 0.05f, 0.20f, 0.20f)
        val box2 = listOf(0.10f, 0.14f, 0.20f, 0.29f)
        val text1 = "The old guardian beast of the shrine woke from its long slumber at dawn."
        val text2 = "Every villager carried paper lanterns up the stone steps to greet it."
        val unit1 = Bubble(1, "text one", box1, true, text1, 14f, true, "bubble")
        val unit2 = Bubble(2, "text two", box2, true, text2, 14f, true, "bubble")

        val solo1 = typeset(whiteBitmap(1000, 1000), listOf(unit1))
        val solo1Ink = inkOnPage(solo1.bitmap)
        val diag1 = solo1.outcomes.getValue(1)
        assertTrue(
            "DIAG size=${diag1.fontSizePx} phase=${diag1.phase} hyph=${diag1.hyphenated} " +
                "reported=${diag1.reported} rect=${diag1.rect} ink=${solo1Ink.size} " +
                "minRead=${diag1.minReadablePx}",
            solo1Ink.isNotEmpty()
        )

        val solo2 = typeset(whiteBitmap(1000, 1000), listOf(unit2))
        val soloSize = solo2.outcomes.getValue(2).fontSizePx

        val duo = typeset(whiteBitmap(1000, 1000), listOf(unit1, unit2))
        val duoSize = duo.outcomes.getValue(2).fontSizePx
        val duoInk = inkOnPage(duo.bitmap)

        // Behavioural core, pre-gate API: pixels the duo run adds over
        // the unit-1 solo run are unit 2's paint; none of it may land
        // on unit 1's text core.
        val added = duoInk - solo1Ink
        val core = erode2(solo1Ink, 1000, 1000)
        val collision = added.intersect(core)
        assertTrue(
            "unit 2 must not paint over unit 1's text " +
                "(added=${added.size}, core=${core.size}, collision=${collision.size})",
            collision.isEmpty()
        )
        assertTrue(
            "unit 2 must shrink below its solo size ($soloSize) when its neighbour is present (duo=$duoSize)",
            duoSize < soloSize
        )

        // Rect-level stand-in: placed blocks of distinct units never
        // intersect, and every painted block stays inside its own box.
        val outcome1 = duo.outcomes.getValue(1)
        val outcome2 = duo.outcomes.getValue(2)
        assertFalse("unit 1 paints", outcome1.reported)
        assertNotNull(outcome1.rect)
        if (outcome2.reported) {
            assertNull(outcome2.rect)
            assertTrue(
                "reported unit 2 must leave its box blank",
                inkInBox(duo.bitmap, box2).isEmpty()
            )
        } else {
            assertNotNull(outcome2.rect)
            val rect1 = outcome1.rect!!
            val rect2 = outcome2.rect!!
            assertFalse("placed blocks must not intersect ($rect1 vs $rect2)", rect1.intersects(rect2))
            assertTrue("unit 1 block must stay in its box: $rect1", rect1.inside(100f, 50f, 200f, 200f))
            assertTrue("unit 2 block must stay in its box: $rect2", rect2.inside(100f, 140f, 200f, 290f))
        }
    }

    @Test
    fun `a restored neighbour is an obstacle and is never painted over`() {
        // Unit 2 is restored (its original text is preserved, never drawn
        // over). Unit 1's placed block must clear unit 2's box, halo
        // included, or unit 1 is reported instead of painting.
        val box1 = listOf(0.10f, 0.05f, 0.20f, 0.20f)
        val box2 = listOf(0.10f, 0.14f, 0.20f, 0.29f)
        val unit1 = Bubble(1, "text one", box1, true,
            "The old guardian beast of the shrine woke from its long slumber at dawn.", 14f, true, "bubble")
        val unit2 = Bubble(2, "text two", box2, true, "", 14f, true, "bubble",
            com.example.data.models.TextClass.DIALOGUE, com.example.data.models.UnitState.RESTORED)

        val duo = typeset(whiteBitmap(1000, 1000), listOf(unit1, unit2))
        val outcome1 = duo.outcomes.getValue(1)
        if (outcome1.reported) {
            assertNull(outcome1.rect)
        } else {
            val rect = outcome1.rect!!
            val restored = Typesetter.PlacedRect(100f, 140f, 200f, 290f)
            assertFalse(
                "painted block incl. halo must clear the restored box ($rect)",
                rect.inflated(Typesetter.haloMargin(outcome1.fontSizePx, 1.0f)).intersects(restored)
            )
        }
        // Nothing at all is painted inside the restored unit's box.
        assertTrue(inkInBox(duo.bitmap, box2).isEmpty())
    }

    @Test
    fun `text that cannot fit at the readable floor leaves its box blank instead of painting micro text`() {
        val box = listOf(0.40f, 0.40f, 0.50f, 0.50f)
        val longText = "The ancient chronicle of the mountain shrine records every festival, " +
            "every lantern lighting, every procession up the winding stone steps, " +
            "every prayer whispered at dawn, every drum beaten at dusk, every bell " +
            "rung across the valley, every offering carried by hand, every song sung " +
            "beneath the paper moon, and every promise kept through winter snow."
        assertTrue("test premise: text must be long", longText.length > 300)
        val unit = Bubble(1, "long text", box, true, longText, 14f, true, "bubble")

        val result = typeset(whiteBitmap(1000, 1000), listOf(unit))
        val bmp = result.bitmap
        val outcome = result.outcomes.getValue(1)
        assertTrue(
            "test premise: layout must sit below the readable floor " +
                "(size=${outcome.fontSizePx}, floor=${outcome.minReadablePx})",
            outcome.fontSizePx < outcome.minReadablePx
        )
        val ink = inkInBox(bmp, box)
        assertTrue("unfittable text must leave its box blank, found ${ink.size} ink pixels", ink.isEmpty())
        assertTrue("unfittable unit must yield a reported outcome", outcome.reported)
        assertNull("reported unit places no rect", outcome.rect)
    }

    @Test
    fun `short text in a large box reaches the occupancy floor instead of staying tiny`() {
        val box = listOf(0.10f, 0.10f, 0.90f, 0.60f)
        val unit = Bubble(1, "short text", box, true, "Hello there", 14f, true, "bubble")
        var occupancy = -1.0
        Typesetter.onLayoutDecided = { _, _, _, _, _, _, _, _, occ -> occupancy = occ }
        val result = try {
            typeset(whiteBitmap(1000, 1000), listOf(unit))
        } finally {
            Typesetter.onLayoutDecided = null
        }
        assertTrue("layout decision must fire", occupancy >= 0.0)
        assertTrue(
            "short text in a large box must reach the 0.20 occupancy floor (was $occupancy)",
            occupancy >= 0.20
        )
        // Rect-level stand-in: the grown block reaches the floor inside
        // its own box, whole-word, without hyphenation.
        val outcome = result.outcomes.getValue(1)
        assertFalse(outcome.reported)
        assertNotNull(outcome.rect)
        val rect = outcome.rect!!
        assertTrue("grown block must stay in its box: $rect", rect.inside(100f, 100f, 900f, 600f))
        val grownArea = 720f * 450f // 90% grown interior of the 800x500 box
        assertTrue(
            "rect occupancy must reach the floor (was ${rect.area / grownArea})",
            rect.area / grownArea >= 0.20
        )
        assertFalse("occupancy growth must stay whole-word", outcome.hyphenated)
        assertTrue("phase=${outcome.phase}", outcome.phase == "shrink" || outcome.phase == "grow")
    }

    @Test
    fun `normal unit layout is unchanged`() {
        // Page-06 unit 1 in its real geometry: a normal long line in a
        // roomy balloon. Recorded pre-gate decision is the control.
        val box = listOf(0.75104606f, 0.0006120205f, 0.9454278f, 0.18918839f)
        val unit = Bubble(
            1, "unit one", box, true,
            "No, this is, you know! It's definitely some famous cow!", 14f, true, "bubble"
        )
        var lines: List<String> = emptyList()
        var size = -1f
        var phase = ""
        Typesetter.onLayoutDecided = { _, _, _, l, _, s, p, _, _ ->
            lines = l
            size = s
            phase = p
        }
        try {
            typeset(whiteBitmap(800, 1184), listOf(unit))
        } finally {
            Typesetter.onLayoutDecided = null
        }
        assertEquals(
            listOf("No, this is,", "you know!", "It's definitely", "some", "famous cow!"),
            lines
        )
        assertEquals(20.980305f, size, 0.0001f)
        assertEquals("shrink", phase)
    }

    @Test
    fun `placed rect intersection is strict positive-area overlap`() {
        val a = Typesetter.PlacedRect(0f, 0f, 10f, 10f)
        assertTrue(a.intersects(Typesetter.PlacedRect(5f, 5f, 15f, 15f)))
        assertFalse(a.intersects(Typesetter.PlacedRect(10f, 0f, 20f, 10f)))
        assertFalse(a.intersects(Typesetter.PlacedRect(20f, 20f, 30f, 30f)))
        assertTrue(a.inside(0f, 0f, 10f, 10f))
        assertFalse(a.inside(0f, 0f, 9f, 10f))
        assertEquals(100f, a.area, 0.001f)
    }

    @Test
    fun `occupancy boost only grows cap-limited whole-word layouts`() {
        val typeface = Typeface.DEFAULT
        // Roomy box, short text: the search hits its ceiling below the
        // floor, so the boost grows it whole-word up to the floor.
        val roomy = Typesetter.calculateBestLayout(
            text = "Hello there",
            availableWidth = 700,
            availableHeight = 400f,
            grownWidth = 720,
            grownHeight = 450f,
            maxSizePx = 18.2f,
            minSizePx = 9f,
            typeface = typeface,
            maxLines = 4
        )
        val grown = Typesetter.boostForOccupancy(
            text = "Hello there",
            availableWidth = 700,
            availableHeight = 400f,
            grownWidth = 720,
            grownHeight = 450f,
            choice = roomy,
            maxSizePx = 18.2f,
            typeface = typeface,
            maxLines = 4,
            isShout = false
        )
        assertTrue("boost must grow the size", grown.paint.textSize > roomy.paint.textSize)
        assertTrue(
            "boost must reach the floor",
            Typesetter.occupancyOf(grown, 720, 450f) >= 0.20
        )
        assertFalse(grown.hyphenated)

        // Narrow box, long word: the box holds the size below the
        // ceiling, so the boost must leave the layout untouched.
        val tight = Typesetter.calculateBestLayout(
            text = "Antidisestablishmentarianism forever",
            availableWidth = 60,
            availableHeight = 300f,
            grownWidth = 70,
            grownHeight = 320f,
            maxSizePx = 30f,
            minSizePx = 12f,
            typeface = typeface,
            maxLines = 10
        )
        val same = Typesetter.boostForOccupancy(
            text = "Antidisestablishmentarianism forever",
            availableWidth = 60,
            availableHeight = 300f,
            grownWidth = 70,
            grownHeight = 320f,
            choice = tight,
            maxSizePx = 30f,
            typeface = typeface,
            maxLines = 10,
            isShout = false
        )
        assertSame("box-limited layout must be returned unchanged", tight, same)
    }
}
