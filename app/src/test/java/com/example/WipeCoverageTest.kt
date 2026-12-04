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
        // Letters 70..84 x 40..59 (300px) inside the balloon plus a
        // separate 92..95 x 40..59 block (80px) on open paper outside;
        // the wall at 89 is wall, not letters, and belongs to neither.
        // The mask covers the inside block (300px, ~79%). Widening
        // would paint past the balloon boundary.
        val px = walledPage()
        fill(px, 70, 40, 85, 60)
        fill(px, 92, 40, 96, 60)
        val unit = Bubble(7, "text", listOf(0.60f, 0.30f, 1.00f, 0.70f))
        val erase = eraseCovering(70, 40, 85, 60)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(300f / 380f, coverage, 0.001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("ink outside the balloon must flag: $decision", decision is WipeGate.UnitWipe.Unrenderable)
        decision as WipeGate.UnitWipe.Unrenderable
        assertEquals(300f / 380f, decision.coverage, 0.001f)
        assertTrue("reason must name the boundary: ${decision.reason}", decision.reason.contains("outside"))
    }

    @Test
    fun inkInSecondBalloonStaysUnrenderableAtHighCoverage() {
        // ANIT7: a walled panel holding a walled balloon. The unit box
        // covers panel ink plus balloon ink; the adopted enclosure is the
        // panel (most probes land there), so the balloon's ink is foreign
        // yet inside the panel bounds — only the foreign-ink check can
        // block this shape. Removing that check makes this test widen.
        val px = IntArray(w * h) { white }
        fun wallRect(x1: Int, y1: Int, x2: Int, y2: Int) {
            for (x in x1..x2) { px[y1 * w + x] = black; px[y2 * w + x] = black }
            for (y in y1..y2) { px[y * w + x1] = black; px[y * w + x2] = black }
        }
        wallRect(5, 5, 95, 95)
        wallRect(15, 25, 45, 75)
        fill(px, 22, 40, 38, 60)
        fill(px, 60, 40, 85, 60)
        val unit = Bubble(7, "text", listOf(0.10f, 0.30f, 0.90f, 0.70f))
        val erase = eraseCovering(22, 40, 70, 60)
        val map = mapOf(px)
        assertTrue("fixture must measure two enclosures", map.enclosures.size >= 2)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("ink in a second balloon must flag: $decision", decision is WipeGate.UnitWipe.Unrenderable)
    }

    // L-shaped wall: the interior is enclosed, but its bounds' top-right
    // notch is open paper (border-connected), so a glyph there measures
    // unenclosed yet inside the bounds — the real-page shape behind the
    // bounds fraction.
    private fun notchedPage(): IntArray {
        val px = IntArray(w * h) { white }
        for (x in 10..35) px[10 * w + x] = black
        for (x in 10..60) px[60 * w + x] = black
        for (x in 35..60) px[35 * w + x] = black
        for (y in 10..60) px[y * w + 10] = black
        for (y in 10..60) px[y * w + 60] = black
        for (y in 10..35) px[y * w + 35] = black
        return px
    }

    @Test
    fun boundsFractionWidensWhenMostOutsideInkStaysInsideBounds() {
        // ANIT7 Loop 3: 168px of outside ink is a glyph in the notch
        // (inside the bounds), 36px sits past the right wall.
        // beyond/outside = 18%: the bounds fraction widens where the
        // old speckle cap (10px) blocked. Reverting the fraction to
        // the speckle cap turns this test red.
        val px = notchedPage()
        fill(px, 20, 40, 35, 52)
        fill(px, 43, 15, 57, 27)
        fill(px, 70, 40, 73, 52)
        val unit = Bubble(7, "text", listOf(0.10f, 0.10f, 0.80f, 0.60f))
        val erase = eraseCovering(20, 40, 35, 52)
        for (y in 15 until 27) for (x in 43 until 57) erase[y * w + x] = true
        val map = mapOf(px)
        assertEquals("fixture must measure one enclosure", 1, map.enclosures.size)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("bounds fraction must widen: $decision", decision is WipeGate.UnitWipe.Widened)
    }

    @Test
    fun boundsFractionBlocksWhenMostOutsideInkIsPastBounds() {
        // Same shape with the past-wall block widened: 72px beyond the
        // bounds against 168px inside them (beyond/outside = 30%) —
        // the fraction blocks it.
        val px = notchedPage()
        fill(px, 20, 40, 35, 52)
        fill(px, 43, 15, 57, 27)
        fill(px, 70, 40, 76, 52)
        val unit = Bubble(7, "text", listOf(0.10f, 0.10f, 0.80f, 0.60f))
        val erase = eraseCovering(20, 40, 35, 52)
        for (y in 15 until 27) for (x in 43 until 57) erase[y * w + x] = true
        val map = mapOf(px)
        assertEquals("fixture must measure one enclosure", 1, map.enclosures.size)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("mostly past-bounds ink must flag: $decision", decision is WipeGate.UnitWipe.Unrenderable)
    }

    @Test
    fun wallInsideBoxMeasuresFullCoverAndWipesAsMasked() {
        // The unit box 5..50 x 5..50 straddles the balloon's top-left
        // corner, so the wall runs through the box. Letters 20..40 x
        // 20..40 are fully mask-covered; the uncovered wall is not
        // letters and must not drag cover below full.
        val px = walledPage()
        fill(px, 20, 20, 40, 40)
        val unit = Bubble(7, "text", listOf(0.05f, 0.05f, 0.50f, 0.50f))
        val erase = eraseCovering(20, 20, 40, 40)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(1f, coverage, 0.0001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("wall pixels inside the box must not count as letters: $decision", decision is WipeGate.UnitWipe.AsMasked)
    }

    @Test
    fun clippedGlyphAtBoxEdgeCountsAsInkAndWidens() {
        // A tight detector box clips a letter: the glyph block 20..26 x
        // 44..55 (84px) is fused to the box's left edge. It is compact
        // (7x12 in a 60x40 box, at most 30% span), so it is ink, not
        // wall — and with the erase mask covering none of it the unit
        // must widen, never wipe as masked over the letter.
        val px = walledPage()
        fill(px, 20, 44, 27, 56)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = BooleanArray(w * h)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(0f, coverage, 0.0001f)
        assertEquals(84, WipeGate.uncoveredInteriorInk(px, erase, w, h, unit))

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("uncovered clipped letter must widen, never wipe as masked: $decision", decision is WipeGate.UnitWipe.Widened)
        decision as WipeGate.UnitWipe.Widened
        assertTrue(
            "widened rect ${decision.rect} must cover the clipped glyph 20..26 x 44..55",
            decision.rect.x1 <= 20 && decision.rect.y1 <= 44 &&
                decision.rect.x2 >= 27 && decision.rect.y2 >= 56
        )
    }

    @Test
    fun clippedGlyphCountsTowardResidueCap() {
        // Interior block 30..69 x 40..59 (800px) fully mask-covered,
        // plus one 4x3 = 12px clipped glyph 76..79 x 44..46 fused to
        // the box's right edge and uncovered: cover 800/812 clears
        // the fraction, but 12 uncovered pixels exceed the cap.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        fill(px, 76, 44, 80, 47)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 70, 60)
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(800f / 812f, coverage, 0.0001f)
        assertEquals(12, WipeGate.uncoveredInteriorInk(px, erase, w, h, unit))

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("12 uncovered clipped pixels exceed the cap, must widen: $decision", decision is WipeGate.UnitWipe.Widened)
        decision as WipeGate.UnitWipe.Widened
        assertTrue(
            "widened rect ${decision.rect} must cover the clipped glyph 76..79 x 44..46",
            decision.rect.x1 <= 76 && decision.rect.y1 <= 44 &&
                decision.rect.x2 >= 80 && decision.rect.y2 >= 47
        )
    }

    @Test
    fun absoluteResidueAboveCapWidens() {
        // Ink block 30..69 x 40..59 (800px); the mask covers all but a
        // 5x3 = 15px corner: 98.1% cover clears the fraction, but 15
        // uncovered dark pixels are a glyph-scale miss, not speckle.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 70, 60)
        for (y in 40 until 43) for (x in 65 until 70) erase[y * w + x] = false
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(785f / 800f, coverage, 0.0001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("15 uncovered pixels must widen, never wipe as masked: $decision", decision is WipeGate.UnitWipe.Widened)
        decision as WipeGate.UnitWipe.Widened
        assertTrue(
            "widened rect ${decision.rect} must cover the full ink block 30..69 x 40..59",
            decision.rect.x1 <= 30 && decision.rect.y1 <= 40 &&
                decision.rect.x2 >= 70 && decision.rect.y2 >= 60
        )
    }

    @Test
    fun absoluteResidueAtCapStaysAsMasked() {
        // Same block with exactly 10 uncovered pixels (5x2): at the
        // cap the fraction rules and the wipe proceeds as masked.
        val px = walledPage()
        fill(px, 30, 40, 70, 60)
        val unit = Bubble(7, "text", listOf(0.20f, 0.30f, 0.80f, 0.70f))
        val erase = eraseCovering(30, 40, 70, 60)
        for (y in 40 until 42) for (x in 65 until 70) erase[y * w + x] = false
        val map = mapOf(px)

        val coverage = WipeGate.inkCoverage(px, erase, w, h, unit)
        assertEquals(790f / 800f, coverage, 0.0001f)

        val decision = WipeGate.decideUnitWipe(px, erase, w, h, unit, map)
        assertTrue("10 uncovered pixels are at the cap, wipe as masked: $decision", decision is WipeGate.UnitWipe.AsMasked)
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
