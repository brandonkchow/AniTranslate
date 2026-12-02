package com.example

import com.example.pipeline.detect.BubbleTextMerger
import com.example.pipeline.detect.DetectedRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for assembly accounting: every detected reading either reaches the merged
 * output or produces a named drop record carrying its box, score, and reason. Nothing leaves
 * the merge silently.
 *
 * The fixtures mirror two real losses: a narration line on open artwork that never reached
 * the sidecar, and a multi-line sheet folded into one unit whose lines were lost downstream.
 * The merge half of the contract is that the unit keeps every line; the translate half lives
 * with the translation line audit.
 */
class BubbleTextMergerDropsTest {

    private companion object {
        const val PAGE_W = 900
        const val PAGE_H = 1350
    }

    // ---- a reading on open artwork must survive the merge -----------------------------------

    @Test
    fun `a floating reading with text reaches the merged output`() {
        // One narration line on open artwork: the detector drew an exact free-text region
        // and the reader returned its text. The merge must emit it as its own unit.
        val free = DetectedRegion("text_free", 0.721f, listOf(0.10f, 0.05f, 0.45f, 0.12f))
        val entry = BubbleTextMerger.VlmEntry(
            text = "考えたこともなかったんだ",
            box = free.box,
            vertical = false,
            score = free.score
        )

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = emptyList(),
            vlm = listOf(entry),
            floating = listOf(free),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        assertEquals(1, result.merged.size)
        assertEquals("考えたこともなかったんだ", result.merged[0].text)
        assertEquals(BubbleTextMerger.SOURCE_FLOATING, result.merged[0].source)
        assertTrue("a surviving reading must not also be reported dropped", result.drops.isEmpty())
    }

    // ---- blank readings must be named, never skipped silently -------------------------------

    @Test
    fun `a blank reading outside any bubble produces a named drop`() {
        val box = listOf(0.10f, 0.05f, 0.45f, 0.12f)
        val entry = BubbleTextMerger.VlmEntry(text = "   ", box = box, score = 0.721f)

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = emptyList(),
            vlm = listOf(entry),
            floating = listOf(DetectedRegion("text_free", 0.721f, box)),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        assertTrue(result.merged.isEmpty())
        assertEquals(1, result.drops.size)
        assertEquals(box, result.drops[0].box)
        assertEquals(0.721f, result.drops[0].score)
        assertEquals(BubbleTextMerger.DROP_BLANK_FLOATING, result.drops[0].reason)
    }

    @Test
    fun `a blank reading inside a bubble is named while the bubble keeps its other text`() {
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.45f, 0.30f))
        val read = BubbleTextMerger.VlmEntry(
            text = "うわっ こりゃドロ水だ！",
            box = listOf(0.10f, 0.08f, 0.40f, 0.16f),
            score = 0.89f
        )
        val blankBox = listOf(0.10f, 0.18f, 0.40f, 0.26f)
        val blank = BubbleTextMerger.VlmEntry(text = "", box = blankBox, score = 0.71f)

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = listOf(bubble),
            vlm = listOf(read, blank),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        assertEquals(1, result.merged.size)
        assertEquals("うわっ こりゃドロ水だ！", result.merged[0].text)
        assertEquals(1, result.drops.size)
        assertEquals(blankBox, result.drops[0].box)
        assertEquals(0.71f, result.drops[0].score)
        assertEquals(BubbleTextMerger.DROP_BLANK_IN_BUBBLE, result.drops[0].reason)
    }

    // ---- multi-line folds must keep every line ----------------------------------------------

    @Test
    fun `a merge folding several readings keeps every line of text`() {
        // A sheet whose name line and detail lines are read as separate crops inside one
        // region: folding them into a single unit must keep all of them.
        val bubble = DetectedRegion("bubble", 0.90f, listOf(0.55f, 0.05f, 0.95f, 0.45f))
        val name = BubbleTextMerger.VlmEntry(
            text = "黒崎一護 15歳",
            box = listOf(0.60f, 0.08f, 0.90f, 0.16f),
            score = 0.80f
        )
        val hair = BubbleTextMerger.VlmEntry(
            text = "髪 オレンジ",
            box = listOf(0.60f, 0.18f, 0.90f, 0.26f),
            score = 0.78f
        )
        val job = BubbleTextMerger.VlmEntry(
            text = "職業 高校生",
            box = listOf(0.60f, 0.28f, 0.90f, 0.36f),
            score = 0.76f
        )

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = listOf(bubble),
            vlm = listOf(name, hair, job),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        assertEquals(1, result.merged.size)
        val lines = result.merged[0].text.split("\n")
        assertEquals(3, lines.size)
        assertTrue(lines.contains("黒崎一護 15歳"))
        assertTrue(lines.contains("髪 オレンジ"))
        assertTrue(lines.contains("職業 高校生"))
        assertTrue(result.drops.isEmpty())
    }

    @Test
    fun `a single multi-line reading keeps every line in its unit`() {
        // The same sheet read as one crop: the newlines inside one reading are content too.
        val free = DetectedRegion("text_free", 0.70f, listOf(0.55f, 0.05f, 0.95f, 0.45f))
        val entry = BubbleTextMerger.VlmEntry(
            text = "黒崎一護 15歳\n髪 オレンジ\n職業 高校生",
            box = free.box,
            score = free.score
        )

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = emptyList(),
            vlm = listOf(entry),
            floating = listOf(free),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        assertEquals(1, result.merged.size)
        assertEquals("黒崎一護 15歳\n髪 オレンジ\n職業 高校生", result.merged[0].text)
        assertTrue(result.drops.isEmpty())
    }

    // ---- merged units with no text are stripped loudly --------------------------------------

    @Test
    fun `a merged unit with no text is stripped with a named drop`() {
        // A detected bubble nobody could read still leaves the merge (the caller decides
        // about wiping), but the pipeline filter that removes it must name it.
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.25f, 0.25f))
        val merged = BubbleTextMerger.merge(
            bubbles = listOf(bubble),
            vlm = emptyList(),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )
        assertEquals(1, merged.size)
        assertEquals("", merged[0].text)

        val partition = BubbleTextMerger.stripBlankUnits(merged)

        assertTrue(partition.kept.isEmpty())
        assertEquals(1, partition.dropped.size)
        assertEquals(bubble.box, partition.dropped[0].box)
        assertEquals(0.93f, partition.dropped[0].score)
        assertEquals(BubbleTextMerger.DROP_BLANK_UNIT, partition.dropped[0].reason)
    }

    @Test
    fun `units with text survive the blank strip without drops`() {
        val merged = BubbleTextMerger.merge(
            bubbles = emptyList(),
            vlm = listOf(BubbleTextMerger.VlmEntry("ドドド", listOf(0.10f, 0.80f, 0.30f, 0.88f))),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        val partition = BubbleTextMerger.stripBlankUnits(merged)

        assertEquals(merged, partition.kept)
        assertTrue(partition.dropped.isEmpty())
    }

    // ---- the conservation property ----------------------------------------------------------

    @Test
    fun `every reading is either merged or named as a drop`() {
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.45f, 0.30f))
        val entries = listOf(
            BubbleTextMerger.VlmEntry("うわっ", listOf(0.10f, 0.08f, 0.40f, 0.14f), score = 0.89f),
            BubbleTextMerger.VlmEntry("", listOf(0.10f, 0.16f, 0.40f, 0.22f), score = 0.71f),
            BubbleTextMerger.VlmEntry("ドドド", listOf(0.60f, 0.70f, 0.80f, 0.80f), score = 0.66f),
            BubbleTextMerger.VlmEntry("  ", listOf(0.60f, 0.82f, 0.80f, 0.90f), score = 0.64f)
        )

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = listOf(bubble),
            vlm = entries,
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )

        val mergedText = result.merged.joinToString("\n") { it.text }
        val droppedBoxes = result.drops.map { it.box }.toSet()
        for (entry in entries) {
            val merged = entry.text.isNotBlank() && mergedText.contains(entry.text.trim())
            val named = entry.box in droppedBoxes
            assertTrue(
                "reading ${entry.box} was neither merged nor named",
                if (entry.text.isBlank()) named else (merged || named)
            )
        }
        assertEquals(2, result.drops.size)
        assertTrue(result.drops.all { it.reason.isNotBlank() })
    }

    // ---- a text region outside every bubble must be named, never skipped silently ---------

    @Test
    fun `a text region outside every bubble produces a named orphan drop`() {
        // The detector drew a text block far from the only bubble: nothing is ever cropped
        // from it, so the merge must name it with its box, score, and reason.
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.30f, 0.30f))
        val orphanBox = listOf(0.60f, 0.60f, 0.90f, 0.75f)
        val orphan = DetectedRegion("text_bubble", 0.81f, orphanBox)
        val inner = DetectedRegion("text_bubble", 0.88f, listOf(0.08f, 0.08f, 0.27f, 0.27f))

        val drops = BubbleTextMerger.orphanTextDrops(
            bubbles = listOf(bubble),
            textBubbles = listOf(orphan, inner)
        )

        assertEquals(1, drops.size)
        assertEquals(orphanBox, drops[0].box)
        assertEquals(0.81f, drops[0].score)
        assertEquals(BubbleTextMerger.DROP_ORPHAN_TEXT, drops[0].reason)
    }

    @Test
    fun `text regions inside a bubble produce no orphan drops`() {
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.45f, 0.30f))
        val inner = DetectedRegion("text_bubble", 0.88f, listOf(0.10f, 0.08f, 0.40f, 0.26f))

        val drops = BubbleTextMerger.orphanTextDrops(
            bubbles = listOf(bubble),
            textBubbles = listOf(inner)
        )

        assertTrue(drops.isEmpty())
    }

    // ---- one loss, one record -------------------------------------------------------------

    @Test
    fun `a lone blank reading in an unread bubble is named once across merge and strip`() {
        val bubble = DetectedRegion("bubble", 0.93f, listOf(0.05f, 0.05f, 0.45f, 0.30f))
        val blankBox = listOf(0.10f, 0.08f, 0.40f, 0.26f)

        val result = BubbleTextMerger.mergeWithDrops(
            bubbles = listOf(bubble),
            vlm = listOf(BubbleTextMerger.VlmEntry(text = "", box = blankBox, score = 0.71f)),
            srcWidth = PAGE_W,
            srcHeight = PAGE_H
        )
        val partition = BubbleTextMerger.stripBlankUnits(result.merged)

        assertEquals(1, result.drops.size + partition.dropped.size)
        assertEquals(BubbleTextMerger.DROP_BLANK_UNIT, partition.dropped[0].reason)
    }
}
