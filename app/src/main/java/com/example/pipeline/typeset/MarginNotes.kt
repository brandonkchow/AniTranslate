package com.example.pipeline.typeset

import com.example.data.models.Bubble
import kotlin.math.abs

/**
 * Margin-note placement for LABEL units (Commander ruling 2026-11-27,
 * prompt 20261128 Item 1): a diagram label is never wiped or typeset in
 * place. Its English goes in a numbered TL NOTE in a page margin, anchored
 * to the nearest qualifying margin, and only where that margin is clear.
 *
 * A margin strip qualifies when it is wide/tall enough for legible note
 * text and its measured ink fraction is at or below [MAX_INK_FRACTION]
 * (near-blank paper; panel borders and art disqualify it). When no strip
 * qualifies, the label is reported unplaced instead of squeezing text
 * over art — the caller names the page.
 *
 * Pure geometry + an ink probe, so the rule is unit-testable without a
 * bitmap: the probe returns the fraction of dark pixels in a rect.
 */
object MarginNotes {

    const val MAX_INK_FRACTION = 0.02
    const val MIN_STRIP_FRACTION = 0.055f
    const val NOTE_FONT_FRACTION_OF_PAGE = 0.018f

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
        val stripName: String
    )

    data class Result(
        val placements: List<Placement>,
        val unplacedIds: List<Int>
    )

    /** The four page-edge strips, in reading preference order. */
    fun strips(): List<Pair<String, RectF>> = listOf(
        "top" to RectF(0f, 0f, 1f, MIN_STRIP_FRACTION),
        "bottom" to RectF(0f, 1f - MIN_STRIP_FRACTION, 1f, 1f),
        "left" to RectF(0f, 0f, MIN_STRIP_FRACTION, 1f),
        "right" to RectF(1f - MIN_STRIP_FRACTION, 0f, 1f, 1f)
    )

    /**
     * Note rect inside a strip, anchored beside [label]: same centre line
     * as the label on the cross axis, clamped inside the strip and page.
     * Width is capped so a note stays a margin note, not a caption block.
     */
    fun noteRectIn(stripName: String, strip: RectF, label: RectF, noteWidth: Float): RectF {
        val w = noteWidth.coerceAtMost(0.46f)
        return if (stripName == "top" || stripName == "bottom") {
            val x1 = (label.cx - w / 2f).coerceIn(0.004f, 1f - w - 0.004f)
            RectF(x1, strip.y1 + 0.004f, x1 + w, strip.y2 - 0.004f)
        } else {
            val h = strip.height.coerceAtMost(0.20f)
            val y1 = (label.cy - h / 2f).coerceIn(0.004f, 1f - h - 0.004f)
            RectF(strip.x1 + 0.004f, y1, strip.x2 - 0.004f, y1 + h)
        }
    }

    /**
     * Place every LABEL bubble (numbered in manga reading order as given).
     * [inkFraction] measures darkness in a normalized rect (0 = blank).
     * A candidate rect qualifies only when it is clear AND wide enough
     * for horizontal note text ([MIN_NOTE_WIDTH_FRACTION] — a 5.5% side
     * strip on a narrow page fails this, which is the point), and does
     * not overlap a note already placed. A label with no qualifying
     * rect is unplaced: the page is reported, never squeezed over art.
     */
    fun place(
        labels: List<Bubble>,
        noteWidthFor: (Bubble) -> Float,
        inkFraction: (RectF) -> Double
    ): Result {
        val placedRects = mutableListOf<RectF>()
        val placements = mutableListOf<Placement>()
        val unplaced = mutableListOf<Int>()
        labels.forEachIndexed { index, bubble ->
            val label = RectF(bubble.x1, bubble.y1, bubble.x2, bubble.y2)
            val options = strips()
                .map { (name, strip) -> name to noteRectIn(name, strip, label, noteWidthFor(bubble)) }
                .filter { (_, rect) -> rect.width >= MIN_NOTE_WIDTH_FRACTION }
                .filter { (_, rect) -> inkFraction(rect) <= MAX_INK_FRACTION }
                .filter { (_, rect) -> placedRects.none { overlaps(it, rect) } }
                .sortedBy { (_, rect) ->
                    val dx = rect.cx - label.cx
                    val dy = rect.cy - label.cy
                    dx * dx + dy * dy
                }
            val chosen = options.firstOrNull()
            if (chosen == null) {
                unplaced += bubble.id
            } else {
                placedRects += chosen.second
                placements += Placement(bubble.id, index + 1, chosen.second, chosen.first)
            }
        }
        return Result(placements, unplaced)
    }

    const val MIN_NOTE_WIDTH_FRACTION = 0.10f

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
