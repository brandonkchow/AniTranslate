package com.example.pipeline.wipe

import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.data.models.UnitState

/**
 * Per-unit gates for the mask wipe (prompt 20261118, Parts 1-2).
 *
 * Pure pixel math, no Android types, so unit tests and render harnesses
 * exercise the shipped code.
 *
 * Part 1 - SKIP pixel gate: a unit classified [TextClass.SKIP] must reach
 * the final render bit-identical to the original. Classification is
 * computed once (TextClassifier at detect) and carried on the Bubble; this
 * gate only consumes it, it never re-derives it.
 *
 * Part 2 - coverage flag: a dark, glyph-shaped component still present
 * inside a processed unit after masking is a known miss. Report-only:
 * flagged units block presentation as PASS and wait for a human verdict;
 * nothing here self-accepts a unit on its own numbers.
 */
object WipeGate {

    /** Dark at or below this luminance counts as ink. */
    private const val DARK_LUMINANCE = 0.40f

    /** A component smaller than this is speckle, not a glyph. Matches the
     *  MIN_TEXT_PIXELS floor already used by [BubbleInkMask]. */
    private const val MIN_GLYPH_PIXELS = 10

    data class SkipViolation(val unitId: Int, val changedPixels: Int)

    data class GlyphComponent(val pixels: Int, val width: Int, val height: Int)

    data class CoverageFlag(val unitId: Int, val components: List<GlyphComponent>)

    private fun boxPx(b: Bubble, w: Int, h: Int): IntArray {
        val x1 = (b.x1 * w).toInt().coerceIn(0, w)
        val x2 = (b.x2 * w).toInt().coerceIn(0, w)
        val y1 = (b.y1 * h).toInt().coerceIn(0, h)
        val y2 = (b.y2 * h).toInt().coerceIn(0, h)
        return intArrayOf(x1, y1, x2, y2)
    }

    /**
     * SKIP units whose pixels differ between [original] and [rendered].
     * Pixels inside a processed (visible, non-SKIP) unit's box are shared
     * territory and belong to that unit — a SKIP unit's rectangle can
     * contain whole dialogue bubbles (page-09 title), and those bubbles
     * must still be wiped and typeset. SKIP-only territory must be
     * bit-identical.
     */
    fun skipViolations(
        original: IntArray, rendered: IntArray, w: Int, h: Int, bubbles: List<Bubble>
    ): List<SkipViolation> {
        val processed = BooleanArray(w * h)
        for (b in bubbles) {
            if (!b.visible || b.textClass == TextClass.SKIP) continue
            val (x1, y1, x2, y2) = boxPx(b, w, h)
            for (y in y1 until y2) for (x in x1 until x2) processed[y * w + x] = true
        }
        val out = mutableListOf<SkipViolation>()
        for (b in bubbles) {
            if (b.textClass != TextClass.SKIP) continue
            val (x1, y1, x2, y2) = boxPx(b, w, h)
            var changed = 0
            for (y in y1 until y2) for (x in x1 until x2) {
                if (!processed[y * w + x] && original[y * w + x] != rendered[y * w + x]) changed++
            }
            if (changed > 0) out += SkipViolation(b.id, changed)
        }
        return out
    }

    /** One gate line per SKIP unit, printed by render reports. */
    fun skipGateLines(
        original: IntArray, rendered: IntArray, w: Int, h: Int, bubbles: List<Bubble>
    ): List<String> {
        val violations = skipViolations(original, rendered, w, h, bubbles).associateBy { it.unitId }
        return bubbles.filter { it.textClass == TextClass.SKIP }.map { b ->
            val v = violations[b.id]
            if (v == null) "SKIP-GATE unit ${b.id}: PASS bit-identical"
            else "SKIP-GATE unit ${b.id}: FAIL changedPixels=${v.changedPixels}"
        }
    }

    /**
     * Dark glyph-shaped components remaining in [wiped] inside processed
     * (visible, non-SKIP) units. A component counts when it does not touch
     * the unit box edge (edge-touching ink is the bubble outline or art
     * fused to it), has at least [MIN_GLYPH_PIXELS] pixels, was also dark
     * in [original] (not a fill artefact), and is glyph-scaled: no wider
     * than 5% of the page or taller than 8% of it. The page-09 id11 dash
     * (2px wide, tall thin stroke) is the calibration case.
     */
    fun coverageFlags(
        original: IntArray, wiped: IntArray, w: Int, h: Int, bubbles: List<Bubble>
    ): List<CoverageFlag> {
        val maxGlyphW = maxOf(24, (w * 0.05f).toInt())
        val maxGlyphH = maxOf(32, (h * 0.08f).toInt())
        val out = mutableListOf<CoverageFlag>()
        for (b in bubbles) {
            if (!b.visible || b.isNonBalloon || b.isRestored) continue
            val (x1, y1, x2, y2) = boxPx(b, w, h)
            if (x2 <= x1 || y2 <= y1) continue
            val bw = x2 - x1; val bh = y2 - y1
            val seen = BooleanArray(bw * bh)
            val comps = mutableListOf<GlyphComponent>()
            val queue = IntArray(bw * bh)
            for (sy in 0 until bh) for (sx in 0 until bw) {
                val start = sy * bw + sx
                if (seen[start]) continue
                seen[start] = true
                if (BubbleInterior.luminance(wiped[(y1 + sy) * w + (x1 + sx)]) > DARK_LUMINANCE) continue
                var head = 0; var tail = 0
                queue[tail++] = start
                var count = 0; var darkInOriginal = 0
                var minX = sx; var maxX = sx; var minY = sy; var maxY = sy
                var touchesEdge = false
                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % bw; val cy = cur / bw
                    count++
                    if (BubbleInterior.luminance(original[(y1 + cy) * w + (x1 + cx)]) <= DARK_LUMINANCE) darkInOriginal++
                    if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                    if (cx == 0 || cy == 0 || cx == bw - 1 || cy == bh - 1) touchesEdge = true
                    val neighbours = intArrayOf(
                        if (cx + 1 < bw) cur + 1 else -1,
                        if (cx > 0) cur - 1 else -1,
                        if (cy + 1 < bh) cur + bw else -1,
                        if (cy > 0) cur - bw else -1
                    )
                    for (n in neighbours) {
                        if (n < 0 || seen[n]) continue
                        seen[n] = true
                        val nx = n % bw; val ny = n / bw
                        if (BubbleInterior.luminance(wiped[(y1 + ny) * w + (x1 + nx)]) <= DARK_LUMINANCE) {
                            queue[tail++] = n
                        }
                    }
                }
                val cw = maxX - minX + 1; val ch = maxY - minY + 1
                if (!touchesEdge && count >= MIN_GLYPH_PIXELS &&
                    cw <= maxGlyphW && ch <= maxGlyphH && darkInOriginal * 2 >= count
                ) {
                    comps += GlyphComponent(count, cw, ch)
                }
            }
            if (comps.isNotEmpty()) {
                out += CoverageFlag(b.id, comps.sortedByDescending { it.pixels })
            }
        }
        return out
    }

    /** Report lines for [coverageFlags]; empty means no known misses. */
    fun coverageLines(flags: List<CoverageFlag>): List<String> =
        flags.map { f ->
            val parts = f.components.joinToString(",") { "${it.pixels}px(${it.width}x${it.height})" }
            "COVERAGE-FLAG unit ${f.unitId}: ${f.components.size} uncovered glyph component(s): $parts"
        }

    /**
     * Fraction of a unit's ink that must sit under the erase mask for the
     * wipe to proceed as masked. Below this the wipe either widens to the
     * unit's full ink inside its own enclosure or the unit is reported
     * unrenderable; a partial mask shape is never wiped and painted over.
     */
    const val FULL_INK_COVERAGE = 0.98f

    /**
     * Absolute uncovered-ink ceiling for an as-masked wipe. The cover
     * fraction alone lets 2% of a large ink block (100+ dark pixels)
     * through as residue, so [UnitWipe.AsMasked] requires both
     * [FULL_INK_COVERAGE] and at most this many uncovered
     * interior-ink pixels. Set at the [MIN_GLYPH_PIXELS] floor:
     * anything larger is a glyph-scale miss, not speckle.
     */
    const val MAX_UNCOVERED_INK_PIXELS = 10

    /**
     * Letter-mask coverage floor for widening a partially covered unit
     * whose outside ink is unenclosed but inside the adopted enclosure's
     * bounds. A residue guard, not a separator: trial dialogue that
     * widened cleanly measured 0.53..0.98; units below the floor stay
     * blocked until their residue is measured directly.
     */
    const val MIN_WIDEN_MASK_COVERAGE = 0.50f

    /**
     * Fraction of the unit box an edge-touching dark component must
     * span on either axis to count as wall rather than letters. The
     * fixture walls run 89-100% of the box on an axis while the
     * fixture clipped glyphs reach at most 30%, so 0.5 splits the two
     * with margin on both sides.
     */
    const val WALL_SPAN_FRACTION = 0.5f

    /** Page-pixel rect, [x1,y1] inclusive, [x2,y2] exclusive. */
    data class WipeRect(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    /**
     * Per-unit wipe decision from the measured mask cover. [AsMasked] wipes
     * the erase mask as computed; [Widened] additionally erases [rect],
     * which always stays inside the unit's box and its enclosure;
     * [Unrenderable] wipes and paints nothing — the run log names the unit
     * and its original art is left untouched.
     */
    sealed interface UnitWipe {
        val unitId: Int
        val coverage: Float
        data class AsMasked(override val unitId: Int, override val coverage: Float) : UnitWipe
        data class Widened(
            override val unitId: Int,
            override val coverage: Float,
            val rect: WipeRect,
            val enclosureId: Int
        ) : UnitWipe
        data class Unrenderable(
            override val unitId: Int,
            override val coverage: Float,
            val reason: String
        ) : UnitWipe
    }

    /**
     * Interior ink of one unit: dark pixels inside its box whose dark
     * component (4-connected, within the box) is not wall-shaped. An
     * edge-touching component is wall only when it spans at least
     * [WALL_SPAN_FRACTION] of the box on either axis, so a box that
     * grazes its wall still does not count the wall as letters —
     * while a compact edge-clipped glyph counts whole, its
     * edge-touching pixels included. This is the single ink
     * definition behind cover, the outside-enclosure count, and the
     * widened ink box below.
     */
    private fun interiorInkMask(original: IntArray, w: Int, h: Int, b: Bubble): BooleanArray {
        val out = BooleanArray(w * h)
        if (original.size != w * h || w <= 0 || h <= 0) return out
        val (x1, y1, x2, y2) = boxPx(b, w, h)
        if (x2 <= x1 || y2 <= y1) return out
        val bw = x2 - x1; val bh = y2 - y1
        val seen = BooleanArray(bw * bh)
        val queue = IntArray(bw * bh)
        val members = IntArray(bw * bh)
        fun darkAt(lx: Int, ly: Int): Boolean =
            BubbleInterior.luminance(original[(y1 + ly) * w + (x1 + lx)]) <= DARK_LUMINANCE
        for (sy in 0 until bh) for (sx in 0 until bw) {
            val start = sy * bw + sx
            if (seen[start]) continue
            seen[start] = true
            if (!darkAt(sx, sy)) continue
            var head = 0; var tail = 0; var mCount = 0
            queue[tail++] = start
            var touchesEdge = false
            var minX = sx; var maxX = sx; var minY = sy; var maxY = sy
            while (head < tail) {
                val cur = queue[head++]
                members[mCount++] = cur
                val cx = cur % bw; val cy = cur / bw
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                if (cx == 0 || cy == 0 || cx == bw - 1 || cy == bh - 1) touchesEdge = true
                if (cx + 1 < bw) { val n = cur + 1; if (!seen[n]) { seen[n] = true; if (darkAt(n % bw, n / bw)) queue[tail++] = n } }
                if (cx > 0) { val n = cur - 1; if (!seen[n]) { seen[n] = true; if (darkAt(n % bw, n / bw)) queue[tail++] = n } }
                if (cy + 1 < bh) { val n = cur + bw; if (!seen[n]) { seen[n] = true; if (darkAt(n % bw, n / bw)) queue[tail++] = n } }
                if (cy > 0) { val n = cur - bw; if (!seen[n]) { seen[n] = true; if (darkAt(n % bw, n / bw)) queue[tail++] = n } }
            }
            val cw = maxX - minX + 1; val ch = maxY - minY + 1
            val wallShaped = touchesEdge &&
                (cw.toFloat() / bw >= WALL_SPAN_FRACTION ||
                    ch.toFloat() / bh >= WALL_SPAN_FRACTION)
            if (!wallShaped) {
                for (m in 0 until mCount) {
                    out[(y1 + members[m] / bw) * w + (x1 + members[m] % bw)] = true
                }
            }
        }
        return out
    }

    /**
     * Fraction of the unit's interior ink covered by [erase]. 1 when
     * the box holds no interior ink or is empty: nothing to wipe.
     */
    fun inkCoverage(
        original: IntArray, erase: BooleanArray, w: Int, h: Int, b: Bubble
    ): Float {
        if (original.size != w * h || erase.size != w * h || w <= 0 || h <= 0) return 1f
        val ink = interiorInkMask(original, w, h, b)
        var total = 0; var covered = 0
        for (p in ink.indices) {
            if (!ink[p]) continue
            total++
            if (erase[p]) covered++
        }
        if (total == 0) return 1f
        return covered.toFloat() / total
    }

    /**
     * Interior-ink pixels of [b] the erase mask leaves uncovered. The
     * absolute half of the as-masked gate: see
     * [MAX_UNCOVERED_INK_PIXELS].
     */
    fun uncoveredInteriorInk(
        original: IntArray, erase: BooleanArray, w: Int, h: Int, b: Bubble
    ): Int {
        if (erase.size != w * h) return 0
        val ink = interiorInkMask(original, w, h, b)
        var uncovered = 0
        for (p in ink.indices) if (ink[p] && !erase[p]) uncovered++
        return uncovered
    }

    /**
     * Decide one unit's wipe from its measured cover. Full cover wipes as
     * masked; partial cover widens to the unit's full interior ink
     * inside its own enclosure, or reports the unit unrenderable when
     * any of its interior ink sits outside the enclosure it adopted
     * (or it adopted none), since widening there would paint past the
     * balloon boundary.
     */
    fun decideUnitWipe(
        original: IntArray, erase: BooleanArray, w: Int, h: Int, b: Bubble,
        map: EnclosureMap?, coverage: Float = inkCoverage(original, erase, w, h, b)
    ): UnitWipe {
        if (coverage >= FULL_INK_COVERAGE &&
            uncoveredInteriorInk(original, erase, w, h, b) <= MAX_UNCOVERED_INK_PIXELS
        ) return UnitWipe.AsMasked(b.id, coverage)
        if (map == null) {
            return UnitWipe.Unrenderable(b.id, coverage, "no measured enclosure to widen inside")
        }
        if (map.width != w || map.height != h || map.enclosureIds.size != w * h) {
            return UnitWipe.Unrenderable(b.id, coverage, "enclosure map does not match the page size")
        }
        val (x1, y1, x2, y2) = boxPx(b, w, h)
        val ink = interiorInkMask(original, w, h, b)
        // The box vote adopts nothing when a box mostly sits on open paper
        // or its enclosure dwarfs it (panel-sized enclosures, ANIT7 Loop 3:
        // 17 of 90 trial units). The unit's own ink is the stronger claim:
        // when one enclosure holds at least half the ink in the box, adopt
        // it and let the same foreign/bounds/coverage checks below decide.
        // Ink that is mostly unenclosed (floating text, sheet labels)
        // adopts nothing and stays blocked.
        val enclosure = map.findEnclosureForBox(b.box)
            ?: inkPluralityEnclosure(map, ink, x1, y1, x2, y2)
            ?: return UnitWipe.Unrenderable(b.id, coverage, "unit sits outside every measured enclosure")
        var minX = w; var minY = h; var maxX = -1; var maxY = -1
        var eMinX = w; var eMinY = h; var eMaxX = -1; var eMaxY = -1
        var outside = 0
        var foreign = 0
        for (y in y1 until y2) for (x in x1 until x2) {
            val p = y * w + x
            if (!ink[p]) continue
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            val id = map.enclosureIds[p]
            if (id == enclosure.id) {
                if (x < eMinX) eMinX = x; if (x > eMaxX) eMaxX = x
                if (y < eMinY) eMinY = y; if (y > eMaxY) eMaxY = y
            } else {
                outside++
                if (id != 0) foreign++
            }
        }
        if (maxX < 0) return UnitWipe.AsMasked(b.id, coverage)
        val eb = enclosure.pixelBounds
        var beyondBounds = 0
        for (y in y1 until y2) for (x in x1 until x2) {
            val p = y * w + x
            if (ink[p] && map.enclosureIds[p] != enclosure.id &&
                (x < eb[0] || x > eb[2] || y < eb[1] || y > eb[3])
            ) beyondBounds++
        }
        // Measured on the Bleach trial set (ANIT7, 90 units): real dialogue
        // units carry large unenclosed ink counts because colour-page paper
        // components merge across panels, so the adopted enclosure is
        // panel-sized and glyph tagging inside it is partial. The widened
        // fill only ever recolours adopted-enclosure pixels, so unenclosed
        // ink inside the enclosure bounds is not erased by widening. What
        // Must never widen: ink in a *different* enclosure beyond speckle
        // (a second balloon in the box), ink beyond the adopted enclosure's
        // bounds beyond a speckle or a quarter of the outside ink (past
        // the measured boundary — the outside-ink falsifier fixture, whose
        // outside ink sits entirely past its wall), a
        // unit with no enclosed ink at all, or one the letter mask barely
        // sees. The coverage floor is a residue guard, not a separator:
        // trial dialogue that widened cleanly measured 0.53..0.98, and
        // units below the floor stay blocked until a later loop measures
        // their residue directly.
        if (outside > 0 && !(foreign <= MAX_UNCOVERED_INK_PIXELS &&
                beyondBounds <= maxOf(MAX_UNCOVERED_INK_PIXELS, outside / 4) && eMaxX >= 0 &&
                coverage >= MIN_WIDEN_MASK_COVERAGE)
        ) {
            return UnitWipe.Unrenderable(
                b.id, coverage,
                "$outside ink pixel(s) outside the balloon boundary" +
                    if (foreign > 0) " ($foreign in another enclosure)" else ""
            )
        }
        // The rect follows enclosed ink, not all ink: unenclosed art at the
        // box periphery must not expand the fill past the text it serves.
        val rMinX = if (eMaxX >= 0) eMinX else minX
        val rMinY = if (eMaxX >= 0) eMinY else minY
        val rMaxX = if (eMaxX >= 0) eMaxX else maxX
        val rMaxY = if (eMaxX >= 0) eMaxY else maxY
        val rect = WipeRect(
            maxOf(rMinX - 1, x1, eb[0], 0),
            maxOf(rMinY - 1, y1, eb[1], 0),
            minOf(rMaxX + 2, x2, eb[2] + 1, w),
            minOf(rMaxY + 2, y2, eb[3] + 1, h)
        )
        return UnitWipe.Widened(b.id, coverage, rect, enclosure.id)
    }

    /** The enclosure holding at least half the ink in the box, if any. */
    private fun inkPluralityEnclosure(
        map: EnclosureMap, ink: BooleanArray, x1: Int, y1: Int, x2: Int, y2: Int
    ): EnclosureMap.Enclosure? {
        val counts = HashMap<Int, Int>()
        var total = 0
        for (y in y1 until y2) for (x in x1 until x2) {
            val p = y * map.width + x
            if (!ink[p]) continue
            total++
            val id = map.enclosureIds[p]
            if (id > 0) counts[id] = (counts[id] ?: 0) + 1
        }
        if (total == 0) return null
        val best = counts.maxByOrNull { it.value } ?: return null
        if (best.value * 2 < total) return null
        return map.enclosures.getOrNull(best.key - 1)
    }

    /** Measured gate inputs for one unit, for render-run dumps. */
    data class DecisionDump(
        val unitId: Int, val coverage: Float, val uncovered: Int, val totalInk: Int,
        val outside: Int, val enclosureId: Int, val decision: String, val reason: String,
        val inkByEnclosure: String = "", val enclosureBounds: String = "", val enclosureArea: Int = -1,
        val residueRisk: Int = -1, val outsideBeyondRect: Int = -1,
        val foreign: Int = -1, val beyondBounds: Int = -1
    )

    /** Dump row for [decision]: the numbers the gate saw, not a re-derivation. */
    fun decisionDump(
        original: IntArray, erase: BooleanArray, w: Int, h: Int, b: Bubble,
        map: EnclosureMap?, decision: UnitWipe
    ): DecisionDump {
        val ink = interiorInkMask(original, w, h, b)
        var total = 0; var uncovered = 0
        for (p in ink.indices) if (ink[p]) { total++; if (!erase[p]) uncovered++ }
        val enclosure = map?.takeIf { it.width == w && it.height == h }?.let { m ->
            m.findEnclosureForBox(b.box) ?: run {
                val (bx1, by1, bx2, by2) = boxPx(b, w, h)
                inkPluralityEnclosure(m, ink, bx1, by1, bx2, by2)
            }
        }
        var outside = -1
        if (enclosure != null && map != null) {
            outside = 0
            for (p in ink.indices) if (ink[p] && map.enclosureIds[p] != enclosure.id) outside++
        }
        val (kind, reason) = when (decision) {
            is UnitWipe.AsMasked -> "AsMasked" to ""
            is UnitWipe.Widened -> "Widened" to "enclosure=${decision.enclosureId}"
            is UnitWipe.Unrenderable -> "Unrenderable" to decision.reason
        }
        val inkByEnclosure = if (map != null && map.width == w && map.height == h) {
            val counts = HashMap<Int, Int>()
            for (p in ink.indices) if (ink[p]) counts[map.enclosureIds[p]] = (counts[map.enclosureIds[p]] ?: 0) + 1
            counts.entries.sortedByDescending { it.value }.take(4)
                .joinToString(",") { "${it.key}:${it.value}" }
        } else ""
        var residueRisk = -1; var outsideBeyondRect = -1
        var foreign = -1; var beyondBounds = -1
        if (enclosure != null && map != null && map.width == w && map.height == h) {
            val (bx1, by1, bx2, by2) = boxPx(b, w, h)
            val eb = enclosure.pixelBounds
            foreign = 0; beyondBounds = 0
            var mnx = w; var mny = h; var mxx = -1; var myy = -1
            for (y in by1 until by2) for (x in bx1 until bx2) {
                val p = y * w + x
                if (!ink[p]) continue
                val id = map.enclosureIds[p]
                if (id == enclosure.id) {
                    if (x < mnx) mnx = x; if (x > mxx) mxx = x
                    if (y < mny) mny = y; if (y > myy) myy = y
                } else {
                    if (id != 0) foreign++
                    if (x < eb[0] || x > eb[2] || y < eb[1] || y > eb[3]) beyondBounds++
                }
            }
            residueRisk = 0; outsideBeyondRect = 0
            for (y in by1 until by2) for (x in bx1 until bx2) {
                val p = y * w + x
                if (!ink[p] || map.enclosureIds[p] == enclosure.id) continue
                if (!erase[p]) residueRisk++
                if (mxx >= 0 && (x < mnx || x > mxx || y < mny || y > myy)) outsideBeyondRect++
            }
        }
        return DecisionDump(b.id, decision.coverage, uncovered, total, outside, enclosure?.id ?: -1, kind, reason, inkByEnclosure,
            enclosure?.normalizedBounds?.joinToString(",") ?: "", enclosure?.area ?: -1, residueRisk, outsideBeyondRect,
            foreign, beyondBounds)
    }

    /**
     * Ids of the units the wipe left untouched. Both render paths —
     * the pipeline and the editor re-render — read the same decisions
     * through this helper, so a flagged unit is kept on every path.
     */
    fun unrenderableIds(decisions: List<UnitWipe>): Set<Int> =
        decisions.filterIsInstance<UnitWipe.Unrenderable>().mapTo(HashSet()) { it.unitId }

    /**
     * Units the wipe left untouched, marked RESTORED so paint skips
     * them everywhere and the typesetter holds their boxes as
     * obstacles. The marking is transient paint state, not stored.
     */
    fun applyUnrenderableRestored(bubbles: List<Bubble>, decisions: List<UnitWipe>): List<Bubble> {
        val ids = unrenderableIds(decisions)
        if (ids.isEmpty()) return bubbles
        return bubbles.map { b ->
            if (b.id in ids) b.copy(unitState = UnitState.RESTORED) else b
        }
    }

    /**
     * Run-log line naming one left-untouched unit: every drop names
     * itself the same way on every render path.
     */
    fun unrenderableLogLine(d: UnitWipe.Unrenderable): String =
        "Bubble #${d.unitId} left unpainted: its wipe covers " +
            String.format(java.util.Locale.US, "%.1f", d.coverage * 100) +
            "% of its ink and cannot widen inside its own enclosure " +
            "(${d.reason}); original art kept"
}
