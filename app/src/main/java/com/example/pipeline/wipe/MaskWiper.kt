package com.example.pipeline.wipe

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.data.models.Bubble
import com.example.data.models.TextClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Learned-mask wipe: the Step 1 integration of the proven CTD mask
 * (prompt 20261118). Replaces [FlatWiper]'s component rule as the
 * pipeline's wipe when it can run. The CTD model downloads on first
 * need; when it still cannot load or segment, the wipe returns null and
 * the caller fails closed with the named unavailable message.
 *
 * Both tiers share the same mask and the same composite contract:
 * original everywhere, fill only inside the erase mask.
 *  - STANDARD: nearest-surviving-colour fill ([MaskComposite]).
 *  - BEST: LaMa fill ([LamaFiller]) when the optional model is
 *    downloaded; otherwise Standard, logged.
 */
object MaskWiper {
    private const val TAG = "MaskWiper"

    /** Render-proof hook: per-unit gate dumps for the last wipe, or null. */
    @Volatile var onWipeDecisions: ((List<WipeGate.DecisionDump>) -> Unit)? = null

    /** The tier a wipe will actually use, for logs and render proofs. */
    fun resolvedTier(context: Context): WipeTier {
        val manager = InpaintModelManager.getInstance(context)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return WipeTierStore.resolve(
            WipeTierStore.mode(context),
            info.totalMem / (1024 * 1024),
            manager.isDownloaded
        )
    }

    /**
     * Wipe [sourceBitmap] for [bubbles]. Returns null when the mask path
     * cannot run at all (model load or segmentation failure); a null
     * means "fail closed", never a partially wiped page.
     *
     * [reuseLetterMask] is the detection-time letter mask for this page, when
     * detection computed one; it is resampled to the source size and the
     * segmentation below is skipped, so the model runs at most once per page.
     * A missing or malformed mask falls through to one fresh segmentation.
     */
    suspend fun wipeBubbles(
        context: Context,
        sourceBitmap: Bitmap,
        bubbles: List<Bubble>,
        tierOverride: WipeTier? = null,
        reuseLetterMask: CtdLetterMask? = null
    ): Bitmap? = wipeBubblesWithDecisions(context, sourceBitmap, bubbles, tierOverride, reuseLetterMask)?.bitmap

    /** A wiped page plus the per-unit cover decision behind every unit. */
    data class WipeResult(val bitmap: Bitmap, val decisions: List<WipeGate.UnitWipe>)

    /**
     * Wipe [sourceBitmap] for [bubbles], measuring per-unit ink cover from
     * the same segmentation above (never a second model pass). A unit the
     * mask half-misses is wiped to its full ink inside its own enclosure;
     * a unit whose ink cannot be covered inside its enclosure is left
     * untouched and reported in [WipeResult.decisions] for the run log.
     */
    suspend fun wipeBubblesWithDecisions(
        context: Context,
        sourceBitmap: Bitmap,
        bubbles: List<Bubble>,
        tierOverride: WipeTier? = null,
        reuseLetterMask: CtdLetterMask? = null
    ): WipeResult? = withContext(Dispatchers.Default) {
        val w = sourceBitmap.width; val h = sourceBitmap.height
        val seg = reuseLetterMask?.resizedTo(w, h) ?: run {
            val ctdManager = CtdModelManager.getInstance(context)
            if (!ctdManager.isDownloaded) ctdManager.ensureReady()
            val ctd = CtdTextMask.getInstance(context) ?: return@withContext null
            ctd.segment(sourceBitmap) ?: return@withContext null
        }
        // Diagram labels are never wipe targets on any path: their original
        // pixels stay bit-identical and their English ships as an adjacent
        // note. Stated here so the pipeline and the editor re-render inherit
        // the same invariant even when a label reaches this seam directly.
        val active = bubbles.filter {
            it.visible && !it.isNonBalloon && !it.isRestored && it.textClass != TextClass.LABEL
        }
        if (active.isEmpty()) {
            return@withContext WipeResult(sourceBitmap.copy(Bitmap.Config.ARGB_8888, true), emptyList())
        }
        val srcPx = IntArray(w * h)
        sourceBitmap.getPixels(srcPx, 0, w, 0, 0, w, h)
        fun baseEraseFor(units: List<Bubble>): BooleanArray {
            val boxes = units.map { floatArrayOf(it.x1, it.y1, it.x2, it.y2) }
            val erase = MaskComposite.eraseMask(seg, w, h, boxes)
            // Safety net: glyph-scaled interior ink components the learned
            // mask scored below threshold (page-09 id11 dash) are erased by
            // the component rule; edge-touching and art-sized blobs survive.
            val missed = MaskComposite.interiorComponentMask(srcPx, w, h, boxes)
            for (i in erase.indices) if (missed[i]) erase[i] = true
            return erase
        }
        var erase = baseEraseFor(active)
        // The enclosure map is classical measurement from these same
        // pixels, so it shares the erase grid exactly. Built lazily: full
        // cover needs no widening and no map.
        val coverages = active.associateWith { WipeGate.inkCoverage(srcPx, erase, w, h, it) }
        // A unit that clears the fraction but leaves over-cap residue
        // still takes the widen-or-flag path, so the map is built for
        // it too — otherwise it would flag for want of a map.
        val map = if (coverages.any { (unit, cover) ->
                cover < WipeGate.FULL_INK_COVERAGE ||
                    WipeGate.uncoveredInteriorInk(srcPx, erase, w, h, unit) > WipeGate.MAX_UNCOVERED_INK_PIXELS
            }) {
            runCatching {
                EnclosureMap.build(FloatArray(srcPx.size) { BubbleInterior.luminance(srcPx[it]) }, w, h)
            }.getOrNull()
        } else null
        val decisions = active.map { WipeGate.decideUnitWipe(srcPx, erase, w, h, it, map, coverages.getValue(it)) }
        onWipeDecisions?.let { hook ->
            val byId = active.associateBy { it.id }
            hook(decisions.mapNotNull { d -> byId[d.unitId]?.let { WipeGate.decisionDump(srcPx, erase, w, h, it, map, d) } })
        }
        val unrenderable = decisions
            .filterIsInstance<WipeGate.UnitWipe.Unrenderable>()
            .mapTo(HashSet()) { it.unitId }
        val renderable = active.filter { it.id !in unrenderable }
        if (unrenderable.isNotEmpty()) {
            if (renderable.isEmpty()) {
                return@withContext WipeResult(sourceBitmap.copy(Bitmap.Config.ARGB_8888, true), decisions)
            }
            erase = baseEraseFor(renderable)
        }
        for (d in decisions) {
            if (d !is WipeGate.UnitWipe.Widened || d.unitId in unrenderable) continue
            val r = d.rect
            for (y in r.y1 until r.y2) for (x in r.x1 until r.x2) {
                val p = y * w + x
                if (map != null && map.enclosureIds[p] == d.enclosureId) erase[p] = true
            }
        }
        if (unrenderable.isNotEmpty()) {
            // Kept units' boxes can overlap a left-untouched unit; its art
            // stays bit-identical, so their wipe stops at its box edge.
            for (b in active) {
                if (b.id !in unrenderable) continue
                val x1 = (b.x1 * w).toInt().coerceIn(0, w); val x2 = (b.x2 * w).toInt().coerceIn(0, w)
                val y1 = (b.y1 * h).toInt().coerceIn(0, h); val y2 = (b.y2 * h).toInt().coerceIn(0, h)
                for (y in y1 until y2) for (x in x1 until x2) erase[y * w + x] = false
            }
        }
        if (erase.none { it }) {
            return@withContext WipeResult(sourceBitmap.copy(Bitmap.Config.ARGB_8888, true), decisions)
        }

        val tier = tierOverride ?: resolvedTier(context)
        if (tier == WipeTier.BEST) {
            val manager = InpaintModelManager.getInstance(context)
            val lama = LamaFiller.getInstance(manager.modelFile)
            val boxes = renderable.map { floatArrayOf(it.x1, it.y1, it.x2, it.y2) }
            if (lama != null) {
                lama.fill(sourceBitmap, erase, boxes)?.let { return@withContext WipeResult(it, decisions) }
                Log.w(TAG, "Best tier: LaMa fill returned null, falling back to nearest")
            } else {
                Log.w(TAG, "Best tier requested but LaMa model absent, using Standard fill")
            }
        }

        val out = MaskComposite.compositeNearestWH(srcPx, w, h, erase)
        WipeResult(Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888), decisions)
    }
}
