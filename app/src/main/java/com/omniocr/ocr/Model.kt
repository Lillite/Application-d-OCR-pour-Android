package com.omniocr.ocr

import android.graphics.PointF
import android.graphics.RectF
import kotlinx.serialization.Serializable

/** Quadrilateral stored as 8 floats: x0,y0 (top-left) .. x3,y3 (bottom-left), clockwise. */
@Serializable
data class Quad(val p: List<Float>) {
    init { require(p.size == 8) }
    fun points() = (0 until 4).map { PointF(p[it * 2], p[it * 2 + 1]) }
    fun bounds(): RectF {
        val xs = listOf(p[0], p[2], p[4], p[6]); val ys = listOf(p[1], p[3], p[5], p[7])
        return RectF(xs.min(), ys.min(), xs.max(), ys.max())
    }
    val height: Float get() {
        val b = bounds(); return b.height()
    }
    fun scaled(sx: Float, sy: Float, dx: Float = 0f, dy: Float = 0f) =
        Quad(p.mapIndexed { i, v -> if (i % 2 == 0) v * sx + dx else v * sy + dy })

    companion object {
        fun of(r: RectF) = Quad(listOf(r.left, r.top, r.right, r.top, r.right, r.bottom, r.left, r.bottom))
        fun of(r: android.graphics.Rect) = of(RectF(r))
    }
}

@Serializable
data class OcrWord(val text: String, val confidence: Float, val box: Quad)

@Serializable
data class OcrLine(
    val text: String,
    /** 0..1 */
    val confidence: Float,
    val box: Quad,
    val words: List<OcrWord> = emptyList(),
    /** paragraph / block index after layout analysis */
    val block: Int = 0,
    val source: String = "",
)

@Serializable
data class OcrPage(
    val imageFile: String,
    val width: Int,
    val height: Int,
    val lines: List<OcrLine>,
    val engine: String,
    val timeMs: Long,
    /** Final text (may have been edited by the user). */
    val text: String,
    val barcodes: List<String> = emptyList(),
    val language: String? = null,
    /** Optional markdown output (Claude engine). */
    val markdown: String? = null,
    /** Video OCR: time span (ms) during which this text is on screen. */
    val startMs: Long? = null,
    val endMs: Long? = null,
    /** Video OCR: number of frames fused / read for this event. */
    val frames: Int = 0,
)

@Serializable
data class OcrDocument(
    val id: String,
    val title: String,
    val createdAt: Long,
    val pages: List<OcrPage>,
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
) {
    val fullText: String get() = pages.joinToString("\n\n") { it.text }
    val isVideo: Boolean get() = "video" in tags
}

enum class EngineType(val label: String, val description: String) {
    AUTO("Auto (intelligent)", "Choisit le meilleur moteur selon le script et la confiance"),
    FUSION("Fusion (max précision)", "Combine ML Kit + PaddleOCR (+ Tesseract) ligne par ligne"),
    MLKIT("Google ML Kit v2", "Ultra-rapide, Latin / Chinois / Japonais / Coréen / Devanagari"),
    PADDLE("PaddleOCR PP-OCRv5", "État de l'art open-source, texte incliné/courbé, 100+ langues"),
    TESSERACT("Tesseract 5 LSTM", "Documents imprimés, 120+ langues, mots + confiance"),
    CLAUDE("Claude Vision (cloud)", "Manuscrit, tableaux, mise en page → Markdown (clé API requise)"),
}

/** Result of a single engine on a single bitmap. Coordinates are in the bitmap pixel space. */
data class EngineResult(
    val lines: List<OcrLine>,
    val engine: String,
    val timeMs: Long,
    val markdown: String? = null,
    /** Clockwise rotation (degrees) that was applied to the input before producing these coordinates. */
    val rotation: Int = 0,
) {
    val meanConfidence: Float
        get() = if (lines.isEmpty()) 0f else {
            val total = lines.sumOf { it.text.length }.coerceAtLeast(1)
            lines.sumOf { (it.confidence * it.text.length).toDouble() }.toFloat() / total
        }
    val charCount: Int get() = lines.sumOf { it.text.length }
}
