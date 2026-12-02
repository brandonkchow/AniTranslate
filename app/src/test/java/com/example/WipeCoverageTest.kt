package com.example

import com.example.data.models.Bubble
import com.example.pipeline.wipe.BubbleInterior
import com.example.pipeline.wipe.EnclosureMap
import com.example.pipeline.wipe.WipeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Partial mask cover per unit: the wipe either widens to the unit's full
 * ink inside its own enclosure or the unit is reported unrenderable. A
 * partial mask shape is never wiped and painted over. Pure JVM fixtures:
 * a walled balloon on paper, ink inside it, and an erase mask covering
 * only part of that ink.
 */
class WipeCoverageTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val w = 100
    private val h = 100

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

    private fun mapOf(px: IntArray): EnclosureMap {
        val lum = FloatArray(px.size) { BubbleInterior.luminance(px[it]) }
        return EnclosureMap.build(lum, w, h)
    }

    private fun eraseCovering(x1: Int, y1: Int, x2: Int, y2: Int): BooleanArray {
        val erase = BooleanArray(w * h)
        for (y in y1 until y2) for (x in x1 until x2) erase[y * w + x] = true
        return erase
    }

    @Test
    fun partialCoverInsideBalloonWidensToFullInk() {
        // Ink block 30..69 x 40..59 (800px); the mask covers cols 30..51
        // (440px, 55% of the ink), the field shape of a half-missed shout.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 52, 60)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(0.55f, coverage, 0.001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("55% cover must widen, never wipe partial: $decision", decision is WipeGate.UnitWipe.Widened)
        decision as WipeGate.UnitWipe.Widened
        assertEquals(0.55f, decision.coverage, 0.001f)
        assertTrue(
            "widened rect ${decision.rect} must cover the full ink block 30..69 x 40..59",
            decision.rect.x1 <= 30 && decision.rect.y1 <= 40 &&
                decision.rect.x2 >= 70 && decision.rect.y2 >= 60
        )
    }

    @Test
    fun partialCoverWithInkOutsideBalloonFlagsUnrenderable() {
        // Ink block 70..95 x 40..59 (520px) spans the balloon wall at 89:
        // 140px sit on open paper outside. The mask covers cols 70..84
        // (300px, ~58%). Widening would paint past the balloon boundary.
        val px = walledPage()
        fill(px, 70, 40, 96, 60)
        val unit = Bubble(7, "text", listOf(0.60f, 0.30f, 0.95f, 0.70f))
        val erase = eraseCovering(70, 40, 85, 60)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(300f / 520f, coverage, 0.001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("ink outside the balloon must flag: $decision", decision is WipeGate.UnitWipe.Unrenderable)
        decision as WipeGate.UnitWipe.Unrenderable
        assertEquals(300f / 520f, decision.coverage, 0.001f)
        assertTrue("reason must name the boundary: ${decision.reason}", decision.reason.contains("outside"))
    }

    @Test
    fun fullCoverWipesAsMasked() {
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 70, 60)
        val map = mapOf(px)

        assertEquals(1f, WipeGate.inkCoverage(px, erase, w, h, unit), 0.0001f)
        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("full cover must wipe as before: $decision", decision is WipeGate.UnitWipe.AsMasked)
    }

    @Test
    fun widenedRectStaysInsideBoxAndEnclosure() {
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 52, 60)
        val map = mapOf(px)
        val enc = map.findEnclosureForBox(unit.box) ?: error("fixture must adopt an enclosure")

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("fixture must widen: $decision", decision is WipeGate.UnitWipe.Widened)
        decision as WipeGate.UnitWipe.Widened
        val r = decision.rect
        assertTrue(
            "widened rect $r must stay inside the unit box 20..80 x 30..70",
            r.x1 >= 20 && r.y1 >= 30 && r.x2 <= 80 && r.y2 <= 70
        )
        val eb = enc.pixelBounds
        assertTrue(
            "widened rect $r must stay inside enclosure ${eb.toList()}",
            r.x1 >= eb[0] && r.y1 >= eb[1] && r.x2 <= eb[2] + 1 && r.y2 <= eb[3] + 1
        )
        assertEquals(enc.id, decision.enclosureId)
    }

    @Test
    fun partialCoverWithNoEnclosureFlagsUnrenderable() {
        // Open page, no walls: nothing to widen inside.
        val px = IntArray(w * h) { white }
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(3, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 52, 60)
        val map = mapOf(px)
        assertTrue(map.enclosures.isEmpty())

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("partial cover with no enclosure must flag: $decision", decision is WipeGate.UnitWipe.Unrenderable)
    }

    @Test
    fun emptyBoxMeasuresFullCoverAndWipesAsMasked() {
        val px = walledPage()
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val map = mapOf(px)
        assertEquals(1f, WipeGate.inkCoverage(px, BooleanArray(w * h), w, h, unit), 0.0001f)
        assertTrue(
            WipeGate.decideUnitWipe(px, BooleanArray(w * h), w, h, unit, map)
                is WipeGate.UnitWipe.AsMasked
        )
    }
}
