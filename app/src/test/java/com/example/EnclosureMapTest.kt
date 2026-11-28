package com.example

import com.example.pipeline.wipe.EnclosureMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [EnclosureMap]: classical segmentation of speech bubble enclosures.
 */
class EnclosureMapTest {

    @Test
    fun `detects enclosed speech bubble and rejects open border paper`() {
        val w = 80
        val h = 80
        // Entire page has paper background (1.0f) on border, artwork tone (0.4f) inside panel
        val lum = FloatArray(w * h) { 1.0f }
        for (y in 6 until h - 6) {
            for (x in 6 until w - 6) {
                lum[y * w + x] = 0.40f // panel artwork tone
            }
        }

        // Draw a dark rectangular panel border (inset 5px from page edge)
        for (x in 5 until w - 5) {
            lum[5 * w + x] = 0f
            lum[(h - 6) * w + x] = 0f
        }
        for (y in 5 until h - 5) {
            lum[y * w + 5] = 0f
            lum[y * w + (w - 6)] = 0f
        }

        // Inside the panel, draw an enclosed circular speech bubble on paper (1.0f)
        for (y in 10 until 70) {
            for (x in 10 until 70) {
                val d = (x - 40) * (x - 40) + (y - 40) * (y - 40)
                if (d < 18 * 18) {
                    lum[y * w + x] = 1.0f // bubble paper interior
                } else if (d <= 20 * 20) {
                    lum[y * w + x] = 0f // bubble wall stroke
                }
            }
        }

        // Add text ink inside the bubble (15 ink pixels)
        for (y in 38..42) {
            for (x in 39..41) {
                lum[y * w + x] = 0f
            }
        }

        val map = EnclosureMap.build(lum, w, h)

        // The open border paper touched the page border, so it is not an enclosure.
        // The speech bubble inside the panel is completely enclosed and contains text ink.
        assertEquals(1, map.enclosures.size)

        val enc = map.enclosures[0]
        assertTrue(enc.area > 500)

        // Check box inside bubble
        val insideBox = listOf(35f / w, 35f / h, 45f / w, 45f / h)
        assertTrue(enc.containsCenter(insideBox))
        assertNotNull(map.findEnclosureForBox(insideBox))

        // Check box outside bubble (in panel art or border)
        val outsideBox = listOf(10f / w, 10f / h, 20f / w, 20f / h)
        assertFalse(enc.containsCenter(outsideBox))
        assertNull(map.findEnclosureForBox(outsideBox))

        // Wall stroke pixels must not be part of the enclosure interior
        for (y in 10 until 70) {
            for (x in 10 until 70) {
                val d = (x - 40) * (x - 40) + (y - 40) * (y - 40)
                if (d in (18 * 18)..(20 * 20)) {
                    assertEquals(0, map.enclosureIds[y * w + x])
                }
            }
        }
    }

    @Test
    fun `bubble clipped by page top measures an enclosure only when the edge seals it`() {
        val w = 60
        val h = 60
        val lum = FloatArray(w * h) { 1.0f }
        // Bubble open at the top page edge: walls on left/right/bottom only.
        for (y in 0..25) {
            lum[y * w + 20] = 0f
            lum[y * w + 40] = 0f
        }
        for (x in 20..40) lum[25 * w + x] = 0f
        // Text ink inside it.
        for (y in 10..14) for (x in 28..32) lum[y * w + x] = 0f

        val box = listOf(22f / w, 2f / h, 38f / w, 23f / h)
        // Unsealed: the interior drains through the missing top wall into the
        // page margins, so no enclosure is measured (BACKLOG:711 mechanism).
        assertNull(EnclosureMap.build(lum, w, h).findEnclosureForBox(box))
        // Sealed: the page edge closes the bubble and its own interior wins
        // over the page-margin component.
        val sealed = EnclosureMap.build(lum, w, h, sealPageEdges = true)
        val enc = sealed.findEnclosureForBox(box)
        assertNotNull(enc)
        assertTrue(enc!!.area < w * h / 2)
    }

    @Test
    fun `two-lobe bubble joined by neck is detected as single enclosure covering both lobes`() {
        val w = 100
        val h = 140
        // Panel artwork tone (0.4f), page border 5px
        val lum = FloatArray(w * h) { 0.40f }

        // Two lobes: upper centered at (50, 45) r=22, lower centered at (50, 95) r=22
        // joined by open neck x in 40..60, y in 45..95
        for (y in 10 until 130) {
            for (x in 10 until 90) {
                val dUpper = (x - 50) * (x - 50) + (y - 45) * (y - 45)
                val dLower = (x - 50) * (x - 50) + (y - 95) * (y - 95)
                val inNeck = x in 40..60 && y in 45..95

                if (dUpper < 20 * 20 || dLower < 20 * 20 || inNeck) {
                    lum[y * w + x] = 1.0f // paper interior
                } else if (dUpper <= 23 * 23 || dLower <= 23 * 23 || (x in 37..63 && y in 45..95)) {
                    lum[y * w + x] = 0f // wall stroke
                }
            }
        }

        // Ink in upper lobe
        for (y in 40..45) {
            for (x in 48..52) {
                lum[y * w + x] = 0f
            }
        }
        // Ink in lower lobe
        for (y in 90..95) {
            for (x in 48..52) {
                lum[y * w + x] = 0f
            }
        }

        val map = EnclosureMap.build(lum, w, h)
        assertEquals(1, map.enclosures.size)

        val enc = map.enclosures[0]
        // Bounding box must cover both the upper lobe (y ~ 25) and lower lobe (y ~ 115)
        assertTrue("Enclosure must span down to lower lobe", enc.pixelBounds[3] >= 110)
        assertTrue("Enclosure must span up to upper lobe", enc.pixelBounds[1] <= 30)

        // Box covering only upper lobe should match this enclosure
        val upperBox = listOf(40f / w, 35f / h, 60f / w, 55f / h)
        val matchedEnc = map.findEnclosureForBox(upperBox)
        assertNotNull(matchedEnc)
        assertEquals(enc.id, matchedEnc!!.id)
    }

    @Test
    fun `interiorRect shrinks oval enclosure bounding box until border pixels lie inside enclosure id`() {
        val w = 200
        val h = 200
        val cx = 100
        val cy = 100
        val rx = 70.0
        val ry = 50.0
        val lum = FloatArray(w * h) { 0.1f }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1.0) {
                    lum[y * w + x] = 0.95f
                }
            }
        }
        // Interior text ink so EnclosureMap accepts the oval
        for (y in 95..105) {
            for (x in 95..105) {
                lum[y * w + x] = 0.05f
            }
        }

        val map = EnclosureMap.build(lum, w, h)
        assertEquals(1, map.enclosures.size)
        val enc = map.enclosures[0]

        // Old ENC01 bounding box has corners outside the oval enclosure id
        val bb = enc.pixelBounds
        assertFalse(
            "top-left corner of bounding box must be outside oval",
            map.enclosureIds[bb[1] * w + bb[0]] == enc.id
        )
        assertFalse(
            "bottom-right corner of bounding box must be outside oval",
            map.enclosureIds[bb[3] * w + bb[2]] == enc.id
        )

        val rect = map.interiorRect(enc)
        val l = rect[0]
        val t = rect[1]
        val r = rect[2]
        val b = rect[3]
        assertTrue("derived rect must have positive width: $l..$r", r > l)
        assertTrue("derived rect must have positive height: $t..$b", b > t)

        // Corners and edge midpoints must all be inside enc.id
        val midX = (l + r) / 2
        val midY = (t + b) / 2
        val keyPoints = listOf(
            l to t, r to t, l to b, r to b,
            midX to t, midX to b, l to midY, r to midY
        )
        for ((px, py) in keyPoints) {
            assertEquals(
                "key point ($px, $py) must be inside enclosure id ${enc.id}",
                enc.id,
                map.enclosureIds[py * w + px]
            )
        }

        // All border pixels must be inside enc.id
        for (x in l..r) {
            assertEquals("top border ($x, $t)", enc.id, map.enclosureIds[t * w + x])
            assertEquals("bottom border ($x, $b)", enc.id, map.enclosureIds[b * w + x])
        }
        for (y in t..b) {
            assertEquals("left border ($l, $y)", enc.id, map.enclosureIds[y * w + l])
            assertEquals("right border ($r, $y)", enc.id, map.enclosureIds[y * w + r])
        }
    }
}
