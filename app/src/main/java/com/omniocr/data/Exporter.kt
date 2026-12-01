package com.omniocr.data

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import com.omniocr.ocr.OcrDocument
import kotlinx.serialization.json.Json
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.atan2
import kotlin.math.hypot

enum class ExportFormat(val label: String, val ext: String, val mime: String) {
    SRT("Sous-titres SRT (horodatés)", "srt", "application/x-subrip"),
    VTT("Sous-titres WebVTT", "vtt", "text/vtt"),
    TXT("Texte (.txt)", "txt", "text/plain"),
    MD("Markdown (.md)", "md", "text/markdown"),
    PDF("PDF consultable (image + texte)", "pdf", "application/pdf"),
    DOCX("Word (.docx)", "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    JSON("JSON (coordonnées + confiance)", "json", "application/json"),
    CSV("CSV (lignes)", "csv", "text/csv"),
}

class Exporter(private val context: Context, private val history: HistoryRepository) {

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun export(doc: OcrDocument, format: ExportFormat): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safe = doc.title.replace(Regex("[^\\p{L}\\p{N}_ -]"), "_").take(60).ifBlank { "ocr" }
        val f = File(dir, "$safe.${format.ext}")
        when (format) {
            ExportFormat.TXT -> f.writeText(if (doc.isVideo) videoText(doc) else doc.fullText)
            ExportFormat.SRT -> f.writeText(subtitles(doc, vtt = false))
            ExportFormat.VTT -> f.writeText(subtitles(doc, vtt = true))
            ExportFormat.MD -> f.writeText(markdown(doc))
            ExportFormat.JSON -> f.writeText(json.encodeToString(OcrDocument.serializer(), doc))
            ExportFormat.CSV -> f.writeText(csv(doc))
            ExportFormat.PDF -> pdf(doc, f)
            ExportFormat.DOCX -> docx(doc, f)
        }
        return f
    }

    private fun subtitles(doc: OcrDocument, vtt: Boolean) = buildString {
        fun ts(ms: Long): String {
            val h = ms / 3_600_000; val m = ms / 60_000 % 60; val sec = ms / 1000 % 60; val milli = ms % 1000
            return "%02d:%02d:%02d%s%03d".format(h, m, sec, if (vtt) "." else ",", milli)
        }
        if (vtt) append("WEBVTT\n\n")
        var n = 1
        doc.pages.filter { it.text.isNotBlank() }.forEachIndexed { i, p ->
            val start = p.startMs ?: (i * 3000L)
            val end = (p.endMs ?: (start + 2000)).coerceAtLeast(start + 500)
            append(n++).append('\n').append(ts(start)).append(" --> ").append(ts(end)).append('\n')
            append(p.text.trim().lines().filter { it.isNotBlank() }.joinToString("\n")).append("\n\n")
        }
    }

    /** Plain text of a video, without the repetitions (same line shown several times). */
    private fun videoText(doc: OcrDocument): String {
        val seen = ArrayList<String>()
        val out = StringBuilder()
        for (p in doc.pages) for (line in p.text.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            val key = line.lowercase().filter { it.isLetterOrDigit() }
            if (key.isEmpty() || seen.takeLast(60).any { com.omniocr.ocr.Fusion.normDist(it, key) < 0.2f }) continue
            seen += key; out.append(line).append('\n')
        }
        return out.toString()
    }

    private fun markdown(doc: OcrDocument) = buildString {
        append("# ").append(doc.title).append("\n\n")
        doc.pages.forEachIndexed { i, p ->
            if (doc.pages.size > 1) append("## Page ${i + 1}\n\n")
            append(p.markdown ?: p.text).append("\n\n")
        }
    }

    private fun csv(doc: OcrDocument) = buildString {
        append("page,block,text,confidence,x0,y0,x1,y1,x2,y2,x3,y3,source\n")
        doc.pages.forEachIndexed { pi, p ->
            p.lines.forEach { l ->
                append(pi + 1).append(',').append(l.block).append(',')
                append('"').append(l.text.replace("\"", "\"\"")).append('"').append(',')
                append("%.3f".format(java.util.Locale.US, l.confidence)).append(',')
                append(l.box.p.joinToString(",") { "%.1f".format(java.util.Locale.US, it) }).append(',').append(l.source).append('\n')
            }
        }
    }

    /** Searchable PDF: page image + an (almost) invisible text layer aligned with every detected line. */
    private fun pdf(doc: OcrDocument, out: File) {
        val pdf = PdfDocument()
        doc.pages.forEachIndexed { i, page ->
            val img = history.imageFile(doc.id, page.imageFile)
            val bmp = if (img.exists()) BitmapFactory.decodeFile(img.path) else null
            val pw = 595; val ph = if (bmp != null) (595f * bmp.height / bmp.width).toInt() else 842
            val pg = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, i + 1).create())
            val c = pg.canvas
            if (bmp != null) {
                c.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), RectF(0f, 0f, pw.toFloat(), ph.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
                val s = pw.toFloat() / bmp.width
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(1, 0, 0, 0) }
                val hasGeometry = page.lines.any { it.box.bounds().width() > 0 }
                if (hasGeometry) {
                    for (l in page.lines) {
                        val p = l.box.p
                        val w = hypot((p[2] - p[0]).toDouble(), (p[3] - p[1]).toDouble()).toFloat() * s
                        val h = hypot((p[6] - p[0]).toDouble(), (p[7] - p[1]).toDouble()).toFloat() * s
                        if (w < 1 || h < 1) continue
                        val angle = Math.toDegrees(atan2((p[3] - p[1]).toDouble(), (p[2] - p[0]).toDouble())).toFloat()
                        paint.textSize = h * 0.8f; paint.textScaleX = 1f
                        val tw = paint.measureText(l.text).coerceAtLeast(1f)
                        paint.textScaleX = w / tw
                        c.save(); c.translate(p[0] * s, p[1] * s); c.rotate(angle)
                        c.drawText(l.text, 0f, h * 0.8f, paint); c.restore()
                    }
                } else drawTextPage(c, page.text, pw, ph, paint)
                bmp.recycle()
            } else {
                drawTextPage(c, page.text, pw, ph, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
            }
            pdf.finishPage(pg)
        }
        out.outputStream().use { pdf.writeTo(it) }
        pdf.close()
    }

    private fun drawTextPage(c: android.graphics.Canvas, text: String, pw: Int, ph: Int, paint: Paint) {
        paint.textSize = 10f
        var y = 40f
        for (line in text.lines()) { if (y > ph - 30) break; c.drawText(line, 36f, y, paint); y += 13f }
    }

    private fun docx(doc: OcrDocument, out: File) {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = StringBuilder()
        body.append("<w:p><w:pPr><w:pStyle w:val=\"Title\"/></w:pPr><w:r><w:t>${esc(doc.title)}</w:t></w:r></w:p>")
        doc.pages.forEachIndexed { i, p ->
            if (i > 0) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            for (para in p.text.split(Regex("\n\\s*\n"))) {
                body.append("<w:p>")
                para.lines().forEachIndexed { li, line ->
                    if (li > 0) body.append("<w:r><w:br/></w:r>")
                    body.append("<w:r><w:t xml:space=\"preserve\">${esc(line)}</w:t></w:r>")
                }
                body.append("</w:p>")
            }
        }
        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134" w:header="0" w:footer="0" w:gutter="0"/></w:sectPr></w:body></w:document>"""
        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
        val rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>"""
        ZipOutputStream(out.outputStream()).use { z ->
            fun put(name: String, s: String) { z.putNextEntry(ZipEntry(name)); z.write(s.toByteArray()); z.closeEntry() }
            put("[Content_Types].xml", contentTypes); put("_rels/.rels", rels); put("word/document.xml", documentXml)
        }
    }
}
