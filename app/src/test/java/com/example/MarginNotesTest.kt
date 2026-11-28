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
        // note rect sits adjacent to the subject (above label when no panels given), never over the label box
        val p = result.placements[0]
        val r = p.rect
        assertEquals("above", p.stripName)
        assertTrue(r.y2 <= 0.30f || r.y1 >= 0.38f || r.x2 <= 0.65f || r.x1 >= 0.83f)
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

    @Test
    fun adjacent_site_beats_far_margin_when_both_qualify() {
        val panel = MarginNotes.RectF(0.5066f, 0.0867f, 0.9382f, 0.4425f)
        val labels = listOf(label(1, listOf(0.65f, 0.30f, 0.83f, 0.38f), "Plus — a good spirit"))
        val result = MarginNotes.place(
            labels = labels,
            noteWidthFor = { 0.35f },
            inkFraction = { 0.0 },
            panels = listOf(panel)
        )
        assertEquals(1, result.placements.size)
        val p = result.placements[0]
        assertEquals("above", p.stripName)
        assertTrue("Note should sit adjacent above panel (y2=${p.rect.y2}), not in far 0..0.055 strip", p.rect.y2 > 0.055f && p.rect.y2 <= panel.y1)
        assertTrue("Distance to panel edge should be minimal, got ${p.distanceToSubject}", p.distanceToSubject <= 0.01f)
    }

    @Test
    fun note_never_overlaps_a_panel_border() {
        val topPanel = MarginNotes.RectF(0.50f, 0.02f, 0.94f, 0.44f)
        val midPanel = MarginNotes.RectF(0.50f, 0.46f, 0.94f, 0.69f)
        val panels = listOf(topPanel, midPanel)
        val labels = listOf(label(1, listOf(0.65f, 0.30f, 0.83f, 0.38f), "Plus — a good spirit"))
        val result = MarginNotes.place(
            labels = labels,
            noteWidthFor = { 0.35f },
            inkFraction = { 0.0 },
            panels = panels
        )
        for (p in result.placements) {
            for (panel in panels) {
                val overlaps = p.rect.x1 < panel.x2 && panel.x1 < p.rect.x2 && p.rect.y1 < panel.y2 && panel.y1 < p.rect.y2
                assertTrue("Placement ${p.rect} must not overlap panel $panel", !overlaps)
            }
        }
    }

    @Test
    fun distant_fallback_is_named_when_no_adjacent_site_qualifies() {
        val panel = MarginNotes.RectF(0.20f, 0.15f, 0.80f, 0.50f)
        val labels = listOf(label(1, listOf(0.40f, 0.30f, 0.60f, 0.40f), "Plus — a good spirit"))
        // Adjacent areas around panel are inked; only far bottom margin is clear.
        val result = MarginNotes.place(
            labels = labels,
            noteWidthFor = { 0.30f },
            inkFraction = { r -> if (r.y1 >= 0.90f) 0.0 else 0.50 },
            panels = listOf(panel)
        )
        assertEquals(1, result.placements.size)
        val p = result.placements[0]
        assertTrue("Expected distant-placement fallback, got ${p.stripName}", p.stripName.startsWith("distant-placement"))
    }
}
