package com.omniocr.ocr

import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Layout analysis: recursive XY-cut to detect columns / regions, then rows + paragraphs inside each
 * region. Produces a reading-order list of lines (with block ids) and the final text.
 */
object Layout {

    data class Laid(val lines: List<OcrLine>, val text: String)

    fun analyze(input: List<OcrLine>): Laid {
        val withBoxes = input.filter { it.box.bounds().width() > 0 && it.box.bounds().height() > 0 }
        if (withBoxes.size < input.size / 2 || withBoxes.isEmpty()) {
            // engine without geometry (Claude) → keep given order
            return Laid(input, input.joinToString("\n") { it.text })
        }
        val medH = withBoxes.map { lineHeight(it) }.sorted().let { it[it.size / 2] }.coerceAtLeast(4f)
        // Normalise the dominant text angle (slightly rotated photos) so that projections are clean.
        val angle = dominantAngle(withBoxes)
        val norm = if (kotlin.math.abs(angle) > 0.5) {
            val rad = Math.toRadians(-angle); val c = Math.cos(rad).toFloat(); val sn = Math.sin(rad).toFloat()
            withBoxes.associateWith { l -> Quad(l.box.p.chunked(2).flatMap { (x, y) -> listOf(x * c - y * sn, x * sn + y * c) }) }
        } else withBoxes.associateWith { it.box }
        val geo = HashMap<OcrLine, RectF>(); norm.forEach { (l, q) -> geo[l] = q.bounds() }
        val regions = ArrayList<List<OcrLine>>()
        xyCut(withBoxes, medH, regions, 0, geo)

        val outLines = ArrayList<OcrLine>()
        val sb = StringBuilder()
        var block = 0
        for (region in regions) {
            val rows = groupRows(region, medH, geo)
            var prevBottom = Float.NaN
            var prevLeft = Float.NaN
            for (row in rows) {
                val top = row.minOf { geo.getValue(it).top }
                val left = row.first().let { geo.getValue(it).left }
                val gap = if (prevBottom.isNaN()) 0f else top - prevBottom
                val newPara = !prevBottom.isNaN() && (gap > medH * 0.9f || (left - prevLeft) > medH * 1.5f)
                if (newPara) { block++; sb.append('\n') }
                // join items of the same row; large horizontal gaps become tabs (tables / forms)
                var lastRight = Float.NaN
                row.forEachIndexed { i, l ->
                    val b = geo.getValue(l)
                    if (i > 0) sb.append(if (b.left - lastRight > medH * 2.5f) '\t' else ' ')
                    sb.append(l.text)
                    lastRight = b.right
                    outLines += l.copy(block = block)
                }
                sb.append('\n')
                prevBottom = row.maxOf { geo.getValue(it).bottom }
                prevLeft = left
            }
            block++
            sb.append('\n')
        }
        return Laid(outLines, sb.toString().trim().replace(Regex("\n{3,}"), "\n\n"))
    }

    private fun lineHeight(l: OcrLine): Float {
        // Use the short side of the quad (robust to rotated lines)
        val p = l.box.p
        val h1 = Math.hypot((p[6] - p[0]).toDouble(), (p[7] - p[1]).toDouble())
        val h2 = Math.hypot((p[4] - p[2]).toDouble(), (p[5] - p[3]).toDouble())
        return ((h1 + h2) / 2).toFloat()
    }

    private fun dominantAngle(lines: List<OcrLine>): Double {
        val angles = lines.mapNotNull { l ->
            val p = l.box.p
            val dx = (p[2] - p[0]).toDouble(); val dy = (p[3] - p[1]).toDouble()
            if (Math.hypot(dx, dy) > lineHeight(l) * 2) Math.toDegrees(Math.atan2(dy, dx)) else null
        }.filter { kotlin.math.abs(it) < 30 }.sorted()
        return if (angles.size < 3) 0.0 else angles[angles.size / 2]
    }

    private fun xyCut(lines: List<OcrLine>, h: Float, out: MutableList<List<OcrLine>>, depth: Int, geo: Map<OcrLine, RectF>) {
        if (lines.size <= 1 || depth > 14) { out += lines; return }
        val boxes = lines.map { geo.getValue(it) }
        // A few lines may cross a gutter (titles, page numbers, OCR noise): tolerate ~5 %
        val tol = if (lines.size >= 12) (lines.size * 0.05).toInt().coerceAtMost(2) else 0
        val yGap = largestGap(boxes.map { it.top + h * 0.1f to it.bottom - h * 0.1f }, 0)
        val xGap = largestGap(boxes.map { it.left to it.right }, tol)
        val yScore = (yGap?.second ?: 0f) / (h * 1.2f)
        val xScore = (xGap?.second ?: 0f) / (h * 1.5f)
        if (yScore < 1f && xScore < 1f) { out += lines; return }
        val vertical = xScore > yScore
        val cut = if (vertical) xGap!!.first else yGap!!.first
        val (a, b) = lines.partition { if (vertical) geo.getValue(it).centerX() < cut else geo.getValue(it).centerY() < cut }
        if (a.isEmpty() || b.isEmpty()) { out += lines; return }
        xyCut(a, h, out, depth + 1, geo); xyCut(b, h, out, depth + 1, geo)
    }

    /**
     * Largest gap in a 1D projection where at most [tol] intervals overlap.
     * Returns (cut position, gap size).
     */
    private fun largestGap(intervals: List<Pair<Float, Float>>, tol: Int): Pair<Float, Float>? {
        // Sweep line over interval boundaries
        val events = ArrayList<Pair<Float, Int>>()
        intervals.forEach { (s, e) -> if (e > s) { events += s to 1; events += e to -1 } }
        if (events.isEmpty()) return null
        events.sortWith(compareBy({ it.first }, { it.second }))
        val minX = events.first().first; val maxX = events.last().first
        var depth = 0; var gapStart = Float.NaN
        var best: Pair<Float, Float>? = null
        for ((x, d) in events) {
            val before = depth
            depth += d
            if (before > tol && depth <= tol) gapStart = x
            if (before <= tol && depth > tol && !gapStart.isNaN()) {
                if (gapStart > minX && x < maxX) {
                    val g = x - gapStart
                    if (best == null || g > best.second) best = ((x + gapStart) / 2) to g
                }
                gapStart = Float.NaN
            }
        }
        return best
    }

    private fun groupRows(lines: List<OcrLine>, h: Float, geo: Map<OcrLine, RectF>): List<List<OcrLine>> {
        val sorted = lines.sortedBy { geo.getValue(it).centerY() }
        val rows = ArrayList<MutableList<OcrLine>>()
        for (l in sorted) {
            val b = geo.getValue(l)
            val row = rows.lastOrNull()
            if (row != null) {
                val rb = RectF(row.minOf { geo.getValue(it).left }, row.minOf { geo.getValue(it).top },
                    row.maxOf { geo.getValue(it).right }, row.maxOf { geo.getValue(it).bottom })
                val overlap = min(rb.bottom, b.bottom) - max(rb.top, b.top)
                if (overlap > min(rb.height(), b.height()) * 0.5f && kotlin.math.abs(rb.centerY() - b.centerY()) < h * 0.7f) {
                    row += l; continue
                }
            }
            rows += mutableListOf(l)
        }
        return rows.map { r -> r.sortedBy { geo.getValue(it).left } }
    }

    /** Merges hard line breaks into flowing paragraphs, fixing end-of-line hyphenation. */
    fun reflow(text: String): String = text.split(Regex("\n\\s*\n")).joinToString("\n\n") { para ->
        val sb = StringBuilder()
        for (line in para.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            if (sb.isEmpty()) { sb.append(line); continue }
            val last = sb.last()
            if (last == '-' && sb.length > 1 && sb[sb.length - 2].isLetter() && line.first().isLowerCase()) {
                sb.setLength(sb.length - 1); sb.append(line)
            } else if (line.startsWith("•") || line.startsWith("- ") || line.matches(Regex("^\\d+[.)].*"))) {
                sb.append('\n').append(line)
            } else sb.append(' ').append(line)
        }
        sb.toString()
    }
}
