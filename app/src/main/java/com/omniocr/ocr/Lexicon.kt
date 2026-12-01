package com.omniocr.ocr

import java.io.InputStream
import kotlin.math.abs

/**
 * Word-frequency lexicon (FrequencyWords, built from OpenSubtitles — i.e. exactly the vocabulary of
 * subtitles and TV programmes) used to clean OCR output of degraded video:
 *  - between several readings of a word, prefer the one that exists;
 *  - otherwise Norvig-style single-edit correction to the most frequent existing word;
 *  - French elision fixes ("lhistoire" / "I'histoire" → "l'histoire").
 * Capitalised words (names, places) and short words are never "corrected".
 */
class Lexicon private constructor(val lang: String, private val rank: HashMap<String, Int>) {

    /** accent-free form → most frequent word having it (e.g. "francais" → "français"). */
    private val accented: HashMap<String, String> = HashMap<String, String>().also { m ->
        for ((w, _) in rank.entries.sortedBy { it.value }) { val k = strip(w); if (k != w) m.putIfAbsent(k, w) }
    }

    fun contains(w: String) = rank.containsKey(w.lowercase())
    private fun freq(w: String) = rank[w.lowercase()]?.let { 1.0 / (it + 10) } ?: 0.0

    /** Share of words of [text] known to this lexicon (to pick the language). */
    fun coverage(text: String): Float {
        val ws = WORD.findAll(text).map { it.value }.filter { it.length > 1 }.toList()
        if (ws.isEmpty()) return 0f
        return ws.count { known(it) }.toFloat() / ws.size
    }

    private fun known(w: String): Boolean {
        val l = w.lowercase()
        if (rank.containsKey(l)) return true
        if (lang == "fr") {
            val e = ELISION.matchEntire(l)
            if (e != null && rank.containsKey(e.groupValues[2])) return true
        }
        return false
    }

    /**
     * Corrects [text]. [alternatives] are other readings of the same text (other frames / scales);
     * their words are preferred over dictionary guesses.
     */
    fun correct(text: String, alternatives: List<String> = emptyList()): String {
        val altWords = alternatives.flatMap { a -> WORD.findAll(a).map { it.value }.distinct() }.groupingBy { it }.eachCount()
        val nAlt = alternatives.size
        val sb = StringBuilder()
        var last = 0
        val sentenceStart = Regex("(^|[.!?…»:]\\s*)$")
        for (m in WORD.findAll(text)) {
            sb.append(text, last, m.range.first)
            val w = m.value
            val atStart = sentenceStart.containsMatchIn(text.substring(0, m.range.first).takeLast(3)) || m.range.first == 0
            // A word read identically on most frames is trusted (rare words, jargon, codes…)
            val agreed = nAlt >= 3 && (altWords[w] ?: 0) >= nAlt * 0.3
            sb.append(fixWord(w, altWords, atStart, cautious = agreed))
            last = m.range.last + 1
        }
        sb.append(text.substring(last))
        return sb.toString()
    }

    private fun fixWord(w: String, alt: Map<String, Int>, atStart: Boolean, cautious: Boolean = false): String {
        if (lang == "fr") {
            // I'histoire / 1'histoire / |'histoire → l'histoire ; lhistoire → l'histoire
            val bad = Regex("^[I1|](['’])(\\p{Ll}.*)$").matchEntire(w)
            if (bad != null && rank.containsKey(bad.groupValues[2].lowercase())) return "l'" + bad.groupValues[2]
            if (!known(w) && w.length >= 4 && w[0].isLowerCase()) {
                val glued = Regex("^(qu|[ldjmnstc])([aeiouyhéèêàâîôû].+)$").matchEntire(w.lowercase())
                if (glued != null && rank.containsKey(glued.groupValues[2])) return glued.groupValues[1] + "'" + w.substring(glued.groupValues[1].length)
            }
        }
        val capitalised = w[0].isUpperCase()
        // Accents lost on low-resolution video: "emission" → "émission" when that form is far more common
        if (w.length >= 3 && (!capitalised || atStart)) {
            val acc = accented[strip(w.lowercase())]
            if (acc != null && acc != w.lowercase() && (rank[acc] ?: Int.MAX_VALUE) * 4 < (rank[w.lowercase()] ?: Int.MAX_VALUE)) {
                return if (capitalised) acc.replaceFirstChar { it.uppercase() } else acc
            }
        }
        if (known(w) || w.length < 3) return w
        if (capitalised && !atStart) return w // probably a proper noun
        if (cautious) {
            // all frames agree on an unknown word: only fix a single slip towards a very common word
            if (w.length < 4) return w
            val altOne = alt.keys.filter { it != w && known(it) && Fusion.levenshtein(it.lowercase(), w.lowercase()) == 1 }.maxByOrNull { alt[it]!! }
            if (altOne != null) return altOne
            val one = edits1(w.lowercase()).filter { (rank[it] ?: Int.MAX_VALUE) < 5000 }.minByOrNull { rank[it]!! } ?: return w
            return if (capitalised) one.replaceFirstChar { it.uppercase() } else one
        }
        // 1) another reading of this word that exists
        val fromAlt = alt.keys.filter { it != w && known(it) && Fusion.levenshtein(it.lowercase(), w.lowercase()) <= maxOf(1, w.length / 4) }
            .maxByOrNull { alt[it]!! * 10 + freq(it) }
        if (fromAlt != null) return fromAlt
        if (w.length < 4) return w
        // 2) single edit towards the most frequent known word
        val lw = w.lowercase()
        val best = edits1(lw).filter { rank.containsKey(it) }.maxByOrNull { freq(it) }
            ?: if (lw.length >= 5) nearest2(lw) else null
        if (best == null) return w
        return if (capitalised) best.replaceFirstChar { it.uppercase() } else best
    }

    /** Most frequent common word at edit distance 2 (bounded brute force, a few ms). */
    private fun nearest2(w: String): String? {
        var best: String? = null; var bestRank = Int.MAX_VALUE
        for ((cand, r) in rank) {
            if (r >= 20_000 || r >= bestRank || abs(cand.length - w.length) > 2) continue
            if (boundedLevenshtein(w, cand, 2) <= 2) { best = cand; bestRank = r }
        }
        return best
    }

    private fun boundedLevenshtein(a: String, b: String, max: Int): Int {
        var prev = IntArray(b.length + 1) { it }; var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i; var rowMin = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > max) return max + 1
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    private fun edits1(w: String): Set<String> {
        val out = HashSet<String>()
        for (i in 0..w.length) {
            val a = w.substring(0, i); val b = w.substring(i)
            if (b.isNotEmpty()) out += a + b.substring(1)
            if (b.length > 1) out += a + b[1] + b[0] + b.substring(2)
            for (c in ALPHABET) {
                if (b.isNotEmpty()) out += a + c + b.substring(1)
                out += a + c + b
            }
        }
        // classic OCR confusions spanning two characters
        out += w.replace("rn", "m"); out += w.replace("m", "rn"); out += w.replace("cl", "d"); out += w.replace("vv", "w")
        return out
    }

    companion object {
        fun strip(w: String): String = java.text.Normalizer.normalize(w, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        private val WORD = Regex("[\\p{L}0-9|]+(?:['’][\\p{L}]+)?")
        private val ELISION = Regex("^(qu|[ldjmnstc])['’](.+)$")
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzéèêëàâîïôûùüç"

        fun load(lang: String, input: InputStream): Lexicon {
            val map = HashMap<String, Int>(110_000)
            input.bufferedReader().useLines { lines -> lines.forEachIndexed { i, l -> val w = l.trim(); if (w.isNotEmpty()) map.putIfAbsent(w, i) } }
            return Lexicon(lang, map)
        }

        /** Picks the lexicon that best covers [text] (null if none applies, e.g. other language). */
        fun pick(text: String, lexicons: List<Lexicon>): Lexicon? =
            lexicons.map { it to it.coverage(text) }.filter { it.second >= 0.5f }.maxByOrNull { it.second }?.first
    }
}
