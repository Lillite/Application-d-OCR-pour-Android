package com.omniocr.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.graphics.Bitmap
import com.omniocr.data.Accelerator
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.FloatBuffer
import java.util.EnumSet
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PaddleConfig(
    val det: File,
    val rec: File,
    val cls: File?,
    val accelerator: Accelerator,
    val threads: Int,
    val limitSide: Int = 1600,
    val boxThresh: Float = 0.5f,
    val binThresh: Float = 0.3f,
    val unclipRatio: Float = 1.6f,
)

/**
 * PaddleOCR PP-OCRv5 pipeline (DB text detection → text-line orientation → CRNN/SVTR + CTC recognition),
 * re-implemented natively in Kotlin on top of ONNX Runtime + OpenCV.
 * Mirrors the reference implementation from PaddleOCR / RapidOCR.
 */
class PaddleEngine(val config: PaddleConfig) : AutoCloseable {

    private val env = OrtEnvironment.getEnvironment()
    private val det: OrtSession
    private val rec: OrtSession
    private val cls: OrtSession?
    private val charset: List<String>

    init {
        det = env.createSession(config.det.absolutePath, options())
        rec = env.createSession(config.rec.absolutePath, options())
        cls = config.cls?.let { env.createSession(it.absolutePath, options()) }
        // Read the dictionary ourselves (see OnnxMeta for why), fall back to ORT's metadata
        val meta = runCatching { OnnxMeta.read(config.rec)["character"] }.getOrNull()
            ?: rec.metadata.customMetadata["character"]
            ?: throw IllegalStateException("Dictionnaire absent du modèle de reconnaissance")
        val dict = meta.split("\n").let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
        charset = listOf("") + dict + listOf(" ")
    }

    private fun options() = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(config.threads.coerceIn(1, 8))
        when (config.accelerator) {
            Accelerator.NNAPI -> runCatching { addNnapi(EnumSet.of(NNAPIFlags.USE_FP16)) }
            Accelerator.XNNPACK -> runCatching { addXnnpack(mapOf("intra_op_num_threads" to config.threads.toString())) }
            Accelerator.CPU -> Unit
        }
    }

    private class Pass(val boxes: List<List<Point>>, val texts: List<Pair<String, Float>>, val suggestedRotation: Int) {
        fun lines() = boxes.zip(texts).mapNotNull { (b, t) ->
            if (t.first.isBlank() || t.second < 0.5f) null
            else OcrLine(t.first.trim(), t.second, Quad(b.flatMap { listOf(it.x.toFloat(), it.y.toFloat()) }), source = "paddle")
        }
        fun confidence(): Float {
            val l = lines(); val n = l.sumOf { it.text.length }.coerceAtLeast(1)
            return l.sumOf { (it.confidence * it.text.length).toDouble() }.toFloat() / n
        }
    }

    fun recognize(bitmap: Bitmap): EngineResult {
        val t0 = System.currentTimeMillis()
        val src = Mat(); Utils.bitmapToMat(bitmap, src)
        // Paddle models are trained on BGR images
        Imgproc.cvtColor(src, src, Imgproc.COLOR_RGBA2BGR)
        var pass = runPass(src)
        var rotation = 0
        // Whole page rotated (photo taken sideways / upside-down): rotate and run again so that
        // geometry and reading order are right; keep it only if recognition is at least as good.
        if (pass.suggestedRotation != 0) {
            val rotated = Mat()
            Core.rotate(src, rotated, when (pass.suggestedRotation) {
                90 -> Core.ROTATE_90_CLOCKWISE; 180 -> Core.ROTATE_180; else -> Core.ROTATE_90_COUNTERCLOCKWISE
            })
            val second = runPass(rotated)
            if (second.confidence() >= pass.confidence() - 0.02f && second.lines().size >= pass.lines().size * 0.7) {
                rotation = pass.suggestedRotation
                pass = second
            }
            rotated.release()
        }
        src.release()
        return EngineResult(pass.lines(), "PaddleOCR PP-OCRv5", System.currentTimeMillis() - t0, rotation = rotation)
    }

    private fun runPass(src: Mat): Pass {
        val boxes = detect(src)
        val crops = boxes.map { cropQuad(src, it) }
        val flipped = if (cls != null) classifyAndRotate(crops.map { it.first }) else BooleanArray(crops.size)
        val texts = recognizeBatch(crops.map { it.first })
        crops.forEach { it.first.release() }
        // Orientation vote, weighted by recognised length
        var suggestion = 0
        if (cls != null && boxes.size >= 3) {
            val votes = HashMap<Int, Int>()
            crops.forEachIndexed { i, (_, vertical) ->
                val rot = when {
                    !vertical && !flipped[i] -> 0
                    !vertical -> 180
                    flipped[i] -> 90
                    else -> 270
                }
                if (texts[i].second > 0.6f) votes.merge(rot, texts[i].first.length, Int::plus)
            }
            val total = votes.values.sum().coerceAtLeast(1)
            val (best, w) = votes.maxByOrNull { it.value }?.toPair() ?: (0 to 0)
            if (best != 0 && w > total * 0.7) suggestion = best
        }
        return Pass(boxes, texts, suggestion)
    }

    // ------------------------------------------------------------------ detection (DBNet)
    private fun detect(src: Mat): List<List<Point>> {
        val h = src.rows(); val w = src.cols()
        val ratio = min(1.0, config.limitSide.toDouble() / max(h, w))
        val nh = max(32, ((h * ratio) / 32).roundToInt() * 32)
        val nw = max(32, ((w * ratio) / 32).roundToInt() * 32)
        val resized = Mat(); Imgproc.resize(src, resized, Size(nw.toDouble(), nh.toDouble()))
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f); val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val input = toChw(resized, mean, std); resized.release()
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, nh.toLong(), nw.toLong()))
        val prob: FloatArray
        det.run(mapOf(det.inputNames.first() to tensor)).use { out ->
            val t = out[0] as OnnxTensor
            prob = FloatArray(t.floatBuffer.remaining()).also { t.floatBuffer.get(it) }
        }
        tensor.close()

        val probMat = Mat(nh, nw, CvType.CV_32F); probMat.put(0, 0, prob)
        val mask = Mat(); Imgproc.threshold(probMat, mask, config.binThresh.toDouble(), 255.0, Imgproc.THRESH_BINARY)
        mask.convertTo(mask, CvType.CV_8U)
        // small dilation helps joining characters of the same word (PaddleOCR use_dilation)
        Imgproc.dilate(mask, mask, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0, 2.0)))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        mask.release()
        val sx = w.toDouble() / nw; val sy = h.toDouble() / nh
        val result = ArrayList<List<Point>>()
        for (c in contours.take(3000)) {
            val c2 = MatOfPoint2f(*c.toArray())
            val rect = Imgproc.minAreaRect(c2)
            if (min(rect.size.width, rect.size.height) < 3) continue
            val score = boxScore(probMat, c)
            if (score < config.boxThresh) continue
            // Unclip (Vatti offset approximation for a rectangle): d = A * r / L
            val area = rect.size.width * rect.size.height
            val peri = 2 * (rect.size.width + rect.size.height)
            val d = area * config.unclipRatio / peri
            val ex = RotatedRect(rect.center, Size(rect.size.width + 2 * d, rect.size.height + 2 * d), rect.angle)
            if (min(ex.size.width, ex.size.height) < 5) continue
            val pts = Array(4) { Point() }; ex.points(pts)
            val ordered = orderClockwise(pts.toList()).map {
                Point((it.x * sx).coerceIn(0.0, w - 1.0), (it.y * sy).coerceIn(0.0, h - 1.0))
            }
            result += ordered
        }
        probMat.release()
        return sortReadingOrder(result)
    }

    private fun boxScore(prob: Mat, contour: MatOfPoint): Double {
        val r = Imgproc.boundingRect(contour)
        val roi = prob.submat(r)
        val mask = Mat.zeros(r.height, r.width, CvType.CV_8U)
        val shifted = MatOfPoint(*contour.toArray().map { Point(it.x - r.x, it.y - r.y) }.toTypedArray())
        Imgproc.fillPoly(mask, listOf(shifted), Scalar(1.0))
        val s = Core.mean(roi, mask).`val`[0]
        mask.release()
        return s
    }

    private fun orderClockwise(pts: List<Point>): List<Point> {
        val byX = pts.sortedBy { it.x }
        val left = byX.take(2).sortedBy { it.y }; val right = byX.takeLast(2).sortedBy { it.y }
        return listOf(left[0], right[0], right[1], left[1])
    }

    private fun sortReadingOrder(boxes: List<List<Point>>): List<List<Point>> {
        val sorted = boxes.sortedWith(compareBy({ it[0].y }, { it[0].x })).toMutableList()
        // Lines whose top differs by < 10px are considered on the same row → order by x
        for (i in 0 until sorted.size - 1) {
            for (j in i downTo 0) {
                if (j + 1 >= sorted.size) break
                if (kotlin.math.abs(sorted[j + 1][0].y - sorted[j][0].y) < 10 && sorted[j + 1][0].x < sorted[j][0].x) {
                    val t = sorted[j]; sorted[j] = sorted[j + 1]; sorted[j + 1] = t
                } else break
            }
        }
        return sorted
    }

    // ------------------------------------------------------------------ crop
    private fun cropQuad(src: Mat, q: List<Point>): Pair<Mat, Boolean> {
        fun d(a: Point, b: Point) = sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))
        val w = max(d(q[0], q[1]), d(q[2], q[3])).roundToInt().coerceAtLeast(1)
        val h = max(d(q[0], q[3]), d(q[1], q[2])).roundToInt().coerceAtLeast(1)
        val m = Imgproc.getPerspectiveTransform(
            MatOfPoint2f(*q.toTypedArray()),
            MatOfPoint2f(Point(0.0, 0.0), Point(w.toDouble(), 0.0), Point(w.toDouble(), h.toDouble()), Point(0.0, h.toDouble())))
        val out = Mat()
        Imgproc.warpPerspective(src, out, m, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        m.release()
        // vertical text line → rotate to horizontal
        val vertical = h.toDouble() / w >= 1.5
        if (vertical) Core.rotate(out, out, Core.ROTATE_90_COUNTERCLOCKWISE)
        return out to vertical
    }

    // ------------------------------------------------------------------ orientation (0° / 180°)
    private fun classifyAndRotate(crops: List<Mat>): BooleanArray {
        val flipped = BooleanArray(crops.size)
        val s = cls ?: return flipped
        val inShape = s.inputInfo.values.first().info as ai.onnxruntime.TensorInfo
        val ch = 80; val cw = 160
        val fh = if (inShape.shape.size == 4 && inShape.shape[2] > 0) inShape.shape[2].toInt() else ch
        val fw = if (inShape.shape.size == 4 && inShape.shape[3] > 0) inShape.shape[3].toInt() else cw
        for (batch in crops.indices.chunked(16)) {
            val data = FloatArray(batch.size * 3 * fh * fw)
            batch.forEachIndexed { bi, idx -> fillNormalized(crops[idx], fh, fw, data, bi * 3 * fh * fw, padTo = fw) }
            val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(batch.size.toLong(), 3, fh.toLong(), fw.toLong()))
            s.run(mapOf(s.inputNames.first() to t)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val probs = (out[0] as OnnxTensor).value as Array<FloatArray>
                batch.forEachIndexed { bi, idx ->
                    if (probs[bi].size >= 2 && probs[bi][1] > probs[bi][0] && probs[bi][1] > 0.9f) {
                        Core.rotate(crops[idx], crops[idx], Core.ROTATE_180); flipped[idx] = true
                    }
                }
            }
            t.close()
        }
        return flipped
    }

    // ------------------------------------------------------------------ recognition (SVTR + CTC)
    private fun recognizeBatch(crops: List<Mat>): List<Pair<String, Float>> {
        val results = Array(crops.size) { "" to 0f }
        val recH = 48
        // Sort by aspect ratio so that batches have similar widths (less padding = faster + more accurate)
        val order = crops.indices.sortedBy { crops[it].cols().toDouble() / crops[it].rows() }
        for (batch in order.chunked(8)) {
            val maxRatio = batch.maxOf { crops[it].cols().toDouble() / crops[it].rows() }
            val width = max(320, ceil(recH * maxRatio).toInt()).coerceAtMost(3200)
            val data = FloatArray(batch.size * 3 * recH * width)
            batch.forEachIndexed { bi, idx -> fillNormalized(crops[idx], recH, null, data, bi * 3 * recH * width, padTo = width) }
            val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(batch.size.toLong(), 3, recH.toLong(), width.toLong()))
            rec.run(mapOf(rec.inputNames.first() to t)).use { out ->
                val ot = out[0] as OnnxTensor
                val shape = ot.info.shape // [N, T, C]
                val steps = shape[1].toInt(); val classes = shape[2].toInt()
                val buf = ot.floatBuffer
                val arr = FloatArray(buf.remaining()); buf.get(arr)
                batch.forEachIndexed { bi, idx -> results[idx] = ctcDecode(arr, bi * steps * classes, steps, classes) }
            }
            t.close()
        }
        return results.toList()
    }

    private fun ctcDecode(a: FloatArray, offset: Int, steps: Int, classes: Int): Pair<String, Float> {
        val sb = StringBuilder(); var last = 0; var confSum = 0f; var n = 0
        for (s in 0 until steps) {
            val base = offset + s * classes
            var best = 0; var bp = a[base]
            for (c in 1 until classes) { val v = a[base + c]; if (v > bp) { bp = v; best = c } }
            if (best != 0 && best != last && best < charset.size) { sb.append(charset[best]); confSum += bp; n++ }
            last = best
        }
        return sb.toString() to (if (n == 0) 0f else confSum / n)
    }

    /** Resize to height [h] (keeping ratio unless [fixedW]) and write normalised CHW floats (BGR, (x/255-0.5)/0.5), zero padded. */
    private fun fillNormalized(img: Mat, h: Int, fixedW: Int?, dst: FloatArray, offset: Int, padTo: Int) {
        val ratio = img.cols().toDouble() / img.rows()
        val w = ceil(h * ratio).toInt().coerceIn(1, fixedW ?: padTo)
        val r = Mat(); Imgproc.resize(img, r, Size(w.toDouble(), h.toDouble()))
        val bytes = ByteArray(w * h * 3); r.get(0, 0, bytes); r.release()
        val plane = h * padTo
        for (y in 0 until h) for (x in 0 until w) {
            val si = (y * w + x) * 3; val di = y * padTo + x
            for (c in 0 until 3) dst[offset + c * plane + di] = ((bytes[si + c].toInt() and 0xFF) / 255f - 0.5f) / 0.5f
        }
    }

    private fun toChw(img: Mat, mean: FloatArray, std: FloatArray): FloatArray {
        val h = img.rows(); val w = img.cols()
        val bytes = ByteArray(w * h * 3); img.get(0, 0, bytes)
        val out = FloatArray(3 * h * w); val plane = h * w
        for (i in 0 until plane) for (c in 0 until 3) {
            out[c * plane + i] = ((bytes[i * 3 + c].toInt() and 0xFF) / 255f - mean[c]) / std[c]
        }
        return out
    }

    override fun close() {
        det.close(); rec.close(); cls?.close()
    }
}
