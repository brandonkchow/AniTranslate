package com.example

import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.pipeline.detect.TextClassifier
import com.example.pipeline.typeset.MarginNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarginNotesTest {

    private fun label(id: Int, box: List<Float>, en: String) = Bubble(
        id = id, text = "label", box = box, vertical = false,
        translated = en, type = "label", textClass = TextClass.LABEL
    )

    @Test
    fun classifier_keys_label_on_explicit_type_only() {
        val typed = Bubble(id = 1, text = "プラス", box = listOf(0.6f, 0.3f, 0.8f, 0.38f), vertical = false, type = "label")
        assertEquals(TextClass.LABEL, TextClassifier.classify(typed))
        val untyped = Bubble(id = 2, text = "プラス", box = listOf(0.6f, 0.3f, 0.8f, 0.38f), vertical = false, type = "floating")
        assertTrue(TextClassifier.classify(untyped) != TextClass.LABEL)
    }

    @Test
    fun clear_top_margin_places_numbered_note() {
        val labels = listOf(label(1, listOf(0.65f, 0.30f, 0.83f, 0.38f), "Plus — a good spirit"))
        val result = MarginNotes.place(labels, noteWidthFor = { 0.30f }, inkFraction = { 0.0 })
        assertEquals(1, result.placements.size)
        assertEquals(1, result.placements[0].number)
        assertTrue(result.unplacedIds.isEmpty())
        // note rect sits in a page-edge strip, never over the label box
        val r = result.placements[0].rect
        assertTrue(r.y2 <= MarginNotes.MIN_STRIP_FRACTION + 0.001f || r.x1 >= 1f - MarginNotes.MIN_STRIP_FRACTION - 0.001f || r.y1 >= 1f - MarginNotes.MIN_STRIP_FRACTION - 0.001f || r.x2 <= MarginNotes.MIN_STRIP_FRACTION + 0.001f)
    }

    @Test
    fun inked_margins_report_unplaced_instead_of_squeezing() {
        val labels = listOf(label(1, listOf(0.65f, 0.30f, 0.83f, 0.38f), "Plus"))
        val result = MarginNotes.place(labels, noteWidthFor = { 0.30f }, inkFraction = { 0.50 })
        assertTrue(result.placements.isEmpty())
        assertEquals(listOf(1), result.unplacedIds)
    }

    @Test
    fun two_labels_get_numbered_non_overlapping_notes() {
        val labels = listOf(
            label(1, listOf(0.21f, 0.29f, 0.39f, 0.37f), "Hollow — an evil spirit"),
            label(2, listOf(0.65f, 0.30f, 0.83f, 0.38f), "Plus — a good spirit")
        )
        val result = MarginNotes.place(labels, noteWidthFor = { 0.30f }, inkFraction = { 0.0 })
        assertEquals(2, result.placements.size)
        assertEquals(listOf(1, 2), result.placements.map { it.number })
        val (a, b) = result.placements.map { it.rect }
        assertTrue(a.x2 <= b.x1 || b.x2 <= a.x1 || a.y2 <= b.y1 || b.y2 <= a.y1)
        // side strips are too narrow for horizontal text: never chosen
        assertTrue(result.placements.none { it.stripName == "left" || it.stripName == "right" })
    }

    @Test
    fun note_text_uses_translation() {
        val b = label(1, listOf(0f, 0f, 0.1f, 0.1f), "Hollow — an evil spirit")
        assertEquals("TL NOTE 1: Hollow — an evil spirit", MarginNotes.noteText(1, b))
    }
}
