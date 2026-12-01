package com.omniocr.ocr

import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-engine fusion (ROVER-like). Lines of every engine are grouped by spatial overlap; for each
 * group every engine proposes a candidate string, and the winner is chosen by
 *  1) consensus — the candidate closest (edit distance) to the other engines' candidates,
 *  2) confidence — as tie-breaker / when only two engines disagree.
 */
object Fusion {

    fun fuse(results: List<EngineResult>): EngineResult {
        val nonEmpty = results.filter { it.lines.isNotEmpty() }
        if (nonEmpty.isEmpty()) return results.firstOrNull() ?: EngineResult(emptyList(), "Fusion", 0)
        if (nonEmpty.size == 1) return nonEmpty[0]

        data class Item(val engine: Int, val line: OcrLine, val rect: RectF)
        val items = nonEmpty.flatMapIndexed { ei, r -> r.lines.map { Item(ei, it, it.box.bounds()) } }
        val parent = IntArray(items.size) { it }
        fun find(x: Int): Int { var a = x; while (parent[a] != a) { parent[a] = parent[parent[a]]; a = parent[a] }; return a }
        fun union(a: Int, b: Int) { parent[find(a)] = find(b) }

        for (i in items.indices) for (j in i + 1 until items.size) {
            if (items[i].engine == items[j].engine) continue
            if (overlap(items[i].rect, items[j].rect)) union(i, j)
        }
        val groups = items.indices.groupBy { find(it) }.values

        val out = ArrayList<OcrLine>()
        for (g in groups) {
            val byEngine = g.map { items[it] }.groupBy { it.engine }
            // Build one candidate per engine
            data class Cand(val engine: Int, val lines: List<OcrLine>, val text: String, val conf: Float)
            val cands = byEngine.map { (e, its) ->
                val ls = its.map { it.line }.sortedWith(compareBy({ (it.box.bounds().centerY() / max(1f, it.box.bounds().height())).toInt() }, { it.box.bounds().left }))
                val text = ls.joinToString(" ") { it.text }
                val chars = ls.sumOf { it.text.length }.coerceAtLeast(1)
                val conf = ls.sumOf { (it.confidence * it.text.length).toDouble() }.toFloat() / chars
                Cand(e, ls, text, conf)
            }
            if (cands.size == 1) {
                val c = cands[0]
                // Line seen by a single engine: keep only if confident enough
                if (c.conf >= 0.75f && c.text.trim().length > 1 || c.conf >= 0.9f) out += c.lines
                continue
            }
            val best = if (cands.size >= 3) {
                cands.minBy { c -> cands.filter { it !== c }.sumOf { o -> normDist(c.text, o.text).toDouble() } - c.conf * 0.05 }
            } else {
                val (a, b) = cands
                if (norm(a.text) == norm(b.text)) (if (a.conf >= b.conf) a else b)
                else if (a.conf >= b.conf) a else b
            }
            val agreeing = cands.count { it !== best && normDist(it.text, best.text) < 0.15f }
            val boost = if (agreeing > 0) 0.03f * agreeing else 0f
            out += best.lines.map { it.copy(confidence = (it.confidence + boost).coerceAtMost(1f), source = it.source + "*") }
        }
        val names = nonEmpty.joinToString(" + ") { it.engine.substringBefore(" (") }
        return EngineResult(out, "Fusion: $names", results.maxOf { it.timeMs })
    }

    private fun overlap(a: RectF, b: RectF): Boolean {
        val ix = min(a.right, b.right) - max(a.left, b.left)
        val iy = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (ix <= 0 || iy <= 0) return false
        val inter = ix * iy
        val minArea = min(a.width() * a.height(), b.width() * b.height()).coerceAtLeast(1f)
        val vOverlap = iy / min(a.height(), b.height()).coerceAtLeast(1f)
        return inter / minArea > 0.45f && vOverlap > 0.5f
    }

    private fun norm(s: String) = s.lowercase().filter { !it.isWhitespace() }

    fun normDist(a: String, b: String): Float {
        val x = norm(a); val y = norm(b)
        if (x.isEmpty() && y.isEmpty()) return 0f
        return levenshtein(x, y).toFloat() / max(x.length, y.length)
    }

    fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
