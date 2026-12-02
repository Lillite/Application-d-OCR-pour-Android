package com.omniocr.video

import com.omniocr.ocr.EngineResult
import com.omniocr.ocr.Fusion
import com.omniocr.ocr.Layout
import com.omniocr.ocr.Lexicon
import kotlinx.coroutines.ensureActive
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Region of the frame to read, in fractions of width/height. */
data class Roi(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    companion object {
        val FULL = Roi()
        val SUBTITLES = Roi(0f, 0.62f, 1f, 0.98f)
        val TOP = Roi(0f, 0.02f, 1f, 0.38f)
        val CENTER = Roi(0f, 0.25f, 1f, 0.75f)
    }
}

data class VideoOptions(
    val samplesPerSecond: Float = 4f,
    val roi: Roi = Roi.FULL,
    val deinterlace: Boolean = true,
    /** Average aligned frames showing the same text (temporal denoising). */
    val temporalFusion: Boolean = true,
    /** Upscale factor applied before OCR (old SD video → text too small for detectors). */
    val upscale: Float = 2f,
    val enhance: Boolean = true,
    /** Light-on-dark text (old computer terminals): invert before OCR. 0 = auto, 1 = never, 2 = always. */
    val invert: Int = 0,
    val startMs: Long = 0,
    val endMs: Long = Long.MAX_VALUE,
    /** Max frames averaged together. */
    val maxFusedFrames: Int = 12,
    /** Each sample is first averaged with its neighbours (aligned) before being read: 1 = off, 3 = ±1 sample. */
    val slidingWindow: Int = 5,
)

/** Something that can give BGR frames of a video. */
interface FrameSource {
    val durationMs: Long
    /** BGR 8UC3 frame closest to [ms], or null. Caller releases it. */
    fun frameAt(ms: Long): Mat?
}

/** One subtitle / text event. */
data class VideoEvent(
    val startMs: Long,
    var endMs: Long,
    val candidates: MutableList<Candidate> = ArrayList(),
    val lexicons: List<Lexicon> = emptyList(),
) {
    data class Candidate(val result: EngineResult, val text: String, val confidence: Float, val frames: Int, val weight: Float = 1f)

    /** JPEG of the cleanest reading (what was actually OCR'd), and its confidence. */
    var imageJpeg: ByteArray? = null
    var imageWidth = 0
    var imageHeight = 0
    var imageConfidence = -1f
    /** Lines of the candidate the image belongs to (geometry matches the image). */
    var imageResult: EngineResult? = null

    private var cachedBest: Candidate? = null
    private var cachedSize = -1

    /** Consensus text across all readings of this event (character-level temporal ROVER). */
    fun best(): Candidate {
        if (cachedSize == candidates.size) cachedBest?.let { return it }
        val top = candidates.maxBy { it.confidence }
        val res = if (candidates.size <= 2) top else {
            val text = Fusion.consensus(candidates.map { it.text to it.confidence * it.weight })
            top.copy(text = text, confidence = candidates.map { it.confidence }.average().toFloat())
        }
        cachedBest = res; cachedSize = candidates.size
        return res
    }

    /** Final text: consensus + dictionary correction (FR/EN) when the language is recognised. */
    fun finalText(): String {
        val b = best().text
        val lex = Lexicon.pick(b, lexicons) ?: return b
        return lex.correct(b, candidates.map { it.text })
    }
}

/**
 * Video OCR pipeline made for bad, old sources (VHS, broadcast captures, CRT screens):
 *  1. sample frames, crop the region of interest, deinterlace;
 *  2. group consecutive frames whose content does not change;
 *  3. align them (phase correlation → VHS jitter) and average them: noise drops by √N while the
 *     static text stays → dramatically cleaner image;
 *  4. upscale + contrast + unsharp, then OCR (any engine);
 *  5. merge successive readings of the same text into one timed event, choosing the consensus text.
 */
class VideoOcrCore(
    private val source: FrameSource,
    private val opts: VideoOptions,
    private val ocr: suspend (Mat) -> EngineResult,
    private val lexicons: List<Lexicon> = emptyList(),
) {
    var onProgress: (Float, String, Int) -> Unit = { _, _, _ -> }

    private val events = ArrayList<VideoEvent>()

    /** Event being built + the ROI frames that showed it (for temporal fusion). */
    private var current: VideoEvent? = null
    private val currentFrames = ArrayList<Mat>()
    private var misses = 0

    suspend fun run(): List<VideoEvent> {
        val step = (1000f / opts.samplesPerSecond).roundToInt().coerceAtLeast(40).toLong()
        val start = opts.startMs.coerceAtLeast(0)
        val end = min(opts.endMs, source.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        var nulls = 0
        val half = (opts.slidingWindow.coerceIn(1, 7) - 1) / 2
        // window of prepared ROI frames: index half is the one being read
        val window = ArrayDeque<Pair<Long, Mat>>()
        var prevThumb: Mat? = null
        var prevReading: Reading? = null
        var lastOcrAt = Long.MIN_VALUE / 2

        suspend fun process(center: Int) {
            val (t, roi) = window.elementAt(center)
            val thumb = thumbnail(roi)
            // Static picture (terminal, still title card): no need to OCR again
            val static = prevThumb != null && prevReading != null && t - lastOcrAt < 2000 && changedFraction(prevThumb!!, thumb) < 0.002
            val reading = if (static) prevReading!!.let { Reading(it.result, it.text, it.confidence, null) } else {
                lastOcrAt = t
                if (half > 0 && window.size > 1) {
                    // only neighbours that show the same text (protects text changes)
                    val group = window.map { it.second }.filter { it === roi || similarText(roi, it) }
                    if (group.size > 1) { val f = fuse(group, roi); val r = read(f); f.release(); r } else read(roi)
                } else read(roi)
            }
            prevThumb?.release(); prevThumb = thumb; prevReading = reading
            accept(reading, roi.clone(), t, step)
        }

        var t = start
        while (t <= end) {
            coroutineContext.ensureActive()
            val frame = source.frameAt(t)
            if (frame == null && ++nulls > 8) break // end of stream
            if (frame != null) {
                nulls = 0
                window.addLast(t to prepare(frame)); frame.release()
                if (window.size > 2 * half + 1) window.removeFirst().second.release()
                if (window.size == 2 * half + 1) process(half)
            }
            val span = if (end == Long.MAX_VALUE) max(1L, t * 2) else max(1L, end - start)
            onProgress(((t - start).toFloat() / span).coerceIn(0f, 1f), fmt(t), events.size + (if (current != null) 1 else 0))
            t += step
        }
        // drain the tail of the window
        val firstUnread = if (window.size == 2 * half + 1) half + 1 else 0
        for (i in firstUnread until window.size) process(i)
        window.forEach { it.second.release() }
        closeCurrent()
        prevThumb?.release()
        return postProcess(events, step)
    }

    /**
     * True when [b] seems to show the same text as [a]: compares only high-contrast (text-like)
     * pixels, so a moving background does not count as a change.
     */
    private fun similarText(a: Mat, b: Mat): Boolean {
        val ma = textMask(a); val mb = textMask(b)
        val inter = Mat(); Core.bitwise_and(ma, mb, inter)
        val uni = Mat(); Core.bitwise_or(ma, mb, uni)
        val i = Core.countNonZero(inter).toDouble(); val u = Core.countNonZero(uni).toDouble()
        listOf(ma, mb, inter, uni).forEach { it.release() }
        return u < 30 || i / u > 0.45
    }

    /** Pixels much brighter or darker than their surroundings (text strokes + outlines), dilated. */
    private fun textMask(bgr: Mat): Mat {
        val g = Mat(); Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY)
        val s = 320.0 / g.cols(); Imgproc.resize(g, g, Size(), s, s, Imgproc.INTER_AREA)
        val th = Mat(); Imgproc.morphologyEx(g, th, Imgproc.MORPH_TOPHAT, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0)))
        val bh = Mat(); Imgproc.morphologyEx(g, bh, Imgproc.MORPH_BLACKHAT, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0)))
        Core.max(th, bh, th)
        Imgproc.threshold(th, th, 45.0, 255.0, Imgproc.THRESH_BINARY)
        Imgproc.dilate(th, th, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 3.0)))
        g.release(); bh.release()
        return th
    }

    /** Merges fragments of the same text and drops isolated low-confidence noise. */
    private fun postProcess(list: List<VideoEvent>, step: Long): List<VideoEvent> {
        val out = ArrayList<VideoEvent>()
        for (e in list) {
            val last = out.lastOrNull()
            if (last != null && e.startMs - last.endMs <= step * 3 && Fusion.normDist(last.best().text, e.best().text) < 0.5f) {
                val merged = VideoEvent(last.startMs, e.endMs, (last.candidates + e.candidates).toMutableList(), lexicons)
                val better = if (e.imageConfidence > last.imageConfidence) e else last
                merged.imageJpeg = better.imageJpeg; merged.imageWidth = better.imageWidth; merged.imageHeight = better.imageHeight
                merged.imageConfidence = better.imageConfidence; merged.imageResult = better.imageResult
                out[out.lastIndex] = merged
            } else out += e
        }
        return out.filter { e ->
            val b = e.best()
            val readings = e.candidates.size
            !(readings <= 2 && (b.confidence < 0.85f || b.text.count { it.isLetterOrDigit() } < 4))
        }
    }

    private class Reading(val result: EngineResult, val text: String, val confidence: Float, val image: Mat?)

    private suspend fun read(roi: Mat, scale: Float = opts.upscale): Reading {
        // never enlarge beyond ~4000 px wide: bigger images bring nothing to the OCR and can exhaust the memory
        val safeScale = min(scale, MAX_OCR_WIDTH / roi.cols().coerceAtLeast(1)).coerceAtLeast(min(scale, 1f))
        val enhanced = enhance(roi, safeScale)
        val result = ocr(enhanced)
        val laid = Layout.analyze(result.lines)
        val text = clean(laid.text)
        return Reading(result.copy(lines = laid.lines), text, result.meanConfidence, enhanced)
    }

    private suspend fun accept(r: Reading, roi: Mat, t: Long, step: Long) {
        val cur = current
        if (r.text.isBlank()) {
            roi.release()
            if (cur != null && ++misses >= 2) closeCurrent()
            return
        }
        if (cur != null && Fusion.normDist(cur.best().text, r.text) < 0.4f) {
            misses = 0
            cur.endMs = t + step
            cur.candidates += VideoEvent.Candidate(r.result, r.text, r.confidence, 1)
            if (cur.candidates.size > 24) cur.candidates.remove(cur.candidates.minBy { it.confidence })
            keepImage(cur, r)
            addFrame(roi)
        } else {
            closeCurrent()
            misses = 0
            val ev = VideoEvent(t, t + step, mutableListOf(VideoEvent.Candidate(r.result, r.text, r.confidence, 1)), lexicons)
            keepImage(ev, r)
            current = ev
            addFrame(roi)
        }
    }

    private fun addFrame(roi: Mat) {
        currentFrames += roi
        // keep a bounded, evenly spread subset
        if (currentFrames.size > opts.maxFusedFrames * 2) {
            val keep = currentFrames.filterIndexed { i, _ -> i % 2 == 0 }
            currentFrames.filterIndexed { i, _ -> i % 2 == 1 }.forEach { it.release() }
            currentFrames.clear(); currentFrames += keep
        }
    }

    /** Closes the current event: temporal fusion of its frames gives one more (usually the best) reading. */
    private suspend fun closeCurrent() {
        val ev = current ?: return
        current = null; misses = 0
        if (opts.temporalFusion && currentFrames.size >= 2) {
            val picked = if (currentFrames.size > opts.maxFusedFrames)
                (0 until opts.maxFusedFrames).map { currentFrames[it * currentFrames.size / opts.maxFusedFrames] } else currentFrames
            val fused = fuse(picked)
            // Multi-scale reading of the denoised image: different scales make different
            // (independent) mistakes, which the character vote then removes.
            val weight = (picked.size / 2f).coerceIn(1f, 8f)
            for (scale in listOf(opts.upscale, opts.upscale * 1.5f, opts.upscale * 0.75f)) {
                val r = read(fused, scale.coerceIn(1f, 4f))
                if (r.text.isNotBlank()) {
                    ev.candidates += VideoEvent.Candidate(r.result, r.text, r.confidence, picked.size, weight)
                    keepImage(ev, r, bonus = 0.05f)
                } else r.image?.release()
            }
            fused.release()
        }
        currentFrames.forEach { it.release() }; currentFrames.clear()
        events += ev
    }

    private fun keepImage(ev: VideoEvent, r: Reading, bonus: Float = 0f) {
        val img = r.image ?: return
        if (r.confidence + bonus > ev.imageConfidence) {
            val buf = MatOfByte()
            Imgcodecs.imencode(".jpg", img, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 88))
            ev.imageJpeg = buf.toArray(); buf.release()
            ev.imageWidth = img.cols(); ev.imageHeight = img.rows()
            ev.imageConfidence = r.confidence + bonus; ev.imageResult = r.result
        }
        img.release()
    }

    // ------------------------------------------------------------------ frame preparation
    private fun prepare(frame: Mat): Mat {
        val w = frame.cols(); val h = frame.rows()
        val r = Rect(
            (opts.roi.left * w).roundToInt().coerceIn(0, w - 2), (opts.roi.top * h).roundToInt().coerceIn(0, h - 2),
            0, 0)
        r.width = ((opts.roi.right * w).roundToInt() - r.x).coerceIn(2, w - r.x)
        r.height = ((opts.roi.bottom * h).roundToInt() - r.y).coerceIn(2, h - r.y)
        val roi = Mat(); frame.submat(r).copyTo(roi)
        if (opts.deinterlace && roi.rows() >= 4) {
            // Field blend: kills interlacing combs (old TV), harmless on progressive video
            Imgproc.resize(roi, roi, Size(roi.cols().toDouble(), (roi.rows() / 2).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(roi, roi, Size(roi.cols().toDouble(), (roi.rows() * 2).toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        }
        return roi
    }

    private fun thumbnail(bgr: Mat): Mat {
        val g = Mat(); Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY)
        val s = 320.0 / g.cols()
        Imgproc.resize(g, g, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.GaussianBlur(g, g, Size(3.0, 3.0), 0.0)
        return g
    }

    /** Fraction of thumbnail pixels that clearly changed (robust to noise, sensitive to small text changes). */
    private fun changedFraction(a: Mat, b: Mat): Double {
        if (a.size() != b.size()) return 1.0
        val d = Mat(); Core.absdiff(a, b, d)
        Imgproc.threshold(d, d, 28.0, 255.0, Imgproc.THRESH_BINARY)
        val f = Core.countNonZero(d).toDouble() / (d.rows() * d.cols()); d.release()
        return f
    }

    // ------------------------------------------------------------------ temporal fusion
    /** Aligns every frame on the middle one (sub-pixel translation) and averages them. */
    private fun fuse(frames: List<Mat>, reference: Mat = frames[frames.size / 2]): Mat {
        val ref = reference
        // Align on text strokes only (top-hat/black-hat), never on the (possibly moving) background
        val refG = strokes(ref)
        val window = Mat(); Imgproc.createHanningWindow(window, refG.size(), CvType.CV_32F)
        val acc = Mat.zeros(ref.size(), CvType.CV_32FC3)
        val maxShift = max(3.0, ref.cols() * 0.015)
        var n = 0
        for (f in frames) {
            val ff = Mat(); f.convertTo(ff, CvType.CV_32FC3)
            if (f !== ref) {
                val g = strokes(f)
                val resp = DoubleArray(1)
                val shift = Imgproc.phaseCorrelate(refG, g, window, resp)
                g.release()
                if (abs(shift.x) > maxShift || abs(shift.y) > maxShift) {
                    // inconsistent: the text moved (scrolling) or the content changed → skip this frame
                    ff.release(); continue
                }
                if (resp[0] > 0.05 && (abs(shift.x) > 0.1 || abs(shift.y) > 0.1)) {
                    val m = Mat(2, 3, CvType.CV_64F)
                    m.put(0, 0, 1.0, 0.0, -shift.x, 0.0, 1.0, -shift.y)
                    Imgproc.warpAffine(ff, ff, m, ff.size(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
                    m.release()
                }
            }
            Core.add(acc, ff, acc); ff.release(); n++
        }
        val k = 1.0 / max(1, n)
        Core.multiply(acc, org.opencv.core.Scalar(k, k, k), acc)
        val out = Mat(); acc.convertTo(out, CvType.CV_8UC3)
        acc.release(); refG.release(); window.release()
        return out
    }

    /** Float image of thin bright/dark structures (text strokes), background removed. */
    private fun strokes(bgr: Mat): Mat {
        val g = Mat(); Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY)
        val k = (bgr.cols() / 50.0).coerceIn(7.0, 31.0)
        val se = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(k, k))
        val th = Mat(); Imgproc.morphologyEx(g, th, Imgproc.MORPH_TOPHAT, se)
        val bh = Mat(); Imgproc.morphologyEx(g, bh, Imgproc.MORPH_BLACKHAT, se)
        Core.max(th, bh, th); bh.release(); g.release()
        th.convertTo(th, CvType.CV_32F)
        Imgproc.GaussianBlur(th, th, Size(3.0, 3.0), 0.0)
        return th
    }

    private fun enhance(src: Mat, scale: Float): Mat {
        val m = Mat()
        val f = scale.toDouble()
        if (f > 1.01) Imgproc.resize(src, m, Size(), f, f, Imgproc.INTER_CUBIC) else src.copyTo(m)
        // Light-on-dark text (terminals, credits on black): detectors prefer dark text on light background
        val invert = when (opts.invert) { 1 -> false; 2 -> true; else -> isMostlyDark(m) }
        if (opts.enhance) {
            val lab = Mat(); Imgproc.cvtColor(m, lab, Imgproc.COLOR_BGR2Lab)
            val ch = ArrayList<Mat>(); Core.split(lab, ch)
            Imgproc.createCLAHE(2.5, Size(8.0, 8.0)).apply(ch[0], ch[0])
            Core.merge(ch, lab); Imgproc.cvtColor(lab, m, Imgproc.COLOR_Lab2BGR)
            lab.release(); ch.forEach { it.release() }
            val blur = Mat(); Imgproc.GaussianBlur(m, blur, Size(0.0, 0.0), 1.2 * max(1.0, f / 2))
            Core.addWeighted(m, 1.7, blur, -0.7, 0.0, m); blur.release()
        }
        if (invert) Core.bitwise_not(m, m)
        return m
    }

    private fun isMostlyDark(bgr: Mat): Boolean {
        val g = Mat(); Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY)
        val mean = Core.mean(g).`val`[0]; g.release()
        return mean < 70
    }

    private fun clean(t: String): String = t.lines().map { it.trim() }
        // single stray characters are almost always noise on bad video
        .filter { l -> l.count { it.isLetterOrDigit() } >= 2 }
        .joinToString("\n").trim()

    companion object {
        private const val MAX_OCR_WIDTH = 4000f
        fun fmt(ms: Long): String = "%d:%02d:%02d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60)
    }
}
