package com.omniocr.ocr

import android.graphics.Bitmap
import android.graphics.Point
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.omniocr.data.MlKitScript
import kotlinx.coroutines.tasks.await

/** Google ML Kit Text Recognition v2 (bundled models, on-device, GPU/NPU accelerated by Google). */
class MlKitEngine : AutoCloseable {
    private val recognizers = HashMap<MlKitScript, TextRecognizer>()

    fun recognizer(script: MlKitScript): TextRecognizer = synchronized(recognizers) {
        recognizers.getOrPut(script) {
            when (script) {
                MlKitScript.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                MlKitScript.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                MlKitScript.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                MlKitScript.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                MlKitScript.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
            }
        }
    }

    suspend fun recognize(bitmap: Bitmap, script: MlKitScript): EngineResult {
        val t0 = System.currentTimeMillis()
        val text = recognizer(script).process(InputImage.fromBitmap(bitmap, 0)).await()
        return EngineResult(toLines(text), "ML Kit v2 (${script.label})", System.currentTimeMillis() - t0)
    }

    override fun close() { recognizers.values.forEach { it.close() }; recognizers.clear() }

    companion object {
        fun quadOf(points: Array<Point>?, fallback: android.graphics.Rect?): Quad? {
            if (points != null && points.size == 4) return Quad(points.flatMap { listOf(it.x.toFloat(), it.y.toFloat()) })
            return fallback?.let { Quad.of(it) }
        }

        fun toLines(text: Text): List<OcrLine> {
            val out = ArrayList<OcrLine>()
            text.textBlocks.forEachIndexed { bi, block ->
                for (line in block.lines) {
                    val q = quadOf(line.cornerPoints, line.boundingBox) ?: continue
                    val words = line.elements.mapNotNull { e ->
                        quadOf(e.cornerPoints, e.boundingBox)?.let { OcrWord(e.text, e.confidence.takeIf { it > 0 } ?: 0.8f, it) }
                    }
                    // ML Kit returns 0 when confidence is not available for a script
                    val conf = line.confidence.takeIf { it > 0f } ?: 0.8f
                    out += OcrLine(line.text, conf, q, words, bi, "mlkit")
                }
            }
            return out
        }
    }
}
