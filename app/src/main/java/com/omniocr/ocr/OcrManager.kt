package com.omniocr.ocr

import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.omniocr.data.Accelerator
import com.omniocr.data.AppSettings
import com.omniocr.data.MlKitScript
import com.omniocr.data.ModelManager
import com.omniocr.data.PaddleQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

data class PageOutput(
    val result: EngineResult,
    val text: String,
    val lines: List<OcrLine>,
    val barcodes: List<String>,
    val language: String?,
    /** Clockwise rotation applied to the input image (auto page orientation). */
    val rotation: Int = 0,
)

/** Orchestrates engines, caching heavy sessions, and post-processing (layout, barcodes, language). */
class OcrManager(private val context: Context, private val models: ModelManager) {

    val mlkit = MlKitEngine()
    private var paddle: PaddleEngine? = null
    private var paddleKey: String? = null
    private val paddleLock = Mutex()
    private var tess: TesseractEngine? = null
    private val tessLock = Mutex()
    private val barcodeScanner by lazy { BarcodeScanning.getClient() }
    private val langId by lazy { LanguageIdentification.getClient() }

    suspend fun process(bitmap: Bitmap, s: AppSettings, engine: EngineType = s.engine): PageOutput = coroutineScope {
        val barcodesJob: kotlinx.coroutines.Deferred<List<String>>? = if (s.detectBarcodes) async { runCatching { scanBarcodes(bitmap) }.getOrDefault(emptyList()) } else null
        val result = runEngine(bitmap, s, engine)
        val laid = Layout.analyze(result.lines)
        val text = if (result.markdown != null) ClaudeEngine.stripMarkdown(result.markdown) else laid.text
        val language = runCatching { identifyLanguage(text) }.getOrNull()
        PageOutput(result, text, laid.lines, barcodesJob?.await() ?: emptyList(), language, result.rotation)
    }

    suspend fun runEngine(bitmap: Bitmap, s: AppSettings, engine: EngineType): EngineResult = when (engine) {
        EngineType.MLKIT -> mlkit.recognize(bitmap, s.mlkitScript)
        EngineType.PADDLE -> runPaddle(bitmap, s)
        EngineType.TESSERACT -> runTesseract(bitmap, s)
        EngineType.CLAUDE -> withContext(Dispatchers.IO) {
            require(s.claudeApiKey.isNotBlank()) { "Ajoutez votre clé API Anthropic dans Réglages › Claude Vision." }
            ClaudeEngine(s.claudeApiKey.trim(), s.claudeModel).use { it.recognize(bitmap, s.claudeMarkdown) }
        }
        EngineType.AUTO -> fused(bitmap, s, withTesseract = false)
        EngineType.FUSION -> fused(bitmap, s, withTesseract = true)
    }

    /**
     * Runs PaddleOCR and the other engines in parallel. PaddleOCR also detects the page orientation:
     * if the page had to be rotated, the other engines are re-run on the rotated image so that all
     * geometries share the same frame before fusion.
     */
    private suspend fun fused(bitmap: Bitmap, s: AppSettings, withTesseract: Boolean): EngineResult = coroutineScope {
        val hasTess = withTesseract && s.tessLangs.split('+').all { it.isNotBlank() && it in models.installedTessLangs(s.tessBest) }
        val p = async { runCatching { runPaddle(bitmap, s) }.getOrNull() }
        var m = async { runCatching { mlkit.recognize(bitmap, autoScript(s)) }.getOrNull() }
        var t = if (hasTess) async { runCatching { runTesseract(bitmap, s) }.getOrNull() } else null
        val paddle = p.await()
        val rot = paddle?.rotation ?: 0
        if (rot != 0) {
            val rotated = com.omniocr.image.ImageTools.rotate(bitmap, rot)
            m.cancel(); t?.cancel()
            m = async { runCatching { mlkit.recognize(rotated, autoScript(s)) }.getOrNull() }
            t = if (hasTess) async { runCatching { runTesseract(rotated, s) }.getOrNull() } else null
        }
        val res = Fusion.fuse(listOfNotNull(m.await(), paddle, t?.await()))
        res.copy(rotation = rot)
    }

    /** ML Kit script that matches the selected Paddle recogniser. */
    private fun autoScript(s: AppSettings): MlKitScript = when {
        s.mlkitScript != MlKitScript.LATIN -> s.mlkitScript
        s.paddleRec.startsWith("ch") -> MlKitScript.CHINESE
        s.paddleRec == "korean" -> MlKitScript.KOREAN
        s.paddleRec == "devanagari" -> MlKitScript.DEVANAGARI
        else -> MlKitScript.LATIN
    }

    suspend fun runPaddle(bitmap: Bitmap, s: AppSettings): EngineResult = withContext(Dispatchers.Default) {
        paddleLock.withLock {
            val det = if (s.paddleQuality == PaddleQuality.SERVER && models.isDownloaded(models.paddleDetServer))
                models.paddleDetServer else models.paddleDetMobile
            var recModel = models.recModel(s.paddleRec)
            if (!models.isAvailable(recModel)) recModel = models.recModel("latin")
            if (s.paddleQuality == PaddleQuality.SERVER && s.paddleRec == "ch" && models.isDownloaded(models.recModel("ch_server")))
                recModel = models.recModel("ch_server")
            val key = listOf(det.id, recModel.id, s.paddleAngleCls, s.accelerator, s.threads, s.detLimitSide).joinToString("|")
            if (paddle == null || paddleKey != key) {
                paddle?.close(); paddle = null
                val cfg = PaddleConfig(
                    det = models.ensureLocal(det),
                    rec = models.ensureLocal(recModel),
                    cls = if (s.paddleAngleCls) models.ensureLocal(models.paddleCls) else null,
                    accelerator = s.accelerator,
                    threads = s.threads,
                    limitSide = s.detLimitSide,
                )
                // NNAPI / XNNPACK may refuse some dynamic-shape graphs → transparent CPU fallback
                paddle = runCatching { PaddleEngine(cfg) }.getOrElse { PaddleEngine(cfg.copy(accelerator = Accelerator.CPU)) }
                paddleKey = key
            }
            val engine = paddle!!
            runCatching { engine.recognize(bitmap) }.getOrElse { e ->
                if (engine.config.accelerator == Accelerator.CPU) throw e
                engine.close()
                paddle = PaddleEngine(engine.config.copy(accelerator = Accelerator.CPU))
                paddle!!.recognize(bitmap)
            }
        }
    }

    suspend fun runTesseract(bitmap: Bitmap, s: AppSettings): EngineResult = withContext(Dispatchers.Default) {
        tessLock.withLock {
            val langs = s.tessLangs.ifBlank { "eng" }
            val installed = models.installedTessLangs(s.tessBest)
            val missing = langs.split('+').filter { it !in installed }
            require(missing.isEmpty()) { "Langue(s) Tesseract non installée(s) : ${missing.joinToString()} — Réglages › Modèles." }
            val path = models.tessDataPath(s.tessBest)
            val key = "${path.absolutePath}|$langs"
            if (tess == null || tess!!.key != key) {
                tess?.close(); tess = TesseractEngine(path, langs)
            }
            tess!!.recognize(bitmap)
        }
    }

    suspend fun scanBarcodes(bitmap: Bitmap): List<String> =
        barcodeScanner.process(InputImage.fromBitmap(bitmap, 0)).await().mapNotNull { it.rawValue ?: it.displayValue }

    suspend fun identifyLanguage(text: String): String? {
        if (text.length < 8) return null
        val code = langId.identifyLanguage(text.take(2000)).await()
        return code.takeIf { it != "und" }
    }

    /** Releases the heavy native sessions (called when memory is low). */
    fun trim() {
        paddle?.close(); paddle = null; paddleKey = null
        tess?.close(); tess = null
    }
}
