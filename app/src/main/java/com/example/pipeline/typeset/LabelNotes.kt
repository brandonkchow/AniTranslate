package com.example.pipeline.typeset

/**
 * Adjacent note placement for diagram labels.
 *
 * A label's own pixels are never painted over, so its English ships in a
 * note rect next to the label box: above by default, below when above would
 * leave the page or hit another unit, then the right and left gutters. The
 * label box itself is always an obstacle, so a placed note never overlaps
 * the label's own pixels. When no candidate fits on the page clear of every
 * obstacle, there is no note: fail closed.
 *
 * Pure geometry in page pixels; the caller supplies the note size and the
 * obstacle set (other units plus already-placed notes).
 */
object LabelNotes {

    /**
     * First fitting candidate in above/below/right/left order, or null.
     *
     * Above and below centre on the label and clamp horizontally into the
     * page; the gutters centre vertically and clamp into the page. [gap] is
     * the clear space kept between the note and the label box.
     */
    fun placeNote(
        label: Typesetter.PlacedRect,
        noteWidth: Float,
        noteHeight: Float,
        pageWidth: Float,
        pageHeight: Float,
        obstacles: List<Typesetter.PlacedRect>,
        gap: Float = 8f
    ): Typesetter.PlacedRect? {
        if (noteWidth <= 0f || noteHeight <= 0f) return null
        if (pageWidth <= 0f || pageHeight <= 0f) return null
        if (noteWidth > pageWidth || noteHeight > pageHeight) return null
        if (gap < 0f) return null

        val cx = (label.left + label.right) / 2f
        val cy = (label.top + label.bottom) / 2f
        val aboveLeft = (cx - noteWidth / 2f).coerceIn(0f, pageWidth - noteWidth)
        val above = Typesetter.PlacedRect(
            aboveLeft, label.top - gap - noteHeight,
            aboveLeft + noteWidth, label.top - gap
        )
        val belowTop = label.bottom + gap
        val below = Typesetter.PlacedRect(
            aboveLeft, belowTop,
            aboveLeft + noteWidth, belowTop + noteHeight
        )
        val gutterTop = (cy - noteHeight / 2f).coerceIn(0f, pageHeight - noteHeight)
        val right = Typesetter.PlacedRect(
            label.right + gap, gutterTop,
            label.right + gap + noteWidth, gutterTop + noteHeight
        )
        val left = Typesetter.PlacedRect(
            label.left - gap - noteWidth, gutterTop,
            label.left - gap, gutterTop + noteHeight
        )
        return listOf(above, below, right, left).firstOrNull { r ->
            r.left >= 0f && r.top >= 0f && r.right <= pageWidth && r.bottom <= pageHeight &&
                obstacles.none { it.intersects(r) }
        }
    }
}
