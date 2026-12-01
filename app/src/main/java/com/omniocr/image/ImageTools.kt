package com.omniocr.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PreprocessOptions(
    val deskew: Boolean = true,
    val enhance: Boolean = true,
    val denoise: Boolean = false,
    val binarize: Boolean = false,
    val upscaleSmall: Boolean = true,
    val grayscale: Boolean = false,
    val sharpen: Boolean = false,
    val autoCrop: Boolean = false,
    val rotation: Int = 0,
)

object ImageTools {

    const val MAX_SIDE = 4096

    // ------------------------------------------------------------------ loading
    fun loadBitmap(context: Context, uri: Uri, maxSide: Int = MAX_SIDE): Bitmap {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalArgumentException("Image illisible")
        val orientation = runCatching {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        }
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        return limit(bmp, maxSide)
    }

    fun limit(bmp: Bitmap, maxSide: Int): Bitmap {
        val s = max(bmp.width, bmp.height)
        if (s <= maxSide) return bmp
        val r = maxSide.toFloat() / s
        return Bitmap.createScaledBitmap(bmp, (bmp.width * r).roundToInt(), (bmp.height * r).roundToInt(), true)
    }

    fun rotate(bmp: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return bmp
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /** Renders all pages of a PDF at ~300 DPI (bounded by [maxSide]). */
    fun renderPdf(context: Context, uri: Uri, maxSide: Int = 3508, onPage: (Int, Int, Bitmap) -> Unit) {
        val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("PDF illisible")
        pfd.use {
            PdfRenderer(it).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    renderer.openPage(i).use { page ->
                        val scale = min(300f / 72f, maxSide.toFloat() / max(page.width, page.height))
                        val w = (page.width * scale).roundToInt(); val h = (page.height * scale).roundToInt()
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        onPage(i, renderer.pageCount, bmp)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ pre-processing
    fun preprocess(src: Bitmap, o: PreprocessOptions): Bitmap {
        var bmp = rotate(src, o.rotation)
        if (o.autoCrop) detectDocumentQuad(bmp)?.let { bmp = warpQuad(bmp, it) }
        val mat = Mat(); Utils.bitmapToMat(bmp, mat)
        Imgproc.cvtColor(mat, mat, Imgproc.COLOR_RGBA2RGB)

        if (o.upscaleSmall && max(mat.cols(), mat.rows()) < 1400) {
            val f = 1400.0 / max(mat.cols(), mat.rows())
            Imgproc.resize(mat, mat, Size(), f, f, Imgproc.INTER_CUBIC)
        }
        if (o.deskew) {
            val angle = estimateSkew(mat)
            if (abs(angle) in 0.3..20.0) rotateMat(mat, angle)
        }
        if (o.denoise) {
            val out = Mat(); Imgproc.bilateralFilter(mat, out, 7, 40.0, 40.0); out.copyTo(mat); out.release()
        }
        if (o.enhance) clahe(mat)
        if (o.sharpen) {
            val blur = Mat(); Imgproc.GaussianBlur(mat, blur, Size(0.0, 0.0), 2.0)
            Core.addWeighted(mat, 1.6, blur, -0.6, 0.0, mat); blur.release()
        }
        if (o.grayscale || o.binarize) {
            val gray = Mat(); Imgproc.cvtColor(mat, gray, Imgproc.COLOR_RGB2GRAY)
            if (o.binarize) {
                // Shading-robust binarisation: background normalisation then adaptive threshold
                val bg = Mat(); Imgproc.morphologyEx(gray, bg, Imgproc.MORPH_CLOSE,
                    Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(31.0, 31.0)))
                Core.divide(gray, bg, gray, 255.0); bg.release()
                Imgproc.adaptiveThreshold(gray, gray, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY, 31, 10.0)
            }
            Imgproc.cvtColor(gray, mat, Imgproc.COLOR_GRAY2RGB); gray.release()
        }
        val out = Bitmap.createBitmap(mat.cols(), mat.rows(), Bitmap.Config.ARGB_8888)
        Imgproc.cvtColor(mat, mat, Imgproc.COLOR_RGB2RGBA)
        Utils.matToBitmap(mat, out); mat.release()
        return out
    }

    private fun clahe(rgb: Mat) {
        val lab = Mat(); Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
        val ch = ArrayList<Mat>(); Core.split(lab, ch)
        Imgproc.createCLAHE(2.0, Size(8.0, 8.0)).apply(ch[0], ch[0])
        Core.merge(ch, lab); Imgproc.cvtColor(lab, rgb, Imgproc.COLOR_Lab2RGB)
        lab.release(); ch.forEach { it.release() }
    }

    /** Estimates document skew (degrees) from the dominant orientation of text lines. */
    fun estimateSkew(rgb: Mat): Double {
        val gray = Mat(); Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)
        val scale = 1000.0 / max(gray.cols(), gray.rows())
        if (scale < 1) Imgproc.resize(gray, gray, Size(), scale, scale, Imgproc.INTER_AREA)
        Imgproc.threshold(gray, gray, 0.0, 255.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)
        // Merge characters of a line horizontally
        Imgproc.morphologyEx(gray, gray, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(25.0, 3.0)))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(gray, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        gray.release()
        val angles = ArrayList<Pair<Double, Double>>()
        for (c in contours) {
            val r = Imgproc.minAreaRect(MatOfPoint2f(*c.toArray()))
            var w = r.size.width; var h = r.size.height; var a = r.angle
            if (w < h) { val t = w; w = h; h = t; a -= 90.0 }
            while (a < -45) a += 90.0
            while (a > 45) a -= 90.0
            if (w > 40 && w > h * 4) angles += a to w
        }
        if (angles.size < 3) return 0.0
        // Weighted median
        val sorted = angles.sortedBy { it.first }
        val total = sorted.sumOf { it.second }
        var acc = 0.0
        for ((a, w) in sorted) { acc += w; if (acc >= total / 2) return a }
        return 0.0
    }

    private fun rotateMat(mat: Mat, angle: Double) {
        val center = Point(mat.cols() / 2.0, mat.rows() / 2.0)
        val rot = Imgproc.getRotationMatrix2D(center, angle, 1.0)
        val rad = Math.toRadians(angle)
        val nw = (abs(mat.rows() * Math.sin(rad)) + abs(mat.cols() * Math.cos(rad))).roundToInt()
        val nh = (abs(mat.rows() * Math.cos(rad)) + abs(mat.cols() * Math.sin(rad))).roundToInt()
        rot.put(0, 2, rot.get(0, 2)[0] + (nw - mat.cols()) / 2.0)
        rot.put(1, 2, rot.get(1, 2)[0] + (nh - mat.rows()) / 2.0)
        val out = Mat()
        Imgproc.warpAffine(mat, out, rot, Size(nw.toDouble(), nh.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        out.copyTo(mat); out.release()
    }

    // ------------------------------------------------------------------ document detection
    /** Finds the biggest 4-sided contour (sheet of paper, receipt, screen…). Returns 4 points TL,TR,BR,BL. */
    fun detectDocumentQuad(bmp: Bitmap): List<Point>? {
        val src = Mat(); Utils.bitmapToMat(bmp, src)
        val scale = 800.0 / max(src.cols(), src.rows())
        val small = Mat(); Imgproc.resize(src, small, Size(), scale, scale, Imgproc.INTER_AREA); src.release()
        val gray = Mat(); Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY); small.release()
        Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
        val edges = Mat(); Imgproc.Canny(gray, edges, 50.0, 150.0)
        Imgproc.dilate(edges, edges, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(edges, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val imgArea = gray.rows() * gray.cols().toDouble()
        gray.release(); edges.release()
        var best: List<Point>? = null; var bestArea = 0.0
        for (c in contours) {
            val c2 = MatOfPoint2f(*c.toArray())
            val peri = Imgproc.arcLength(c2, true)
            val approx = MatOfPoint2f(); Imgproc.approxPolyDP(c2, approx, 0.02 * peri, true)
            val area = abs(Imgproc.contourArea(approx))
            if (approx.total() == 4L && area > imgArea * 0.2 && area > bestArea &&
                Imgproc.isContourConvex(MatOfPoint(*approx.toArray()))) {
                bestArea = area; best = approx.toArray().map { Point(it.x / scale, it.y / scale) }
            }
        }
        return best?.let { orderPoints(it) }
    }

    fun orderPoints(pts: List<Point>): List<Point> {
        val tl = pts.minBy { it.x + it.y }; val br = pts.maxBy { it.x + it.y }
        val tr = pts.minBy { it.y - it.x }; val bl = pts.maxBy { it.y - it.x }
        return listOf(tl, tr, br, bl)
    }

    fun warpQuad(bmp: Bitmap, q: List<Point>): Bitmap {
        val (tl, tr, br, bl) = q
        fun d(a: Point, b: Point) = Math.hypot(a.x - b.x, a.y - b.y)
        val w = max(d(tl, tr), d(bl, br)).roundToInt().coerceAtLeast(10)
        val h = max(d(tl, bl), d(tr, br)).roundToInt().coerceAtLeast(10)
        val src = Mat(); Utils.bitmapToMat(bmp, src)
        val m = Imgproc.getPerspectiveTransform(
            MatOfPoint2f(tl, tr, br, bl),
            MatOfPoint2f(Point(0.0, 0.0), Point(w - 1.0, 0.0), Point(w - 1.0, h - 1.0), Point(0.0, h - 1.0)))
        val out = Mat(); Imgproc.warpPerspective(src, out, m, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_CUBIC)
        val res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); Utils.matToBitmap(out, res)
        src.release(); out.release(); m.release()
        return res
    }

    /** Variance of Laplacian: low values (< ~60) = blurry photo. */
    fun sharpness(bmp: Bitmap): Double {
        val src = Mat(); Utils.bitmapToMat(limit(bmp, 1000), src)
        Imgproc.cvtColor(src, src, Imgproc.COLOR_RGBA2GRAY)
        val lap = Mat(); Imgproc.Laplacian(src, lap, CvType.CV_64F)
        val mean = MatOfDouble(); val std = MatOfDouble(); Core.meanStdDev(lap, mean, std)
        val v = std.get(0, 0)[0]; src.release(); lap.release()
        return v * v
    }

    @Suppress("unused")
    private fun denoiseStrong(mat: Mat) = Photo.fastNlMeansDenoisingColored(mat, mat, 5f, 5f, 7, 21)
}
