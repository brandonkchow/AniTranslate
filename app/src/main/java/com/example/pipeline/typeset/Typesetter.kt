package com.example.pipeline.typeset

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.utils.FontHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

object Typesetter {

    /** Test/render-proof hook: receives the one layout decision per unit. */
    internal var onLayoutDecided: ((bubbleId: Int, bubbleType: String, decidedText: String, lines: List<String>, hyphenated: Boolean, fontSizePx: Float, phase: String, lineCount: Int, occupancy: Double) -> Unit)? = null

    /**
     * Boundary gate, occupancy floor: the placed text block (widest
     * drawn line x layout height) must cover at least this fraction of
     * the grown interior. Units below it whose size already hit the
     * search ceiling are grown whole-word until they reach it; units
     * the box itself constrains (short of the ceiling) are left alone,
     * so accepted small lines keep their decided size.
     */
    internal const val MIN_OCCUPANCY = 0.20

    /**
     * Placed text block in page pixels: the ink rect (widest drawn
     * line x layout height), centred exactly the way the draw pass
     * centres it. The boundary gate compares these rects: every
     * painted unit's rect stays inside its own box, and no two
     * painted units' rects intersect.
     */
    data class PlacedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        /** Strict positive-area overlap; edge-touching blocks do not intersect. */
        fun intersects(other: PlacedRect): Boolean =
            left < other.right && right > other.left && top < other.bottom && bottom > other.top

        fun inside(boxLeft: Float, boxTop: Float, boxRight: Float, boxBottom: Float): Boolean =
            left >= boxLeft && top >= boxTop && right <= boxRight && bottom <= boxBottom

        val area: Float get() = (right - left).coerceAtLeast(0f) * (bottom - top).coerceAtLeast(0f)

        /** This rect grown by [margin] on every side (halo paint reach). */
        fun inflated(margin: Float): PlacedRect =
            PlacedRect(left - margin, top - margin, right + margin, bottom + margin)
    }

    /**
     * The layout outcome of one [typesetBubbles] call, per bubble id,
     * returned with the bitmap (never stored on this singleton: pages
     * typeset concurrently, and a shared outcome map would leak one
     * page's distress into another page's retry decisions, bubble ids
     * being 1..N on every page). The space-aware retry loop
     * (SpaceAwareRetry) reads it: distress is a measured typeset
     * result — below preferred size, floor phases, hyphenation, font
     * at the readable minimum, clipping — not a character-count guess.
     *
     * A reported unit ([reported]) could not be placed inside its own
     * enclosure at a readable size, or could not clear a neighbour
     * even at the readable floor: it paints nothing ([rect] is null)
     * and the run log names it instead of paint overflowing.
     */
    data class LayoutOutcome(
        val bubbleId: Int,
        val phase: String,
        val hyphenated: Boolean,
        val fontSizePx: Float,
        val preferredSizePx: Float,
        val minReadablePx: Float,
        val clipped: Boolean,
        val reported: Boolean = false,
        val rect: PlacedRect? = null
    )

    data class TypesetResult(
        val bitmap: Bitmap,
        val outcomes: Map<Int, LayoutOutcome>
    )

    /**
     * Deliberate shout detection: a balloon (not floating/non-balloon) is a shout
     * when it carries shout punctuation (`!`, `！`, `――`, `--`) in either the
     * English or Japanese text AND is a compact utterance (`<= 25` chars).
     * Long multi-clause sentences with `!` (e.g. 30–67 char conversational lines)
     * remain normal speech so they are neither uppercased nor forced onto the
     * shout size floor.
     */
    internal fun isShoutBubble(bubble: Bubble, rawText: String): Boolean {
        if (bubble.isNonBalloon || bubble.type.equals("floating", ignoreCase = true)) return false
        if (rawText.length > 25) return false
        return hasShoutPunctuation(rawText) || hasShoutPunctuation(bubble.text)
    }

    private fun hasShoutPunctuation(s: String): Boolean =
        s.contains("!") || s.contains("！") || s.contains("――") || s.contains("--")

    private fun medianOf(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    private data class PreparedBubble(
        val bubble: Bubble,
        val leftPx: Float,
        val topPx: Float,
        val rightPx: Float,
        val bottomPx: Float,
        val boxWidth: Float,
        val boxHeight: Float,
        val aspectRatio: Float,
        val isFloating: Boolean,
        val isShout: Boolean,
        val text: String,
        val availableWidth: Int,
        val availableHeight: Float,
        val grownWidth: Int,
        val grownHeight: Float,
        val maxLines: Int,
        val baseSizePx: Float,
        val preferredSizePx: Float,
        val minReadablePx: Float,
        var choice: LayoutChoice? = null,
        var maxSizePx: Float = 0f,
        var reported: Boolean = false,
        var reportReason: String = ""
    )

    suspend fun typesetBubbles(
        context: Context,
        wipedBitmap: Bitmap,
        bubbles: List<Bubble>
    ): TypesetResult = withContext(Dispatchers.Default) {
        val resultBitmap = wipedBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(resultBitmap)
        val typeface = FontHelper.getComicTypeface(context)
        val outcomes = mutableMapOf<Int, LayoutOutcome>()

        val bmpW = wipedBitmap.width
        val bmpH = wipedBitmap.height
        val densityScale = max(1.0f, max(bmpW, bmpH) / 1000f)

        val prepared = mutableListOf<PreparedBubble>()
        val labelUnits = mutableListOf<Bubble>()
        for (bubble in bubbles) {
            if (!bubble.visible) continue

            // Diagram labels are not typeset in place: their English ships as
            // an adjacent note (label pass below). Skipped here, the label
            // boxes join the obstacle set, so no neighbour paints over them.
            if (bubble.textClass == TextClass.LABEL) {
                // A restored label keeps its art untouched and takes no note.
                if (!bubble.isRestored) labelUnits += bubble
                continue
            }

            // Out-of-scope types only (side_text). Free text (floating, detector
            // text_free) is typeset inside its own extent box (BACKLOG:13).
            // A RESTORED unit keeps its original Japanese: never drawn over.
            if (bubble.isNonBalloon || bubble.isRestored) continue

            val rawText = bubble.translated.ifBlank { bubble.text }
            if (rawText.isBlank()) continue

            val leftPx = bubble.x1 * bmpW
            val topPx = bubble.y1 * bmpH
            val rightPx = bubble.x2 * bmpW
            val bottomPx = bubble.y2 * bmpH

            val boxWidth = (rightPx - leftPx).coerceAtLeast(24f)
            val boxHeight = (bottomPx - topPx).coerceAtLeast(24f)
            val aspectRatio = boxWidth / boxHeight

            val isShout = isShoutBubble(bubble, rawText)
            val text = if (isShout && !rawText.all { it.isUpperCase() }) {
                rawText.uppercase()
            } else {
                rawText
            }

            val isFloating = bubble.type.equals("floating", ignoreCase = true)

            // Elliptical safety inset: Speech bubbles are oval, so horizontal padding is wider near corners.
            // A free-text extent is the Japanese block itself (BACKLOG:13): no oval inset,
            // the full box is the write area, and text is fitted inside it.
            val horizontalPadding = if (isFloating) (boxWidth * 0.04f).coerceAtLeast(2f * densityScale)
                else (boxWidth * (if (aspectRatio < 0.7f) 0.12f else 0.15f)).coerceAtLeast(4f * densityScale)
            val verticalPadding = if (isFloating) (boxHeight * 0.04f).coerceAtLeast(2f * densityScale)
                else (boxHeight * 0.10f).coerceAtLeast(4f * densityScale)

            val availableWidth = (boxWidth - (horizontalPadding * 2)).toInt().coerceAtLeast(16)
            val availableHeight = (boxHeight - (verticalPadding * 2)).coerceAtLeast(16f)

            // Dynamic maxLines based on aspect ratio (free text may wrap tighter
            // inside its small extent rather than grow out of it)
            val maxLines = when {
                isFloating && aspectRatio < 0.6f -> 10
                aspectRatio < 0.6f -> 8
                aspectRatio < 0.9f -> 6
                aspectRatio > 1.8f -> 3
                else -> 4
            }

            val baseSizePx = bubble.fontSizeSp * densityScale * (if (isShout) 1.10f else 1.0f)
            val preferredSizePx = baseSizePx * BubbleBudget.PREFERRED_FONT_FRACTION
            val minReadablePx = if (isFloating) (baseSizePx * 0.25f).coerceAtLeast(6f * densityScale)
                else (baseSizePx * 0.40f).coerceAtLeast(9f * densityScale)

            // Interior clip/occupancy extent: 90% of the bubble box for balloons,
            // or the extent minus a hairline inset for free text.
            val grownWidth = if (isFloating) (boxWidth - 4f * densityScale).toInt().coerceAtLeast(availableWidth)
                else (boxWidth * 0.90f).toInt().coerceAtLeast(availableWidth)
            val grownHeight = if (isFloating) (boxHeight - 4f * densityScale).coerceAtLeast(availableHeight)
                else (boxHeight * 0.90f).coerceAtLeast(availableHeight)

            prepared += PreparedBubble(
                bubble = bubble,
                leftPx = leftPx,
                topPx = topPx,
                rightPx = rightPx,
                bottomPx = bottomPx,
                boxWidth = boxWidth,
                boxHeight = boxHeight,
                aspectRatio = aspectRatio,
                isFloating = isFloating,
                isShout = isShout,
                text = text,
                availableWidth = availableWidth,
                availableHeight = availableHeight,
                grownWidth = grownWidth,
                grownHeight = grownHeight,
                maxLines = maxLines,
                baseSizePx = baseSizePx,
                preferredSizePx = preferredSizePx,
                minReadablePx = minReadablePx
            )
        }

        // Pass 1: Lay out all non-shout units to measure the page's median English speech size.
        val calmSpeechSizes = mutableListOf<Float>()
        for (p in prepared) {
            if (p.isShout) continue
            p.maxSizePx = p.baseSizePx * 1.30f
            val choice = calculateBestLayout(
                text = p.text,
                availableWidth = p.availableWidth,
                availableHeight = p.availableHeight,
                grownWidth = p.grownWidth,
                grownHeight = p.grownHeight,
                maxSizePx = p.maxSizePx,
                minSizePx = p.minReadablePx,
                typeface = typeface,
                maxLines = p.maxLines,
                isShout = false
            )
            p.choice = choice
            if (!p.isFloating) {
                calmSpeechSizes += choice.paint.textSize
            }
        }
        val pageMedianSpeechPx = medianOf(calmSpeechSizes)

        // Pass 2: Lay out shout bubbles with a size floor at the page's median English speech size.
        for (p in prepared) {
            if (!p.isShout) continue
            val shoutFloorPx = max(p.minReadablePx, pageMedianSpeechPx)
            val shoutMaxPx = max(p.baseSizePx * 1.30f, pageMedianSpeechPx * 1.25f)
            p.maxSizePx = shoutMaxPx
            p.choice = calculateBestLayout(
                text = p.text,
                availableWidth = p.availableWidth,
                availableHeight = p.availableHeight,
                grownWidth = p.grownWidth,
                grownHeight = p.grownHeight,
                maxSizePx = shoutMaxPx,
                minSizePx = shoutFloorPx,
                typeface = typeface,
                maxLines = p.maxLines,
                isShout = true,
                narrowBubble = p.aspectRatio < 0.7f,
                fallbackMinSizePx = p.minReadablePx
            )
        }

        // Pass 3: boundary gate. Units are decided independently above;
        // here each unit is gated in page order. A unit whose text block
        // cannot sit inside its own grown interior at a readable size is
        // reported instead of painted outside. A cap-limited whole-word
        // unit below the occupancy floor grows until it occupies its
        // bubble. A unit whose placed block would overlap an already
        // placed neighbour shrinks until it clears, else it is reported.
        // Reported units keep their decided lines for the layout callback
        // and the retry loop, but paint nothing.
        val acceptedRects = mutableListOf<PlacedRect>()
        // Units that paint nothing keep their original art: their boxes are
        // obstacles from the start, so no neighbour's English (or its halo)
        // is ever drawn over preserved text.
        val preparedIds = prepared.mapTo(HashSet()) { it.bubble.id }
        for (bubble in bubbles) {
            if (!bubble.visible || bubble.id in preparedIds) continue
            acceptedRects += PlacedRect(
                bubble.x1 * bmpW, bubble.y1 * bmpH, bubble.x2 * bmpW, bubble.y2 * bmpH
            )
        }
        for (p in prepared) {
            val choice = p.choice ?: continue
            if (!fitsAtReadableFloor(choice, p.minReadablePx, p.grownWidth, p.grownHeight)) {
                p.reported = true
                p.reportReason = "does not fit its enclosure at a readable size"
                continue
            }
            val boosted = boostForOccupancy(
                text = p.text,
                availableWidth = p.availableWidth,
                availableHeight = p.availableHeight,
                grownWidth = p.grownWidth,
                grownHeight = p.grownHeight,
                choice = choice,
                maxSizePx = p.maxSizePx,
                typeface = typeface,
                maxLines = p.maxLines,
                isShout = p.isShout,
                stackWords = p.isShout && p.aspectRatio < 0.7f
            )
            p.choice = boosted
            val rect = placedRect(p.leftPx, p.topPx, p.boxWidth, p.boxHeight, boosted)
                .inflated(haloMargin(boosted.paint.textSize, densityScale))
            if (acceptedRects.any { it.intersects(rect) }) {
                val shrunk = shrinkToClear(
                    text = p.text,
                    availableWidth = p.availableWidth,
                    availableHeight = p.availableHeight,
                    grownWidth = p.grownWidth,
                    grownHeight = p.grownHeight,
                    currentSizePx = boosted.paint.textSize,
                    minReadablePx = p.minReadablePx,
                    typeface = typeface,
                    maxLines = p.maxLines,
                    isShout = p.isShout,
                    narrowBubble = p.isShout && p.aspectRatio < 0.7f,
                    boxLeft = p.leftPx,
                    boxTop = p.topPx,
                    boxWidth = p.boxWidth,
                    boxHeight = p.boxHeight,
                    densityScale = densityScale,
                    accepted = acceptedRects
                )
                if (shrunk == null) {
                    // The outcome carries the floor attempt, not the
                    // colliding size, so the retry loop reads distress
                    // (below preferred size) and can reword shorter.
                    p.choice = calculateBestLayout(
                        text = p.text,
                        availableWidth = p.availableWidth,
                        availableHeight = p.availableHeight,
                        grownWidth = p.grownWidth,
                        grownHeight = p.grownHeight,
                        maxSizePx = p.minReadablePx,
                        minSizePx = p.minReadablePx,
                        typeface = typeface,
                        maxLines = p.maxLines,
                        isShout = p.isShout,
                        narrowBubble = p.isShout && p.aspectRatio < 0.7f,
                        fallbackMinSizePx = p.minReadablePx
                    )
                    p.reported = true
                    p.reportReason = "still overlaps a neighbour unit at the readable floor"
                    continue
                }
                p.choice = shrunk
                acceptedRects += placedRect(p.leftPx, p.topPx, p.boxWidth, p.boxHeight, shrunk)
                    .inflated(haloMargin(shrunk.paint.textSize, densityScale))
            } else {
                acceptedRects += rect
            }
        }

        for (p in prepared) {
            val bubble = p.bubble
            val choice = p.choice ?: continue
            val optimalLayout = choice.layout
            val optimalPaint = choice.paint
            val layoutWidthUsed = choice.widthPx
            onLayoutDecided?.invoke(
                bubble.id, bubble.type, p.text, choice.lines, choice.hyphenated,
                choice.paint.textSize, choice.phase, choice.lines.size,
                occupancyOf(choice, p.grownWidth, p.grownHeight)
            )
            if (p.reported) {
                outcomes[bubble.id] = LayoutOutcome(
                    bubbleId = bubble.id,
                    phase = choice.phase,
                    hyphenated = choice.hyphenated,
                    fontSizePx = choice.paint.textSize,
                    preferredSizePx = p.preferredSizePx,
                    minReadablePx = p.minReadablePx,
                    clipped = false,
                    reported = true,
                    rect = null
                )
                android.util.Log.w(
                    "Typesetter",
                    "bubble #${bubble.id} type=${bubble.type} reported: ${p.reportReason} — left unpainted"
                )
                continue
            }
            outcomes[bubble.id] = LayoutOutcome(
                bubbleId = bubble.id,
                phase = choice.phase,
                hyphenated = choice.hyphenated,
                fontSizePx = choice.paint.textSize,
                preferredSizePx = p.preferredSizePx,
                minReadablePx = p.minReadablePx,
                clipped = optimalLayout.height > p.grownHeight || optimalLayout.width > p.grownWidth,
                reported = false,
                rect = placedRect(p.leftPx, p.topPx, p.boxWidth, p.boxHeight, choice)
            )

            // Dual-Pass Rendering:
            // Pass 1: Crisp white outer stroke halo (guarantees readability on screentones & dark art)
            val strokeWidthPx = (optimalPaint.textSize * 0.16f).coerceIn(2.5f * densityScale, 6.0f * densityScale)
            val strokePaint = TextPaint(optimalPaint).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeWidthPx
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = Color.WHITE
            }

            // Stroke pass is built from the same decided text and width as the
            // fill pass, so it cannot re-wrap (or re-split) a word.
            val strokeLayout = StaticLayout.Builder
                .obtain(choice.text, 0, choice.text.length, strokePaint, layoutWidthUsed)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 0.92f)
                .setIncludePad(false)
                .setMaxLines(choice.lines.size.coerceAtLeast(1))
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            // Draw centered within the unit's extent: Stroke first, then solid fill.
            // Render check (BACKLOG:13): flag any layout that could not be fitted
            // inside its extent even at the minimum size, then clip the draw to
            // the extent so no glyph is ever painted outside it.
            if (optimalLayout.height > p.grownHeight || optimalLayout.width > p.grownWidth) {
                android.util.Log.w(
                    "Typesetter",
                    "bubble #${bubble.id} type=${bubble.type} does not fit its extent: " +
                        "layout ${optimalLayout.width}x${optimalLayout.height} > available ${p.grownWidth}x${p.grownHeight.toInt()} — clipped to extent"
                )
            }
            canvas.save()
            canvas.clipRect(p.leftPx, p.topPx, p.rightPx, p.bottomPx)
            val textLayoutHeight = optimalLayout.height.toFloat()
            val textLayoutWidth = optimalLayout.width.toFloat()
            val drawX = p.leftPx + (p.boxWidth - textLayoutWidth) / 2f
            val drawY = p.topPx + (p.boxHeight - textLayoutHeight) / 2f

            canvas.translate(drawX, drawY)
            strokeLayout.draw(canvas)
            optimalLayout.draw(canvas)
            canvas.restore()
        }

        // Label pass: each diagram label's English ships as an opaque note
        // rect adjacent to the label box. The label art itself is never
        // wiped, and every note is clipped to its own rect, so label pixels
        // stay bit-identical and nothing paints outside a note. A label with
        // no translation, no readable fit, or no clear adjacent rect takes no
        // note (reported outcome, null rect) instead of a wrong one.
        val platePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val noteGap = 4f * densityScale
        val notePad = 4f * densityScale
        val maxNoteWidth = (bmpW * 0.34f).toInt().coerceAtLeast(60)
        val maxNoteHeight = (bmpH * 0.20f).coerceAtLeast(60f)
        for (label in labelUnits) {
            val text = label.translated.trim()
            val baseSizePx = label.fontSizeSp * densityScale
            val minReadablePx = max(baseSizePx * 0.5f, 6f * densityScale)
            if (text.isEmpty()) {
                outcomes[label.id] = LayoutOutcome(
                    bubbleId = label.id,
                    phase = "label-note",
                    hyphenated = false,
                    fontSizePx = 0f,
                    preferredSizePx = baseSizePx,
                    minReadablePx = minReadablePx,
                    clipped = false,
                    reported = true,
                    rect = null
                )
                continue
            }
            val choice = calculateBestLayout(
                text = text,
                availableWidth = maxNoteWidth,
                availableHeight = maxNoteHeight,
                grownWidth = maxNoteWidth,
                grownHeight = maxNoteHeight,
                maxSizePx = baseSizePx,
                minSizePx = minReadablePx,
                typeface = typeface,
                maxLines = 3
            )
            if (choice.paint.textSize < minReadablePx - 0.01f) {
                outcomes[label.id] = LayoutOutcome(
                    bubbleId = label.id,
                    phase = "label-note",
                    hyphenated = choice.hyphenated,
                    fontSizePx = choice.paint.textSize,
                    preferredSizePx = baseSizePx,
                    minReadablePx = minReadablePx,
                    clipped = false,
                    reported = true,
                    rect = null
                )
                continue
            }
            val (blockWidth, blockHeight) = textBlockSize(choice)
            val noteWidth = blockWidth + notePad * 2f
            val noteHeight = blockHeight + notePad * 2f
            val labelRect = PlacedRect(
                label.x1 * bmpW, label.y1 * bmpH, label.x2 * bmpW, label.y2 * bmpH
            )
            val note = LabelNotes.placeNote(
                label = labelRect,
                noteWidth = noteWidth,
                noteHeight = noteHeight,
                pageWidth = bmpW.toFloat(),
                pageHeight = bmpH.toFloat(),
                obstacles = acceptedRects + labelRect,
                gap = noteGap
            )
            onLayoutDecided?.invoke(
                label.id, label.type, text, choice.lines, choice.hyphenated,
                choice.paint.textSize, "label-note", choice.lines.size,
                occupancyOf(choice, maxNoteWidth, maxNoteHeight)
            )
            if (note == null) {
                outcomes[label.id] = LayoutOutcome(
                    bubbleId = label.id,
                    phase = "label-note",
                    hyphenated = choice.hyphenated,
                    fontSizePx = choice.paint.textSize,
                    preferredSizePx = baseSizePx,
                    minReadablePx = minReadablePx,
                    clipped = false,
                    reported = true,
                    rect = null
                )
                android.util.Log.w(
                    "Typesetter",
                    "label #${label.id} reported: no clear adjacent rect — left without a note"
                )
                continue
            }
            acceptedRects += note
            outcomes[label.id] = LayoutOutcome(
                bubbleId = label.id,
                phase = "label-note",
                hyphenated = choice.hyphenated,
                fontSizePx = choice.paint.textSize,
                preferredSizePx = baseSizePx,
                minReadablePx = minReadablePx,
                clipped = false,
                reported = false,
                rect = note
            )
            canvas.save()
            canvas.clipRect(note.left, note.top, note.right, note.bottom)
            canvas.drawRect(note.left, note.top, note.right, note.bottom, platePaint)
            canvas.translate(
                note.left + (noteWidth - choice.layout.width) / 2f,
                note.top + (noteHeight - choice.layout.height) / 2f
            )
            choice.layout.draw(canvas)
            canvas.restore()
        }

        TypesetResult(resultBitmap, outcomes)
    }

    /** The one word-break decision for a unit: every drawn layout uses it. */
    internal data class LayoutChoice(
        val layout: StaticLayout,
        val paint: TextPaint,
        val text: String,
        val lines: List<String>,
        val widthPx: Int,
        val hyphenated: Boolean,
        val phase: String
    )

    /**
     * Occupancy = text block / grown-bubble interior, where the text block
     * is (widest drawn StaticLayout line x layout height) and the interior
     * is the grown box (90% of the bubble box for balloons, the extent
     * minus a hairline inset for floating units). Permanent measurement
     * instrument for the occupancy floor.
     */
    internal fun occupancyOf(choice: LayoutChoice, grownWidth: Int, grownHeight: Float): Double {
        val widest = (0 until choice.layout.lineCount).maxOfOrNull { choice.layout.getLineWidth(it) } ?: 0f
        return (widest.toDouble() * choice.layout.height.toDouble()) / (grownWidth.toDouble() * grownHeight.toDouble())
    }

    /** Ink block size: widest drawn line x layout height (mirrors [occupancyOf]). */
    internal fun textBlockSize(choice: LayoutChoice): Pair<Float, Float> {
        val widest = (0 until choice.layout.lineCount).maxOfOrNull { choice.layout.getLineWidth(it) } ?: 0f
        return widest to choice.layout.height.toFloat()
    }

    /**
     * Half the drawn halo stroke for [sizePx]: paint reaches this far past
     * the modelled ink rect on every side, so boundary checks must use the
     * inflated rect, not the fill rect.
     */
    internal fun haloMargin(sizePx: Float, densityScale: Float): Float =
        (sizePx * 0.16f).coerceIn(2.5f * densityScale, 6.0f * densityScale) / 2f

    /**
     * The block [choice] will paint, in page pixels: the ink block
     * centred in the box exactly the way the draw pass centres it
     * (the drawn layout is centre-aligned, so the widest line sits
     * centred in the box).
     */
    internal fun placedRect(
        boxLeft: Float,
        boxTop: Float,
        boxWidth: Float,
        boxHeight: Float,
        choice: LayoutChoice
    ): PlacedRect {
        val (blockWidth, blockHeight) = textBlockSize(choice)
        val inkLeft = boxLeft + (boxWidth - blockWidth) / 2f
        val inkTop = boxTop + (boxHeight - blockHeight) / 2f
        return PlacedRect(inkLeft, inkTop, inkLeft + blockWidth, inkTop + blockHeight)
    }

    /**
     * A layout may only paint when it sits at or above the readable
     * floor and its text block fits the grown interior. Anything else
     * is a fit-or-report outcome, never an out-of-box layout.
     */
    private fun fitsAtReadableFloor(
        choice: LayoutChoice,
        minReadablePx: Float,
        grownWidth: Int,
        grownHeight: Float
    ): Boolean {
        if (choice.paint.textSize < minReadablePx - 0.01f) return false
        val (blockWidth, blockHeight) = textBlockSize(choice)
        return blockWidth <= grownWidth + 0.5f && blockHeight <= grownHeight + 0.5f
    }

    /**
     * Occupancy floor: grows a cap-limited whole-word layout step by
     * step until its block reaches [MIN_OCCUPANCY] of the grown
     * interior, stopping at the first size that both fits and reaches
     * the floor. Only the search ceiling holding the size down counts:
     * a layout short of the ceiling is constrained by the box itself
     * and is returned unchanged, as are hyphenated and last-resort
     * layouts, so the lettering order never hyphenates to chase size.
     */
    internal fun boostForOccupancy(
        text: String,
        availableWidth: Int,
        availableHeight: Float,
        grownWidth: Int,
        grownHeight: Float,
        choice: LayoutChoice,
        maxSizePx: Float,
        typeface: Typeface,
        maxLines: Int,
        isShout: Boolean,
        stackWords: Boolean = false
    ): LayoutChoice {
        if (choice.hyphenated) return choice
        if (choice.phase != "shrink" && choice.phase != "grow") return choice
        if (occupancyOf(choice, grownWidth, grownHeight) >= MIN_OCCUPANCY) return choice
        if (choice.paint.textSize < maxSizePx - 0.5f) return choice
        val targetText = stackedTarget(text, maxLines, stackWords)
        var best = choice
        var size = choice.paint.textSize + 0.5f
        repeat(12) {
            val grown = tryCandidate(
                targetText, text, availableWidth, availableHeight, size,
                typeface, maxLines, isShout, hyphenate = false, phase = "shrink"
            ) ?: tryCandidate(
                targetText, text, grownWidth, grownHeight, size,
                typeface, maxLines, isShout, hyphenate = false, phase = "grow"
            ) ?: return best
            best = grown
            if (occupancyOf(grown, grownWidth, grownHeight) >= MIN_OCCUPANCY) return grown
            size = size * 1.25f + 0.5f
        }
        return best
    }

    /**
     * Largest fresh layout at or below [currentSizePx] whose placed
     * block clears every rect in [accepted] while staying at or above
     * the readable floor inside the grown interior. Null when even the
     * floor still collides or cannot fit: the caller reports the unit.
     */
    private fun shrinkToClear(
        text: String,
        availableWidth: Int,
        availableHeight: Float,
        grownWidth: Int,
        grownHeight: Float,
        currentSizePx: Float,
        minReadablePx: Float,
        typeface: Typeface,
        maxLines: Int,
        isShout: Boolean,
        narrowBubble: Boolean,
        boxLeft: Float,
        boxTop: Float,
        boxWidth: Float,
        boxHeight: Float,
        densityScale: Float,
        accepted: List<PlacedRect>
    ): LayoutChoice? {
        var low = minReadablePx
        var high = currentSizePx - 0.5f
        if (high < low) return null
        var best: LayoutChoice? = null
        repeat(7) {
            if (low > high) return best
            val mid = (low + high) / 2f
            val candidate = calculateBestLayout(
                text = text,
                availableWidth = availableWidth,
                availableHeight = availableHeight,
                grownWidth = grownWidth,
                grownHeight = grownHeight,
                maxSizePx = mid,
                minSizePx = minReadablePx,
                typeface = typeface,
                maxLines = maxLines,
                isShout = isShout,
                narrowBubble = narrowBubble,
                fallbackMinSizePx = minReadablePx
            )
            val rect = placedRect(boxLeft, boxTop, boxWidth, boxHeight, candidate)
                .inflated(haloMargin(candidate.paint.textSize, densityScale))
            if (fitsAtReadableFloor(candidate, minReadablePx, grownWidth, grownHeight) &&
                accepted.none { it.intersects(rect) }
            ) {
                best = candidate
                low = mid + 0.25f
            } else {
                high = mid - 0.25f
            }
        }
        return best
    }

    private fun makePaint(sizePx: Float, typeface: Typeface, isShout: Boolean) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = sizePx
            this.typeface = typeface
            if (isShout) isFakeBoldText = true
            textAlign = Paint.Align.LEFT
        }

    private fun buildLayout(text: String, paint: TextPaint, widthPx: Int, lineCount: Int): StaticLayout =
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 0.92f)
            .setIncludePad(false)
            .setMaxLines(lineCount.coerceAtLeast(1))
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

    internal fun layoutLines(layout: StaticLayout): List<String> =
        (0 until layout.lineCount).map {
            layout.text.subSequence(layout.getLineStart(it), layout.getLineEnd(it)).toString().trim()
        }

    /** Narrow-shout shaping: one word per line when the words fit the line cap. */
    private fun stackedTarget(text: String, maxLines: Int, stackWords: Boolean): String {
        if (!stackWords) return text
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return if (words.size in 2..maxLines) words.joinToString("\n") else text
    }

    /**
     * One size trial: the whole-word (or, when [hyphenate],
     * syllable-hyphenated) wrap at [sizePx] fits [widthPx] x [heightPx].
     * A candidate is rejected when Android's own layout disagrees with the
     * decided lines — that disagreement is exactly a silent mid-word split.
     */
    private fun tryCandidate(
        targetText: String,
        originalText: String,
        widthPx: Int,
        heightPx: Float,
        sizePx: Float,
        typeface: Typeface,
        maxLines: Int,
        isShout: Boolean,
        hyphenate: Boolean,
        phase: String
    ): LayoutChoice? {
        val paint = makePaint(sizePx, typeface, isShout)
        val probe = TextPaint(paint)
        val wrap = WordWrap.wrap(targetText, widthPx.toFloat(), sizePx, hyphenate) { s, size ->
            probe.textSize = size
            probe.measureText(s)
        } ?: return null
        if (wrap.lines.size > maxLines) return null
        val layout = buildLayout(wrap.text, paint, widthPx, wrap.lines.size)
        if (layout.height > heightPx) return null
        if (layoutLines(layout) != wrap.lines) return null
        if (WordWrap.hasUnhyphenatedMidWordSplit(originalText, wrap.lines)) return null
        return LayoutChoice(layout, paint, wrap.text, wrap.lines, widthPx, wrap.hyphenated, phase)
    }

    /**
     * Largest size in [minSizePx, maxSizePx] whose whole-word (or, when
     * [hyphenate], syllable-hyphenated) wrap fits [widthPx] x [heightPx].
     * A candidate is rejected when Android's own layout disagrees with the
     * decided lines — that disagreement is exactly a silent mid-word split.
     */
    private fun searchLayout(
        text: String,
        widthPx: Int,
        heightPx: Float,
        maxSizePx: Float,
        minSizePx: Float,
        typeface: Typeface,
        maxLines: Int,
        isShout: Boolean,
        hyphenate: Boolean,
        phase: String,
        stackWords: Boolean = false
    ): LayoutChoice? {
        val targetText = stackedTarget(text, maxLines, stackWords)
        fun candidate(sizePx: Float): LayoutChoice? = tryCandidate(
            targetText, text, widthPx, heightPx, sizePx,
            typeface, maxLines, isShout, hyphenate, phase
        )

        var low = minSizePx
        var high = maxSizePx
        var best: LayoutChoice? = null
        // Binary search for optimal text size with 0.5px precision
        for (i in 0 until 8) {
            val mid = (low + high) / 2f
            val choice = candidate(mid)
            if (choice != null) {
                best = choice
                low = mid + 0.5f // Try larger font
            } else {
                high = mid - 0.5f // Try smaller font
            }
        }
        return best ?: candidate(minSizePx)
    }

    /**
     * Professional lettering order: (1) whole-word search in the available
     * box ("shrink"), with fit restored by rewording ([SpaceAwareRetry])
     * before hyphenation when size drops below preferred; for narrow shout
     * bubbles, stack one word per line to spend abundant height and, if the
     * oval inset still pinches below [minSizePx] (the page median floor),
     * widen to the 90% safe interior ([grownWidth] x [grownHeight], phase
     * "grow") before
     * relaxing the floor or hyphenating; (2) hyphenate at a syllable
     * ("hyphenate") as a last resort; (3) "floor-resort" (4px, more lines)
     * and nothing-fitted fallback under the same hyphenation rules.
     */
    internal fun calculateBestLayout(
        text: String,
        availableWidth: Int,
        availableHeight: Float,
        grownWidth: Int,
        grownHeight: Float,
        maxSizePx: Float,
        minSizePx: Float,
        typeface: Typeface,
        maxLines: Int,
        isShout: Boolean = false,
        narrowBubble: Boolean = false,
        fallbackMinSizePx: Float = minSizePx
    ): LayoutChoice {
        if (isShout && narrowBubble) {
            searchLayout(text, availableWidth, availableHeight, maxSizePx, minSizePx, typeface, maxLines, isShout = true, hyphenate = false, phase = "shrink", stackWords = true)
                ?.let { return it }
            searchLayout(text, grownWidth, grownHeight, maxSizePx, minSizePx, typeface, maxLines, isShout = true, hyphenate = false, phase = "grow", stackWords = true)
                ?.let { return it }
            searchLayout(text, grownWidth, grownHeight, maxSizePx, minSizePx, typeface, maxLines, isShout = true, hyphenate = false, phase = "grow", stackWords = false)
                ?.let { return it }
            searchLayout(text, grownWidth, grownHeight, minSizePx, fallbackMinSizePx, typeface, maxLines, isShout = true, hyphenate = false, phase = "grow", stackWords = true)
                ?.let { return it }
        }
        searchLayout(text, availableWidth, availableHeight, maxSizePx, minSizePx, typeface, maxLines, isShout, hyphenate = false, phase = "shrink")
            ?.let { return it }
        if (fallbackMinSizePx < minSizePx) {
            searchLayout(text, availableWidth, availableHeight, minSizePx, fallbackMinSizePx, typeface, maxLines, isShout, hyphenate = false, phase = "shrink")
                ?.let { return it }
        }
        val effectiveMin = min(minSizePx, fallbackMinSizePx)
        searchLayout(text, availableWidth, availableHeight, maxSizePx, effectiveMin, typeface, maxLines, isShout, hyphenate = true, phase = "hyphenate")
            ?.let { return it }
        searchLayout(text, grownWidth, grownHeight, effectiveMin, 4f, typeface, maxLines * 3, isShout, hyphenate = true, phase = "floor-resort")
            ?.let { return it }

        // Nothing fitted: emit the hyphenated wrap at the floor size anyway
        // (caller logs and clips to the extent) rather than a silent split.
        val paint = makePaint(effectiveMin, typeface, isShout)
        val probe = TextPaint(paint)
        val wrap = WordWrap.wrap(text, grownWidth.toFloat(), effectiveMin, hyphenate = true) { s, size ->
            probe.textSize = size
            probe.measureText(s)
        }
        val lines = wrap?.lines ?: listOf(text)
        val decidedText = wrap?.text ?: text
        return LayoutChoice(
            buildLayout(decidedText, paint, grownWidth, lines.size),
            paint, decidedText, lines, grownWidth, wrap?.hyphenated ?: false, "floor-resort"
        )
    }
}

