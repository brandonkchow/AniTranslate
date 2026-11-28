package com.example.pipeline.typeset

import com.example.data.models.Bubble
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Margin-note placement for LABEL units (Commander ruling 2026-11-28,
 * prompt 20261128 Item 3): a diagram label is never wiped or typeset in
 * place. Its English goes in a numbered TL NOTE placed adjacent to its
 * subject panel (or, when no panel rects are supplied, adjacent to the
 * label's own box), in preference order:
 *   (a) directly above the subject panel,
 *   (b) directly below the subject panel,
 *   (c) the gutter between the subject panel and its neighbour.
 *
 * A site qualifies only if:
 *   - measured ink fraction <= [MAX_INK_FRACTION] (0.02, near-blank paper),
 *   - it fits the note text ([MIN_NOTE_WIDTH_FRACTION] and note height),
 *   - it does not overlap any panel border or another placed note.
 *
 * Among qualifying adjacent sites, the one with the smallest edge distance
 * to the subject panel wins (ties broken by preference order a > b > c).
 * Far page-edge margins are candidates ONLY when no adjacent site
 * qualifies, and that fallback is named `distant-placement:<edge>` in the
 * placement result and logged by the caller.
 */
object MarginNotes {

    const val MAX_INK_FRACTION = 0.02
    const val MIN_STRIP_FRACTION = 0.055f
    const val NOTE_FONT_FRACTION_OF_PAGE = 0.018f
    const val MIN_NOTE_WIDTH_FRACTION = 0.10f
    const val DEFAULT_NOTE_HEIGHT_FRACTION = 0.030f
    const val EDGE_PAD = 0.004f

    data class RectF(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
        val width: Float get() = x2 - x1
        val height: Float get() = y2 - y1
        val cx: Float get() = (x1 + x2) / 2f
        val cy: Float get() = (y1 + y2) / 2f
    }

    data class Placement(
        val bubbleId: Int,
        val number: Int,
        val rect: RectF,
        val stripName: String,
        val distanceToSubject: Float = 0f
    ) {
        val isDistant: Boolean get() = stripName.startsWith("distant-placement")
    }

    data class Result(
        val placements: List<Placement>,
        val unplacedIds: List<Int>
    )

    /** The four far page-edge strips, used only as distant-placement fallback. */
    fun strips(): List<Pair<String, RectF>> = listOf(
        "top" to RectF(0f, 0f, 1f, MIN_STRIP_FRACTION),
        "bottom" to RectF(0f, 1f - MIN_STRIP_FRACTION, 1f, 1f),
        "left" to RectF(0f, 0f, MIN_STRIP_FRACTION, 1f),
        "right" to RectF(1f - MIN_STRIP_FRACTION, 0f, 1f, 1f)
    )

    /**
     * Note rect inside a far page-edge strip, anchored beside [label] on
     * the cross axis and clamped inside the strip and page.
     */
    fun noteRectIn(stripName: String, strip: RectF, label: RectF, noteWidth: Float): RectF {
        val w = noteWidth.coerceAtMost(0.46f)
        return if (stripName == "top" || stripName == "bottom") {
            val x1 = (label.cx - w / 2f).coerceIn(EDGE_PAD, 1f - w - EDGE_PAD)
            RectF(x1, strip.y1 + EDGE_PAD, x1 + w, strip.y2 - EDGE_PAD)
        } else {
            val h = strip.height.coerceAtMost(0.20f)
            val y1 = (label.cy - h / 2f).coerceIn(EDGE_PAD, 1f - h - EDGE_PAD)
            RectF(strip.x1 + EDGE_PAD, y1, strip.x2 - EDGE_PAD, y1 + h)
        }
    }

    /**
     * Resolve the subject panel for [label] from [panels]. If [panels] is
     * empty (no panel detector in app), falls back to [label] itself.
     */
    fun subjectPanel(label: RectF, panels: List<RectF>): RectF {
        if (panels.isEmpty()) return label
        val containing = panels.filter {
            label.cx >= it.x1 && label.cx <= it.x2 && label.cy >= it.y1 && label.cy <= it.y2
        }
        if (containing.isNotEmpty()) {
            return containing.minBy { it.width * it.height }
        }
        val overlapping = panels.maxByOrNull { intersectionArea(label, it) }
        if (overlapping != null && intersectionArea(label, overlapping) > 0f) {
            return overlapping
        }
        return panels.minBy { distance(it, label) }
    }

    private data class Candidate(
        val pref: Int,
        val name: String,
        val rect: RectF
    )

    private fun adjacentCandidates(
        subject: RectF,
        label: RectF,
        w: Float,
        h: Float,
        panels: List<RectF>
    ): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val xCentered = (label.cx - w / 2f).coerceIn(EDGE_PAD, 1f - w - EDGE_PAD)

        // (a) Directly above subject panel
        val aboveY2 = subject.y1 - EDGE_PAD
        val aboveY1 = aboveY2 - h
        if (aboveY1 >= EDGE_PAD) {
            out += Candidate(0, "above", RectF(xCentered, aboveY1, xCentered + w, aboveY2))
        }

        // (b) Directly below subject panel
        val belowY1 = subject.y2 + EDGE_PAD
        val belowY2 = belowY1 + h
        if (belowY2 <= 1f - EDGE_PAD) {
            out += Candidate(1, "below", RectF(xCentered, belowY1, xCentered + w, belowY2))
        }

        // (c) Gutter between subject panel and its neighbours
        for (p in panels) {
            if (p == subject) continue
            val horizOverlap = min(subject.x2, p.x2) > max(subject.x1, p.x1)
            if (horizOverlap) {
                if (p.y2 <= subject.y1) {
                    val gTop = p.y2 + EDGE_PAD
                    val gBot = subject.y1 - EDGE_PAD
                    if (gBot - gTop >= h) {
                        out += Candidate(2, "gutter", RectF(xCentered, gBot - h, xCentered + w, gBot))
                    }
                }
                if (p.y1 >= subject.y2) {
                    val gTop = subject.y2 + EDGE_PAD
                    val gBot = p.y1 - EDGE_PAD
                    if (gBot - gTop >= h) {
                        out += Candidate(2, "gutter", RectF(xCentered, gTop, xCentered + w, gTop + h))
                    }
                }
            }
            val vertOverlap = min(subject.y2, p.y2) > max(subject.y1, p.y1)
            if (vertOverlap) {
                val yCentered = (label.cy - h / 2f).coerceIn(EDGE_PAD, 1f - h - EDGE_PAD)
                if (p.x2 <= subject.x1) {
                    val gLeft = p.x2 + EDGE_PAD
                    val gRight = subject.x1 - EDGE_PAD
                    if (gRight - gLeft >= w && w >= MIN_NOTE_WIDTH_FRACTION) {
                        out += Candidate(2, "gutter", RectF(gRight - w, yCentered, gRight, yCentered + h))
                    }
                }
                if (p.x1 >= subject.x2) {
                    val gLeft = subject.x2 + EDGE_PAD
                    val gRight = p.x1 - EDGE_PAD
                    if (gRight - gLeft >= w && w >= MIN_NOTE_WIDTH_FRACTION) {
                        out += Candidate(2, "gutter", RectF(gLeft, yCentered, gLeft + w, yCentered + h))
                    }
                }
            }
        }
        return out
    }

    /**
     * Place every LABEL bubble (numbered in manga reading order as given).
     * [inkFraction] measures darkness in a normalized rect (0 = blank).
     * [panels] are normalized panel bounding boxes when available; if empty,
     * placement is relative to the LABEL unit's own box.
     */
    fun place(
        labels: List<Bubble>,
        noteWidthFor: (Bubble) -> Float,
        inkFraction: (RectF) -> Double,
        panels: List<RectF> = emptyList(),
        noteHeightFor: (Bubble) -> Float = { DEFAULT_NOTE_HEIGHT_FRACTION }
    ): Result {
        val placedRects = mutableListOf<RectF>()
        val placements = mutableListOf<Placement>()
        val unplaced = mutableListOf<Int>()

        labels.forEachIndexed { index, bubble ->
            val label = RectF(bubble.x1, bubble.y1, bubble.x2, bubble.y2)
            val subject = subjectPanel(label, panels)
            val w = noteWidthFor(bubble).coerceIn(MIN_NOTE_WIDTH_FRACTION, 0.46f)
            val h = noteHeightFor(bubble).coerceIn(0.018f, 0.15f)

            fun qualifies(rect: RectF): Boolean {
                if (rect.x1 < 0f || rect.y1 < 0f || rect.x2 > 1f || rect.y2 > 1f) return false
                if (rect.width < MIN_NOTE_WIDTH_FRACTION) return false
                if (panels.any { overlaps(it, rect) }) return false
                if (panels.isEmpty() && overlaps(label, rect)) return false
                if (placedRects.any { overlaps(it, rect) }) return false
                return inkFraction(rect) <= MAX_INK_FRACTION
            }

            val adjacent = adjacentCandidates(subject, label, w, h, panels)
                .filter { qualifies(it.rect) }
                .sortedWith(
                    compareBy<Candidate>(
                        { (edgeDistance(it.rect, subject) * 10000f).toInt() },
                        { it.pref }
                    )
                )

            val chosen: Pair<String, RectF>? = if (adjacent.isNotEmpty()) {
                adjacent.first().let { it.name to it.rect }
            } else {
                strips()
                    .map { (name, strip) -> "distant-placement:$name" to noteRectIn(name, strip, label, w) }
                    .filter { (_, rect) -> qualifies(rect) }
                    .minByOrNull { (_, rect) -> edgeDistance(rect, subject) }
            }

            if (chosen == null) {
                unplaced += bubble.id
            } else {
                val (siteName, rect) = chosen
                val dist = edgeDistance(rect, subject)
                placedRects += rect
                placements += Placement(bubble.id, index + 1, rect, siteName, dist)
            }
        }
        return Result(placements, unplaced)
    }

    /** Shortest Euclidean distance between the edges of [a] and [b]. */
    fun edgeDistance(a: RectF, b: RectF): Float {
        val dx = max(0f, max(b.x1 - a.x2, a.x1 - b.x2))
        val dy = max(0f, max(b.y1 - a.y2, a.y1 - b.y2))
        return hypot(dx, dy)
    }

    private fun intersectionArea(a: RectF, b: RectF): Float {
        val ix = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
        val iy = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        return ix * iy
    }

    private fun overlaps(a: RectF, b: RectF): Boolean =
        a.x1 < b.x2 && b.x1 < a.x2 && a.y1 < b.y2 && b.y1 < a.y2

    /** English note line for a label: its translation, never its source. */
    fun noteText(number: Int, bubble: Bubble): String {
        val en = bubble.translated.ifBlank { bubble.text }
        return "TL NOTE $number: $en"
    }

    internal fun distance(a: RectF, b: RectF): Float =
        abs(a.cx - b.cx) + abs(a.cy - b.cy)
}
