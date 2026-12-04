package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.db.PageEntity
import com.example.data.db.PageStatus
import com.example.data.slots.ApiProvider
import com.example.data.slots.ApiSlot
import com.example.data.slots.SlotRole
import com.example.data.slots.SlotStorage
import com.example.net.GeminiClient
import com.example.net.OpenAiCompatibleClient
import com.example.pipeline.PagePipeline
import com.example.pipeline.read.BaberuModelManager
import com.example.pipeline.router.KeyRouter
import com.example.pipeline.typeset.Typesetter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Render proof driver (wuwei only): runs pages end to end through the real
 * PagePipeline on this emulator. Translation slot points at the stub server on the
 * host (10.0.2.2:18712) that serves bench/frozen control translations matched by
 * Japanese text, with live agy fallback. No API key is used anywhere.
 * Finished pages are copied to external files dir for adb pull before teardown.
 *
 * Two page sources (one variable at a time):
 *  - legacy: test assets "baberu_gt/clean" (the original 11 GT pages);
 *    asserts exactly 11.
 *  - external: -e pageList "004_....jpg,005_....jpg" naming files in -e pageDir
 *    (default: <app filesDir>/input_pages, staged via run-as pipe; outputs
 *    stay external for adb pull); asserts the count of the supplied list,
 *    never a hardcoded number.
 */
@RunWith(AndroidJUnit4::class)
class PageRenderProofInstrumentedTest {

    companion object { private const val TAG = "PageRenderProof" }

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx: Context get() = InstrumentationRegistry.getInstrumentation().context

    @Test(timeout = 60L * 60L * 1000L)
    fun renderAll11PagesThroughAppPipeline() {
        val manager = BaberuModelManager.getInstance(ctx)
        runBlocking {
            if (!manager.verifyAll()) {
                assertTrue("model download failed: ${manager.state.value}", manager.downloadAll())
            }
        }

        SlotStorage.getInstance(ctx).saveSlots(listOf(
            ApiSlot(
                provider = ApiProvider.GEMINI, label = "Stub (bench Gemini)",
                apiKey = "stub", model = "stub-gemini",
                baseUrl = "http://10.0.2.2:18712/v1", role = SlotRole.TRANSLATE,
                enabled = true, walkFreeModels = false
            )
        ))

        val outDir = File(ctx.getExternalFilesDir(null), "anitranslate_out").apply { mkdirs() }
        val args = InstrumentationRegistry.getArguments()
        // External page list for trial sets (e.g. Bleach): -e pageList names files
        // in -e pageDir (default <app filesDir>/input_pages, staged via run-as;
        // external storage is not reliably listable from the app on this
        // emulator, so inputs live in internal storage while outputs stay
        // external for adb pull). Empty pageList keeps the legacy assets
        // source and its count assertion.
        val pageListArg = args.getString("pageList")
        val externalNames: List<String> = pageListArg?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val externalMode = externalNames.isNotEmpty()
        val pageDir: File = if (externalMode) {
            val dirArg = args.getString("pageDir")
            if (dirArg.isNullOrBlank()) File(ctx.filesDir, "input_pages") else File(dirArg)
        } else {
            File(ctx.filesDir, "input_pages")
        }
        val allPages: List<String> = if (externalMode) {
            val missing = externalNames.filter { !File(pageDir, it).exists() }
            assertTrue(
                "pageDir ${pageDir.absolutePath} missing inputs: $missing (have: ${pageDir.list()?.sorted()})",
                missing.isEmpty()
            )
            externalNames
        } else {
            testCtx.assets.list("baberu_gt/clean")?.sorted().orEmpty()
        }
        // Optional subset for warm reruns: -e renderPages page-05,page-09 (or 004,009)
        val filter = args.getString("renderPages")
        val pages = if (filter.isNullOrBlank()) allPages else allPages.filter { p -> filter.split(",").any { p.contains(it.trim()) } }
        if (externalMode) {
            assertEquals("expected all supplied external pages listed", externalNames.size, allPages.size)
        } else {
            assertEquals("expected 11 clean pages", 11, allPages.size)
        }

        val pipeline = PagePipeline(ctx, KeyRouter(SlotStorage.getInstance(ctx)), GeminiClient(), OpenAiCompatibleClient())
        val summary = JSONArray()
        val layoutDumpFile = File(outDir, "layout_dump.txt")
        if (filter.isNullOrBlank()) {
            layoutDumpFile.writeText("")
        }

        for (name in pages) {
            // Page identity comes from the file name, never from position in a
            // (possibly filtered) subset — a subset rerun must not renumber pages
            // (BACKLOG:11 root cause in this driver). Legacy "page-NN" names and
            // trial names with a leading number ("004_...") both parse.
            val pageNum = Regex("page-(\\d+)").find(name)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("^(\\d{2,3})[_-]").find(name)?.groupValues?.get(1)?.toIntOrNull()
                ?: throw AssertionError("cannot parse page number from $name")
            val pageTag = "page-${pageNum.toString().padStart(2, '0')}"
            val src = File(ctx.filesDir, "render_in_$name")
            if (externalMode) {
                File(pageDir, name).inputStream().use { input ->
                    src.outputStream().use { input.copyTo(it) }
                }
            } else {
                testCtx.assets.open("baberu_gt/clean/$name").use { input ->
                    src.outputStream().use { input.copyTo(it) }
                }
            }
            val page = PageEntity(
                id = 900L + (pageNum - 1), jobId = 777L, pageIndex = pageNum - 1,
                originalImageUri = "", originalCachePath = src.absolutePath
            )
            val pageDecisions = linkedMapOf<Int, JSONObject>()
            Typesetter.onLayoutDecided = { bubbleId, bubbleType, decidedText, lines, hyphenated, fontSizePx, phase, lineCount, occupancy ->
                val obj = JSONObject()
                    .put("page", pageTag)
                    .put("id", bubbleId)
                    .put("type", bubbleType)
                    .put("text", decidedText)
                    .put("lines", JSONArray(lines))
                    .put("hyphenated", hyphenated)
                    .put("fontSizePx", fontSizePx.toDouble())
                    .put("phase", phase)
                    .put("lineCount", lineCount)
                    .put("occupancy", occupancy)
                synchronized(pageDecisions) {
                    pageDecisions[bubbleId] = obj
                }
            }
            com.example.pipeline.wipe.MaskWiper.onWipeDecisions = { dumps ->
                val arr = JSONArray()
                for (d in dumps) arr.put(JSONObject()
                    .put("unitId", d.unitId).put("coverage", d.coverage.toDouble())
                    .put("uncovered", d.uncovered).put("totalInk", d.totalInk)
                    .put("outside", d.outside).put("enclosureId", d.enclosureId)
                    .put("decision", d.decision).put("reason", d.reason)
                    .put("inkByEnclosure", d.inkByEnclosure)
                    .put("enclosureBounds", d.enclosureBounds).put("enclosureArea", d.enclosureArea)
                    .put("residueRisk", d.residueRisk).put("outsideBeyondRect", d.outsideBeyondRect)
                    .put("foreign", d.foreign).put("beyondBounds", d.beyondBounds))
                File(outDir, "wipe_decisions_${page.id}.json").writeText(arr.toString(1))
            }
            val result = try {
                runBlocking { pipeline.processPage(page) { } }
            } finally {
                Typesetter.onLayoutDecided = null
                com.example.pipeline.wipe.MaskWiper.onWipeDecisions = null
            }
            val rec = JSONObject()
                .put("page", name).put("status", result.status.name)
                .put("bubbles", result.getBubbles().size)
                .put("error", result.errorMessage)
            if (result.status == PageStatus.DONE && result.finalImagePath.isNotBlank()) {
                val dest = File(outDir, name.substringBeforeLast('.') + "_translated.jpg")
                File(result.finalImagePath).copyTo(dest, overwrite = true)
                rec.put("outBytes", dest.length())
            }
            if (result.wipedImagePath.isNotBlank() && File(result.wipedImagePath).exists()) {
                val wipedDest = File(outDir, name.substringBeforeLast('.') + "_wiped.jpg")
                val bmp = BitmapFactory.decodeFile(result.wipedImagePath)
                if (bmp != null) {
                    wipedDest.outputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    bmp.recycle()
                } else {
                    File(result.wipedImagePath).copyTo(wipedDest, overwrite = true)
                }
            }
            val sidecarSrc = File(ctx.cacheDir, "sidecar_${page.id}.json")
            if (sidecarSrc.exists()) {
                sidecarSrc.copyTo(File(outDir, "sidecar_${page.id}.json"), overwrite = true)
            }
            if (pageDecisions.isNotEmpty()) {
                layoutDumpFile.appendText(pageDecisions.values.joinToString("\n") { it.toString() } + "\n")
            }
            Log.i(TAG, rec.toString())
            summary.put(rec)
        }
        File(outDir, "render_summary.json").writeText(summary.toString(1))
        val done = (0 until summary.length()).count { summary.getJSONObject(it).getString("status") == "DONE" }
        Log.i(TAG, "render done count=$done of ${summary.length()}")
        assertEquals("all rendered pages DONE", pages.size, done)
    }
}
