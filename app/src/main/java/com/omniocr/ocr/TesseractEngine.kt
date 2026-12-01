package com.omniocr.ocr

import android.graphics.Bitmap
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/** Tesseract 5 (LSTM) through tesseract4android (OpenMP build → uses all big cores). */
class TesseractEngine(private val dataPath: File, private val langs: String) : AutoCloseable {

    private val api = TessBaseAPI()

    init {
        if (!api.init(dataPath.absolutePath, langs, TessBaseAPI.OEM_LSTM_ONLY)) {
            api.recycle()
            throw IllegalStateException("Impossible d'initialiser Tesseract ($langs). Téléchargez les langues dans Réglages › Modèles.")
        }
        api.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
        api.setVariable("preserve_interword_spaces", "1")
        api.setVariable("user_defined_dpi", "300")
    }

    val key get() = "${dataPath.absolutePath}|$langs"

    @Synchronized
    fun recognize(bitmap: Bitmap): EngineResult {
        val t0 = System.currentTimeMillis()
        api.setImage(bitmap)
        api.utF8Text // forces recognition
        val lines = ArrayList<OcrLine>()
        val it = api.resultIterator ?: return EngineResult(emptyList(), "Tesseract 5 ($langs)", 0)
        // Words, grouped into lines/blocks
        var blockIdx = 0
        val lineLevel = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
        val wordLevel = TessBaseAPI.PageIteratorLevel.RIL_WORD
        it.begin()
        var words = ArrayList<OcrWord>()
        do {
            if (it.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_BLOCK)) blockIdx++
            val isLineStart = it.isAtBeginningOf(lineLevel)
            if (isLineStart) words = ArrayList()
            val wText = it.getUTF8Text(wordLevel)
            val wRect = it.getBoundingRect(wordLevel)
            if (!wText.isNullOrBlank() && wRect != null) words += OcrWord(wText, it.confidence(wordLevel) / 100f, Quad.of(wRect))
            if (it.isAtFinalElement(lineLevel, wordLevel)) {
                val text = words.joinToString(" ") { w -> w.text }.trim()
                if (text.isNotEmpty()) {
                    val r = android.graphics.RectF(words.minOf { w -> w.box.bounds().left }, words.minOf { w -> w.box.bounds().top },
                        words.maxOf { w -> w.box.bounds().right }, words.maxOf { w -> w.box.bounds().bottom })
                    val conf = words.sumOf { w -> (w.confidence * w.text.length).toDouble() }.toFloat() / text.replace(" ", "").length.coerceAtLeast(1)
                    lines += OcrLine(text, conf.coerceIn(0f, 1f), Quad.of(r), words.toList(), blockIdx, "tesseract")
                }
            }
        } while (it.next(wordLevel))
        it.delete()
        api.clear()
        return EngineResult(lines, "Tesseract 5 ($langs)", System.currentTimeMillis() - t0)
    }

    override fun close() { api.recycle() }
}
