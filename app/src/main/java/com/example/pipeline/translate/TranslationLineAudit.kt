package com.example.pipeline.translate

/**
 * Names source-text lines a translation does not cover.
 *
 * A merged unit can carry several lines of source text in one crop. When its translation
 * comes back with fewer text lines, the missing lines must be named where the loss happens
 * instead of vanishing silently between the unit's source text and its translation.
 *
 * Pure Kotlin, no Android dependencies, so it is fully unit-testable.
 */
internal object TranslationLineAudit {

    /** Source lines a translation left uncovered. */
    data class LineLoss(
        val unitId: Int,
        val sourceLines: Int,
        val translatedLines: Int
    ) {
        /** How many source lines have no translated counterpart. */
        val lostLines: Int get() = sourceLines - translatedLines
    }

    /**
     * Compare a unit's source text against its translation, line by line.
     *
     * @return the loss, or null when every source line is covered.
     */
    fun audit(unitId: Int, source: String, translated: String): LineLoss? {
        val sourceLines = textLineCount(source)
        if (sourceLines == 0) return null
        val translatedLines = textLineCount(translated)
        return if (translatedLines < sourceLines) {
            LineLoss(unitId, sourceLines, translatedLines)
        } else {
            null
        }
    }

    /** A unit's source text beside the translation that will actually ship. */
    data class UnitText(
        val id: Int,
        val source: String,
        val translated: String
    )

    /** Audit every unit's shipped text; one loss per unit that left lines uncovered. */
    fun auditAll(units: List<UnitText>): List<LineLoss> =
        units.mapNotNull { audit(it.id, it.source, it.translated) }

    /** Non-blank lines in [text]; blank padding lines are layout, not content. */
    fun textLineCount(text: String): Int = text.split("\n").count { it.isNotBlank() }
}
