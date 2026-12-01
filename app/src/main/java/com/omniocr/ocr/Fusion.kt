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

    /**
     * Character-level ROVER: every reading is aligned (edit-distance backtrace) on the medoid reading,
     * then each character position and each insertion slot is decided by weighted vote.
     * Random OCR errors (noise, compression) differ between frames/scales and cancel out.
     */
    fun consensus(readings: List<Pair<String, Float>>): String {
        val rs = readings.filter { it.first.isNotBlank() }
        if (rs.isEmpty()) return ""
        if (rs.size <= 2) return rs.maxBy { it.second }.first
        val medoid = rs.minBy { r -> rs.sumOf { o -> (levenshtein(r.first, o.first) * o.second).toDouble() } }.first
        val n = medoid.length
        val charVotes = Array(n) { HashMap<String, Float>() }
        val insVotes = Array(n + 1) { HashMap<String, Float>() }
        for ((text, w) in rs) {
            val ops = align(medoid, text)
            val ins = Array(n + 1) { StringBuilder() }
            val sub = arrayOfNulls<String>(n)
            for (op in ops) when (op.kind) {
                'M', 'S' -> sub[op.i] = op.c.toString()
                'D' -> sub[op.i] = ""
                'I' -> ins[op.i].append(op.c)
            }
            for (i in 0 until n) charVotes[i].merge(sub[i] ?: "", w, Float::plus)
            for (i in 0..n) insVotes[i].merge(ins[i].toString(), w, Float::plus)
        }
        val sb = StringBuilder()
        for (i in 0..n) {
            sb.append(insVotes[i].maxBy { it.value }.key)
            if (i < n) sb.append(charVotes[i].maxBy { it.value }.key)
        }
        return sb.toString().replace(Regex(" {2,}"), " ").trim()
    }

    private class Op(val kind: Char, val i: Int, val c: Char)

    /** Alignment of [b] onto [a]: M/S at a-position i, D (a[i] missing in b), I (char inserted before a[i]). */
    private fun align(a: String, b: String): List<Op> {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        val ops = ArrayList<Op>()
        var i = a.length; var j = b.length
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && d[i][j] == d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1) {
                ops += Op(if (a[i - 1] == b[j - 1]) 'M' else 'S', i - 1, b[j - 1]); i--; j--
            } else if (i > 0 && d[i][j] == d[i - 1][j] + 1) {
                ops += Op('D', i - 1, ' '); i--
            } else {
                ops += Op('I', i, b[j - 1]); j--
            }
        }
        // insertions were collected right-to-left
        return ops.reversed()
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
