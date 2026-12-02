package com.example.pipeline.detect

import com.example.pipeline.wipe.EnclosureMap

/**
 * Diagram-label candidates from the page letter mask.
 *
 * Small Japanese text labelling a diagram sits outside every speech bubble,
 * where the detector is blind to it, yet its glyphs still ink the letter
 * mask. This derives one candidate box per mask-ink cluster that no existing
 * unit covers and whose shape is label-like: a small horizontal text block.
 *
 * Separation from the other text shapes is by geometry, fail closed:
 * - dialogue columns are vertical (tall, narrow) or live inside bubbles
 *   whose boxes already cover their ink, so the coverage rule removes them;
 * - sound effects are large on at least one axis or cover a large area;
 * - narration bars are wide; titles and logos are huge;
 * - specks fail the ink-pixel and density floors.
 *
 * Anything the gates cannot clearly call a label is left out: no note beats
 * a wrong note. Pure Kotlin, no Android dependencies, fully unit-testable.
 */
object LabelCandidates {

    /** Normalized cluster width range: below a speck row, above a narration bar. */
    const val MIN_WIDTH = 0.008f
    const val MAX_WIDTH = 0.25f

    /** Normalized cluster height range: glyph rows only, never columns or display type. */
    const val MIN_HEIGHT = 0.004f
    const val MAX_HEIGHT = 0.05f

    /** Labels read horizontally; dialogue columns and square SFX bursts do not. */
    const val MIN_ASPECT = 1.5f

    /** Normalized area ceiling: a wide dialogue line still out-areas a label. */
    const val MAX_AREA = 0.008f

    /** Minimum ink fraction inside the cluster box: sparse noise fails here. */
    const val MIN_DENSITY = 0.03f

    /** Absolute ink floor in mask pixels, so a lone speck row never qualifies. */
    const val MIN_INK_PIXELS = 12

    /** Ink floor scaled to the page: labels carry glyphs, not specks. */
    const val MIN_INK_FRACTION = 0.00002f

    /**
     * Glyph clustering reach: two components merge when their edge gap fits
     * within this fraction of the smaller one's height. Adjacent glyphs of
     * one label join; separate labels stay separate.
     */
    const val CLUSTER_GAP_FRACTION = 0.75f

    private data class Component(
        var minX: Int,
        var minY: Int,
        var maxX: Int,
        var maxY: Int,
        var pixels: Int
    ) {
        val height: Int get() = maxY - minY + 1
    }

    /**
     * Label candidate boxes in normalized xyxy, reading-ordered.
     *
     * [mask] is the page letter map (row-major, [width]x[height]); [unitBoxes]
     * the normalized boxes already claimed by detected units; [enclosures] the
     * measured closed regions. A cluster covered by either is not a candidate.
     * Any malformed input yields no candidates, never an exception.
     */
    fun derive(
        mask: BooleanArray,
        width: Int,
        height: Int,
        unitBoxes: List<List<Float>>,
        enclosures: List<EnclosureMap.Enclosure> = emptyList()
    ): List<List<Float>> {
        if (width <= 0 || height <= 0) return emptyList()
        if (mask.size != width * height) return emptyList()
        val clusters = cluster(labelComponents(mask, width, height))
        if (clusters.isEmpty()) return emptyList()
        val minInk = maxOf(MIN_INK_PIXELS, (width * height * MIN_INK_FRACTION).toInt())
        val out = ArrayList<List<Float>>(clusters.size)
        for (c in clusters) {
            val box = listOf(
                c.minX.toFloat() / width,
                c.minY.toFloat() / height,
                (c.maxX + 1f) / width,
                (c.maxY + 1f) / height
            )
            val boxWpx = c.maxX - c.minX + 1
            val boxHpx = c.maxY - c.minY + 1
            if (!passesGates(box, c.pixels, boxWpx * boxHpx, minInk)) continue
            if (isCovered(box, unitBoxes, enclosures)) continue
            out.add(box)
        }
        return out.sortedWith(DetectorPostProcess.readingOrderComparator { it })
    }

    /** 8-connected ink components of the mask (diagonal glyph strokes join). */
    private fun labelComponents(mask: BooleanArray, width: Int, height: Int): List<Component> {
        val seen = BooleanArray(mask.size)
        val out = ArrayList<Component>()
        val queue = IntArray(mask.size)
        for (sy in 0 until height) {
            for (sx in 0 until width) {
                val start = sy * width + sx
                if (seen[start] || !mask[start]) continue
                seen[start] = true
                var head = 0
                var tail = 0
                queue[tail++] = start
                var minX = sx
                var minY = sy
                var maxX = sx
                var maxY = sy
                var pixels = 0
                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % width
                    val cy = cur / width
                    pixels++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = cx + dx
                            val ny = cy + dy
                            if (nx !in 0 until width || ny !in 0 until height) continue
                            val n = ny * width + nx
                            if (seen[n] || !mask[n]) continue
                            seen[n] = true
                            queue[tail++] = n
                        }
                    }
                }
                out.add(Component(minX, minY, maxX, maxY, pixels))
            }
        }
        return out
    }

    /** Merge nearby components into text blocks by union over the gap reach. */
    private fun cluster(components: List<Component>): List<Component> {
        if (components.size < 2) return components
        val parent = IntArray(components.size) { it }
        fun find(a: Int): Int {
            var x = a
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        fun union(a: Int, b: Int) {
            parent[find(a)] = find(b)
        }
        for (i in components.indices) {
            for (j in i + 1 until components.size) {
                val a = components[i]
                val b = components[j]
                val dx = maxOf(a.minX - b.maxX - 1, b.minX - a.maxX - 1, 0)
                val dy = maxOf(a.minY - b.maxY - 1, b.minY - a.maxY - 1, 0)
                val reach = maxOf(1, (CLUSTER_GAP_FRACTION * minOf(a.height, b.height)).toInt())
                if (maxOf(dx, dy) <= reach) union(i, j)
            }
        }
        val merged = HashMap<Int, Component>()
        for (i in components.indices) {
            val root = find(i)
            val c = components[i]
            val m = merged[root]
            if (m == null) {
                merged[root] = c.copy()
            } else {
                if (c.minX < m.minX) m.minX = c.minX
                if (c.minY < m.minY) m.minY = c.minY
                if (c.maxX > m.maxX) m.maxX = c.maxX
                if (c.maxY > m.maxY) m.maxY = c.maxY
                m.pixels += c.pixels
            }
        }
        return merged.values.toList()
    }

    private fun passesGates(box: List<Float>, pixels: Int, boxPixels: Int, minInk: Int): Boolean {
        val w = box[2] - box[0]
        val h = box[3] - box[1]
        if (w < MIN_WIDTH || w > MAX_WIDTH) return false
        if (h < MIN_HEIGHT || h > MAX_HEIGHT) return false
        if (h <= 0f || w / h < MIN_ASPECT) return false
        if (w * h > MAX_AREA) return false
        if (pixels < minInk) return false
        if (boxPixels <= 0) return false
        return pixels.toDouble() / boxPixels >= MIN_DENSITY
    }

    private fun isCovered(
        box: List<Float>,
        unitBoxes: List<List<Float>>,
        enclosures: List<EnclosureMap.Enclosure>
    ): Boolean {
        if (box.size != 4) return true
        val cx = (box[0] + box[2]) * 0.5f
        val cy = (box[1] + box[3]) * 0.5f
        for (u in unitBoxes) {
            if (u.size != 4) continue
            if (cx >= u[0] && cx <= u[2] && cy >= u[1] && cy <= u[3]) return true
        }
        for (e in enclosures) {
            if (e.containsCenter(box)) return true
        }
        return false
    }
}
