package com.example.ui.editor

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.db.AppDatabase
import com.example.data.db.PageEntity
import com.example.data.models.Bubble
import com.example.data.models.TextClass
import com.example.data.models.UnitState
import com.example.pipeline.image.ImageScaler
import com.example.pipeline.typeset.Typesetter
import com.example.pipeline.wipe.BubbleInterior
import com.example.pipeline.wipe.EnclosureMap
import com.example.utils.MediaStoreExporter
import com.example.utils.RunLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class ViewMode(val displayName: String) {
    ORIGINAL("Original"),
    WIPED("Wiped"),
    FINAL("Final")
}

data class EditorUiState(
    val page: PageEntity? = null,
    val bubbles: List<Bubble> = emptyList(),
    val selectedBubbleId: Int? = null,
    val viewMode: ViewMode = ViewMode.FINAL,
    val isRendering: Boolean = false,
    val isExporting: Boolean = false,
    val allPagesInJob: List<PageEntity> = emptyList(),
    val currentImageFile: File? = null,
    /** Flagged-bubble count from the latest re-render; null until the first one completes. */
    val coverageFlagCount: Int? = null
) {
    val selectedBubble: Bubble?
        get() = bubbles.find { it.id == selectedBubbleId }
}

class EditorViewModel(
    application: Application,
    private val pageId: Long
) : AndroidViewModel(application) {

    private val db = AppDatabase.getInstance(application)

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val _eventFlow = MutableSharedFlow<EditorEvent>()
    val eventFlow: SharedFlow<EditorEvent> = _eventFlow.asSharedFlow()

    private var cachedEnclosureKey: Triple<Long, Int, Int>? = null
    private var cachedEnclosureMap: EnclosureMap? = null

    init {
        loadPage(pageId)
    }

    fun loadPage(targetPageId: Long) {
        viewModelScope.launch {
            val page = db.jobDao().getPageByIdDirect(targetPageId) ?: return@launch
            val allPages = db.jobDao().getPagesForJobDirect(page.jobId)
            val bubbles = page.getBubbles()

            val initialFile = when (_uiState.value.viewMode) {
                ViewMode.ORIGINAL -> File(page.originalCachePath)
                ViewMode.WIPED -> if (page.wipedImagePath.isNotBlank()) File(page.wipedImagePath) else File(page.originalCachePath)
                ViewMode.FINAL -> if (page.finalImagePath.isNotBlank()) File(page.finalImagePath) else File(page.originalCachePath)
            }

            _uiState.value = _uiState.value.copy(
                page = page,
                bubbles = bubbles,
                allPagesInJob = allPages,
                currentImageFile = initialFile
            )
        }
    }

    fun setViewMode(mode: ViewMode) {
        val page = _uiState.value.page ?: return
        val file = when (mode) {
            ViewMode.ORIGINAL -> File(page.originalCachePath)
            ViewMode.WIPED -> if (page.wipedImagePath.isNotBlank()) File(page.wipedImagePath) else File(page.originalCachePath)
            ViewMode.FINAL -> if (page.finalImagePath.isNotBlank()) File(page.finalImagePath) else File(page.originalCachePath)
        }
        _uiState.value = _uiState.value.copy(viewMode = mode, currentImageFile = file)
    }

    fun selectBubble(id: Int?) {
        _uiState.value = _uiState.value.copy(selectedBubbleId = id)
    }

    /**
     * Tap-to-restore (prompt 20261118, Part 3): marks the unit RESTORED and
     * re-derives the final page from the original. The unit is excluded
     * from wipe and typeset, so the Japanese comes back exactly as drawn.
     * State rides the existing bubblesJson store via [reRenderLocally].
     */
    fun restoreBubble(id: Int) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(unitState = UnitState.RESTORED) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    /** Inverse of [restoreBubble]: the unit alone re-enters wipe + typeset. */
    fun reprocessBubble(id: Int) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(
                unitState = if (it.textClass == TextClass.SKIP) UnitState.SKIPPED else UnitState.PROCESSED
            ) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    fun updateBubbleText(id: Int, newTranslated: String) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(translated = newTranslated) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    fun updateBubbleBox(id: Int, newBox: List<Float>) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(box = newBox) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    fun toggleBubbleVisibility(id: Int) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(visible = !it.visible) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    fun adjustFontSize(id: Int, deltaSp: Float) {
        val updated = _uiState.value.bubbles.map {
            if (it.id == id) it.copy(fontSizeSp = (it.fontSizeSp + deltaSp).coerceIn(8f, 36f)) else it
        }
        _uiState.value = _uiState.value.copy(bubbles = updated)
        reRenderLocally()
    }

    fun deleteBubble(id: Int) {
        val updated = _uiState.value.bubbles.filter { it.id != id }
        _uiState.value = _uiState.value.copy(bubbles = updated, selectedBubbleId = null)
        reRenderLocally()
    }

    fun addNewBubble(x: Float = 0.3f, y: Float = 0.3f, width: Float = 0.2f, height: Float = 0.15f) {
        val newId = (_uiState.value.bubbles.maxOfOrNull { it.id } ?: 0) + 1
        val newBubble = Bubble(
            id = newId,
            text = "新テキスト",
            box = listOf(x, y, (x + width).coerceAtMost(0.95f), (y + height).coerceAtMost(0.95f)),
            translated = "New speech",
            fontSizeSp = 14f,
            visible = true
        )
        val updated = _uiState.value.bubbles + newBubble
        _uiState.value = _uiState.value.copy(bubbles = updated, selectedBubbleId = newId)
        reRenderLocally()
    }

    private fun reRenderLocally() {
        val page = _uiState.value.page ?: return
        val bubbles = _uiState.value.bubbles
        val origFile = File(page.originalCachePath)
        if (!origFile.exists()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRendering = true)
            withContext(Dispatchers.IO) {
                val context = getApplication<Application>()
                val origBmp = ImageScaler.loadBitmapFromFile(origFile) ?: return@withContext

                val encKey = Triple(page.id, origBmp.width, origBmp.height)
                val pageEnclosureMap = if (cachedEnclosureKey == encKey) {
                    cachedEnclosureMap
                } else {
                    try {
                        val pagePx = IntArray(origBmp.width * origBmp.height)
                        origBmp.getPixels(pagePx, 0, origBmp.width, 0, 0, origBmp.width, origBmp.height)
                        val pageLum = FloatArray(pagePx.size) { BubbleInterior.luminance(pagePx[it]) }
                        EnclosureMap.build(pageLum, origBmp.width, origBmp.height).also {
                            cachedEnclosureKey = encKey
                            cachedEnclosureMap = it
                        }
                    } catch (t: Throwable) {
                        RunLogger.logPageEvent(
                            context, page.jobId, page.pageIndex, "ENCLOSURE_MAP",
                            "Enclosure measurement failed (${t.message}) — merge and wipe fall back to box-only."
                        )
                        null
                    }
                }

                // Wipe: mask wipe only; null fails closed with the named
                // message and aborts the re-render, keeping prior state.
                val wipedBmp = com.example.pipeline.wipe.MaskWiper.wipeBubbles(
                    context,
                    origBmp,
                    bubbles,
                    enclosureMap = pageEnclosureMap,
                    onUnclipped = { unclipped ->
                        if (unclipped.isNotEmpty()) {
                            RunLogger.logPageEvent(
                                context, page.jobId, page.pageIndex, "ENCLOSURE_CLIP",
                                "Unclipped wipe units (no closed enclosure): $unclipped"
                            )
                        }
                    }
                ) ?: run {
                    _uiState.update { it.copy(isRendering = false) }
                    _eventFlow.emit(EditorEvent.ShowMessage(com.example.pipeline.wipe.CtdModelManager.UNAVAILABLE_MESSAGE))
                    return@withContext
                }

                // Coverage: flag bubbles that may still hold Japanese.
                val w = origBmp.width; val h = origBmp.height
                val origPx = IntArray(w * h); origBmp.getPixels(origPx, 0, w, 0, 0, w, h)
                val wipedPx = IntArray(w * h); wipedBmp.getPixels(wipedPx, 0, w, 0, 0, w, h)
                val coverageFlagCount = flaggedBubbleCount(origPx, wipedPx, w, h, bubbles)

                val wipedFile = File(context.cacheDir, "wiped_${page.id}.png")
                ImageScaler.saveBitmapPng(wipedBmp, wipedFile)

                // Typeset
                val typeset = Typesetter.typesetBubbles(context, wipedBmp, bubbles, enclosureMap = pageEnclosureMap)
                if (typeset.unclippedUnitIds.isNotEmpty()) {
                    RunLogger.logPageEvent(
                        context, page.jobId, page.pageIndex, "ENCLOSURE_CLIP",
                        "Unclipped typeset units (no closed enclosure): ${typeset.unclippedUnitIds}"
                    )
                }
                val finalBmp = typeset.bitmap
                val finalFile = File(context.cacheDir, "final_${page.id}.png")
                ImageScaler.saveBitmapPng(finalBmp, finalFile)

                // Sidecar JSON
                val sidecarFile = File(context.cacheDir, "sidecar_${page.id}.json")
                sidecarFile.writeText(Bubble.listToJsonString(bubbles))

                val updatedPage = page.copy(
                    bubblesJson = Bubble.listToJsonString(bubbles),
                    wipedImagePath = wipedFile.absolutePath,
                    finalImagePath = finalFile.absolutePath
                )
                db.jobDao().updatePage(updatedPage)

                val activeFile = when (_uiState.value.viewMode) {
                    ViewMode.ORIGINAL -> origFile
                    ViewMode.WIPED -> wipedFile
                    ViewMode.FINAL -> finalFile
                }

                _uiState.value = _uiState.value.copy(
                    page = updatedPage,
                    currentImageFile = activeFile,
                    isRendering = false,
                    coverageFlagCount = coverageFlagCount
                )
            }
        }
    }

    fun exportCurrentPage() {
        val page = _uiState.value.page ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isExporting = true)
            val result = MediaStoreExporter.exportPageToPictures(getApplication(), page)
            _uiState.value = _uiState.value.copy(isExporting = false)
            if (result.isSuccess) {
                _eventFlow.emit(EditorEvent.ShowMessage("Saved page to Pictures/Bubbleforge"))
            } else {
                _eventFlow.emit(EditorEvent.ShowMessage("Export failed: ${result.exceptionOrNull()?.message}"))
            }
        }
    }

    fun exportAllPagesInJob() {
        val pages = _uiState.value.allPagesInJob
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isExporting = true)
            val result = MediaStoreExporter.exportBatchToPictures(getApplication(), pages)
            _uiState.value = _uiState.value.copy(isExporting = false)
            if (result.isSuccess) {
                _eventFlow.emit(EditorEvent.ShowMessage("Exported ${result.getOrNull()} pages to Pictures/Bubbleforge"))
            } else {
                _eventFlow.emit(EditorEvent.ShowMessage("Export failed: ${result.exceptionOrNull()?.message}"))
            }
        }
    }

    fun shareBatchZip() {
        val page = _uiState.value.page ?: return
        val pages = _uiState.value.allPagesInJob
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isExporting = true)
            val result = MediaStoreExporter.createZipAndShare(getApplication(), page.jobId, pages)
            _uiState.value = _uiState.value.copy(isExporting = false)
            if (result.isSuccess) {
                val intent = result.getOrNull()
                if (intent != null) {
                    _eventFlow.emit(EditorEvent.LaunchShareIntent(intent))
                }
            } else {
                _eventFlow.emit(EditorEvent.ShowMessage("ZIP failed: ${result.exceptionOrNull()?.message}"))
            }
        }
    }
}

/**
 * Bubbles the shipped [com.example.pipeline.wipe.WipeGate.coverageFlags]
 * flags on this re-render — bubble count, not component count.
 */
internal fun flaggedBubbleCount(
    original: IntArray,
    wiped: IntArray,
    w: Int,
    h: Int,
    bubbles: List<Bubble>
): Int = com.example.pipeline.wipe.WipeGate.coverageFlags(original, wiped, w, h, bubbles).size

sealed class EditorEvent {
    data class ShowMessage(val message: String) : EditorEvent()
    data class LaunchShareIntent(val intent: Intent) : EditorEvent()
}
