package com.example

import com.example.pipeline.translate.TranslationLineAudit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for the translation line audit: a merged unit can carry several lines of
 * source text, and when its translation covers fewer lines the missing lines must be named
 * where the loss happens instead of vanishing silently.
 */
class TranslationLineAuditTest {

    @Test
    fun `a translation covering fewer lines than the source is reported`() {
        val loss = TranslationLineAudit.audit(
            unitId = 10,
            source = "黒崎一護 15歳\n髪 オレンジ\n職業 高校生",
            translated = "Occupation: High School Student"
        )

        assertEquals(TranslationLineAudit.LineLoss(unitId = 10, sourceLines = 3, translatedLines = 1), loss)
        assertEquals(2, loss!!.lostLines)
    }

    @Test
    fun `a translation covering every line is quiet`() {
        assertNull(
            TranslationLineAudit.audit(
                unitId = 5,
                source = "うわっ\nこりゃドロ水だ！",
                translated = "Whoa!\nThis is muddy water!"
            )
        )
        assertNull(
            TranslationLineAudit.audit(
                unitId = 6,
                source = "だから",
                translated = "That's why!"
            )
        )
    }

    @Test
    fun `a missing translation for a non-blank source is reported`() {
        val loss = TranslationLineAudit.audit(
            unitId = 7,
            source = "うわっ\nこりゃドロ水だ！",
            translated = ""
        )

        assertEquals(TranslationLineAudit.LineLoss(unitId = 7, sourceLines = 2, translatedLines = 0), loss)
    }

    @Test
    fun `blank lines do not count as text lines`() {
        assertNull(
            TranslationLineAudit.audit(
                unitId = 8,
                source = "うわっ\n\nこりゃドロ水だ！\n",
                translated = "Whoa!\nThis is muddy water!"
            )
        )
    }

    @Test
    fun `an empty source has nothing to lose`() {
        assertNull(TranslationLineAudit.audit(unitId = 9, source = "  ", translated = ""))
        assertNull(TranslationLineAudit.audit(unitId = 9, source = "", translated = ""))
    }

    @Test
    fun `the shipped text after a retry-style replacement is what gets audited`() {
        // A unit whose first translation covered all three source lines, then a shorter
        // rewording replaced it before the sidecar write: auditing the shipped text must
        // name the two lines the replacement left uncovered.
        val shipped = TranslationLineAudit.UnitText(
            id = 3,
            source = "黒崎一護 15歳\n髪 オレンジ\n職業 高校生",
            translated = "Ichigo Kurosaki"
        )

        val losses = TranslationLineAudit.auditAll(listOf(shipped))

        assertEquals(1, losses.size)
        assertEquals(TranslationLineAudit.LineLoss(unitId = 3, sourceLines = 3, translatedLines = 1), losses[0])
    }

    @Test
    fun `shipped text covering every line stays quiet`() {
        val losses = TranslationLineAudit.auditAll(
            listOf(
                TranslationLineAudit.UnitText(1, "うわっ\nこりゃドロ水だ！", "Whoa!\nMuddy water!"),
                TranslationLineAudit.UnitText(2, "だから", "That's why!")
            )
        )

        assertTrue(losses.isEmpty())
    }
}
