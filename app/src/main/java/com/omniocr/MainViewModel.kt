package com.omniocr

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omniocr.data.AppSettings
import com.omniocr.image.ImageTools
import com.omniocr.image.PreprocessOptions
import com.omniocr.ocr.EngineType
import com.omniocr.ocr.OcrDocument
import com.omniocr.ocr.OcrPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

sealed interface JobState {
    data object Idle : JobState
    data class Running(val label: String, val progress: Float) : JobState
    data class Failed(val message: String) : JobState
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val omni = app as OmniApp
    val settingsRepo = omni.settings
    val models = omni.models
    val history = omni.history
    val ocr = omni.ocr
    val exporter = omni.exporter

    val settings: StateFlow<AppSettings> = settingsRepo.flow.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _job = MutableStateFlow<JobState>(JobState.Idle)
    val job: StateFlow<JobState> = _job.asStateFlow()
    private var running: Job? = null

    private val _openDoc = Channel<String>(Channel.BUFFERED)
    val openDoc = _openDoc.receiveAsFlow()

    /** Video shared from another app, waiting for the video setup screen. */
    val pendingVideo = MutableStateFlow<Uri?>(null)
    private val _routes = Channel<String>(Channel.BUFFERED)
    val routes = _routes.receiveAsFlow()
    fun navigate(route: String) { _routes.trySend(route) }

    init {
        viewModelScope.launch {
            history.load()
            // purge temporary docs (history disabled)
            history.docs.value.filter { "temp" in it.tags }.forEach { history.delete(it.id) }
        }
    }

    fun updateSettings(t: (AppSettings) -> AppSettings) = viewModelScope.launch { settingsRepo.update(t) }

    fun dismissError() { _job.value = JobState.Idle }
    fun cancel() { running?.cancel(); _job.value = JobState.Idle }

    private fun preprocessOptions(s: AppSettings, engine: EngineType) = PreprocessOptions(
        // Deep-learning detectors handle skew themselves; deskew mostly benefits Tesseract
        deskew = s.autoDeskew && engine in setOf(EngineType.TESSERACT, EngineType.FUSION),
        enhance = s.enhance, denoise = s.denoise, binarize = s.binarize, upscaleSmall = s.upscaleSmall,
    )

    /** Main entry point: images and/or PDFs → one OCR document. */
    fun processUris(uris: List<Uri>, title: String? = null, engine: EngineType? = null, fromCamera: Boolean = false) {
        if (uris.isEmpty()) return
        running?.cancel()
        running = viewModelScope.launch {
            val s = settings.value
            val eng = engine ?: s.engine
            val id = UUID.randomUUID().toString()
            val pages = ArrayList<OcrPage>()
            try {
                _job.value = JobState.Running("Préparation…", 0f)
                val ctx = getApplication<Application>()
                // Expand PDFs into pages
                val sources = ArrayList<suspend () -> Bitmap>()
                for (u in uris) {
                    val mime = ctx.contentResolver.getType(u) ?: ""
                    if (mime == "application/pdf" || u.toString().endsWith(".pdf", true)) {
                        val count = withContext(Dispatchers.IO) {
                            var n = 0
                            ImageTools.renderPdf(ctx, u) { i, _, bmp ->
                                val f = history.imageFile(id, "pdf_$i.png")
                                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                bmp.recycle(); n++
                            }
                            n
                        }
                        for (i in 0 until count) sources += { BitmapFactory.decodeFile(history.imageFile(id, "pdf_$i.png").path) }
                    } else sources += { withContext(Dispatchers.IO) { ImageTools.loadBitmap(ctx, u) } }
                }
                sources.forEachIndexed { i, src ->
                    _job.value = JobState.Running("Page ${i + 1}/${sources.size} — ${eng.label}", i.toFloat() / sources.size)
                    val original = src()
                    pages += ocrPage(id, i, original, s, eng, preprocessOptions(s, eng).copy(autoCrop = fromCamera && s.autoCropCamera))
                }
                val doc = OcrDocument(
                    id = id,
                    title = title ?: defaultTitle(pages.firstOrNull()?.text),
                    createdAt = System.currentTimeMillis(),
                    pages = pages,
                    tags = if (s.keepHistory) emptyList() else listOf("temp"),
                )
                history.save(doc)
                if (s.autoCopy) copyToClipboard(doc.fullText)
                _job.value = JobState.Idle
                _openDoc.send(id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                _job.value = JobState.Failed(e.message ?: e.toString())
            }
        }
    }

    private suspend fun ocrPage(id: String, index: Int, original: Bitmap, s: AppSettings, eng: EngineType, opts: PreprocessOptions): OcrPage {
        val srcName = "src_$index.jpg"
        history.saveImage(id, srcName, original)
        val processed = withContext(Dispatchers.Default) { ImageTools.preprocess(original, opts) }
        val out = ocr.process(processed, s, eng)
        val finalImage = if (out.rotation != 0) ImageTools.rotate(processed, out.rotation) else processed
        val pageName = "page_${index}_${System.currentTimeMillis() % 100000}.jpg"
        history.saveImage(id, pageName, finalImage)
        return OcrPage(
            imageFile = pageName, width = finalImage.width, height = finalImage.height,
            lines = out.lines, engine = out.result.engine, timeMs = out.result.timeMs,
            text = out.text, barcodes = out.barcodes, language = out.language, markdown = out.result.markdown,
        )
    }

    /** Re-runs a page with another engine and/or other pre-processing. */
    fun reprocessPage(docId: String, pageIndex: Int, engine: EngineType, opts: PreprocessOptions) {
        val doc = history.get(docId) ?: return
        running?.cancel()
        running = viewModelScope.launch {
            try {
                _job.value = JobState.Running("Nouvelle analyse — ${engine.label}", 0.1f)
                val src = history.imageFile(docId, "src_$pageIndex.jpg")
                val original = withContext(Dispatchers.IO) {
                    BitmapFactory.decodeFile(if (src.exists()) src.path else history.imageFile(docId, doc.pages[pageIndex].imageFile).path)
                }
                val old = doc.pages[pageIndex]
                val page = ocrPage(docId, pageIndex, original, settings.value, engine, opts)
                history.imageFile(docId, old.imageFile).takeIf { it.name != page.imageFile }?.delete()
                val pages = doc.pages.toMutableList().also { it[pageIndex] = page }
                history.save(doc.copy(pages = pages))
                _job.value = JobState.Idle
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                _job.value = JobState.Failed(e.message ?: e.toString())
            }
        }
    }

    fun updatePageText(docId: String, pageIndex: Int, text: String) = viewModelScope.launch {
        val doc = history.get(docId) ?: return@launch
        val pages = doc.pages.toMutableList()
        pages[pageIndex] = pages[pageIndex].copy(text = text)
        history.save(doc.copy(pages = pages))
    }

    fun deletePage(docId: String, pageIndex: Int) = viewModelScope.launch {
        val doc = history.get(docId) ?: return@launch
        history.save(doc.copy(pages = doc.pages.filterIndexed { i, _ -> i != pageIndex }))
    }

    fun rename(docId: String, title: String) = viewModelScope.launch {
        history.get(docId)?.let { history.save(it.copy(title = title)) }
    }

    fun togglePin(docId: String) = viewModelScope.launch {
        history.get(docId)?.let { history.save(it.copy(pinned = !it.pinned)) }
    }

    fun delete(docId: String) = viewModelScope.launch { history.delete(docId) }

    fun copyToClipboard(text: String) {
        val cm = getApplication<Application>().getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("OCR", text))
    }

    private fun defaultTitle(text: String?): String {
        val first = text?.lineSequence()?.map { it.trim() }?.firstOrNull { it.length >= 3 }?.take(40)
        val date = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).format(Date())
        return first ?: "Scan du $date"
    }
}
