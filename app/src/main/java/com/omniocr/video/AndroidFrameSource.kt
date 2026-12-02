package com.omniocr.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.omniocr.CrashLog
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Sequential hardware decoding (MediaCodec): every frame is decoded once, in order, and only the
 * requested ones are converted to BGR. Much faster than seeking with MediaMetadataRetriever.
 * Requests must come with increasing timestamps (which is how VideoOcrCore reads).
 */
class MediaCodecFrameSource(context: Context, uri: Uri) : FrameSource, AutoCloseable {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val rotation: Int
    override val durationMs: Long
    private var inputDone = false
    private var outputDone = false
    private val info = MediaCodec.BufferInfo()

    init {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
        rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
    }

    override fun frameAt(ms: Long): Mat? {
        val targetUs = ms * 1000 - 20_000
        while (!outputDone) {
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx < 0) continue
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            if (info.size > 0 && info.presentationTimeUs >= targetUs) {
                val mat = codec.getOutputImage(outIdx)?.let { toBgr(it) }
                codec.releaseOutputBuffer(outIdx, false)
                if (mat != null) return mat
            } else codec.releaseOutputBuffer(outIdx, false)
        }
        return null
    }

    private fun toBgr(img: Image): Mat {
        if (img.format != ImageFormat.YUV_420_888 || img.planes[0].pixelStride != 1) {
            val f = img.format; img.close()
            throw IllegalStateException("Format d'image non pris en charge ($f, vidéo 10 bits ?)")
        }
        val crop = img.cropRect
        val w = crop.width() and 1.inv(); val h = crop.height() and 1.inv()
        val i420 = ByteArray(w * h * 3 / 2)
        var off = 0
        for ((p, plane) in img.planes.withIndex()) {
            val sub = if (p == 0) 1 else 2
            val pw = w / sub; val ph = h / sub
            val buf = plane.buffer; val rs = plane.rowStride; val ps = plane.pixelStride
            val x0 = crop.left / sub; val y0 = crop.top / sub
            val row = ByteArray(rs)
            for (y in 0 until ph) {
                val start = (y + y0) * rs + x0 * ps
                buf.position(start)
                val len = minOf(rs, buf.remaining()).coerceAtMost((pw - 1) * ps + 1)
                buf.get(row, 0, len)
                if (ps == 1) { System.arraycopy(row, 0, i420, off, pw); off += pw }
                else for (x in 0 until pw) i420[off++] = row[x * ps]
            }
        }
        img.close()
        val yuv = Mat(h * 3 / 2, w, CvType.CV_8UC1); yuv.put(0, 0, i420)
        val bgr = Mat(); Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_I420); yuv.release()
        val code = when (rotation) {
            90 -> Core.ROTATE_90_CLOCKWISE; 180 -> Core.ROTATE_180; 270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return bgr
        }
        // never in place: a 90° rotation of a non-square image cannot be done in its own buffer
        val out = Mat(); Core.rotate(bgr, out, code); bgr.release()
        return out
    }

    override fun close() {
        runCatching { codec.stop() }; runCatching { codec.release() }; extractor.release()
    }
}

/** Fallback (exotic codecs): seek every frame with MediaMetadataRetriever. */
class RetrieverFrameSource(context: Context, uri: Uri) : FrameSource, AutoCloseable {
    private val mmr = MediaMetadataRetriever().apply { setDataSource(context, uri) }
    override val durationMs: Long = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0

    override fun frameAt(ms: Long): Mat? {
        val bmp = mmr.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
        return bitmapToBgr(bmp).also { bmp.recycle() }.limitWidth()
    }

    override fun close() = mmr.release()

    companion object {
        fun bitmapToBgr(bmp: Bitmap): Mat {
            val b = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
            val m = Mat(); Utils.bitmapToMat(b, m); Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2BGR)
            if (b !== bmp) b.recycle()
            return m
        }

        /** Single preview frame (for the setup screen). */
        private fun <T> withRetriever(context: Context, uri: Uri, block: (MediaMetadataRetriever) -> T): T? {
            val m = MediaMetadataRetriever()
            return try { m.setDataSource(context, uri); block(m) } catch (e: Throwable) { null } finally { runCatching { m.release() } }
        }

        fun preview(context: Context, uri: Uri, ms: Long): Bitmap? =
            withRetriever(context, uri) { it.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }

        fun durationMs(context: Context, uri: Uri): Long =
            withRetriever(context, uri) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } ?: 0L
    }
}

/** Shrinks frames wider than Full HD (4K sources would otherwise exhaust the memory). */
internal fun Mat.limitWidth(maxWidth: Int = FfmpegFrameSource.MAX_WIDTH): Mat {
    if (cols() <= maxWidth) return this
    val out = Mat()
    Imgproc.resize(this, out, Size(maxWidth.toDouble(), (rows().toLong() * maxWidth / cols()).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
    release()
    return out
}

/**
 * Tries, in order: FFmpeg (every format, incl. old AVI and 10-bit MKV), hardware MediaCodec,
 * then MediaMetadataRetriever. A decoder that fails is dropped and the next one takes over.
 */
class SafeFrameSource(private val context: Context, private val uri: Uri) : FrameSource, AutoCloseable {
    private val sources = ArrayList<() -> FrameSource>().apply {
        add { FfmpegFrameSource(context, uri) }
        add { MediaCodecFrameSource(context, uri) }
        add { RetrieverFrameSource(context, uri) }
    }
    private var current: FrameSource? = null
    /** Name of the decoder in use (for error reports). */
    var decoderName: String = "aucun"; private set

    private fun next(): FrameSource? {
        (current as? AutoCloseable)?.let { runCatching { it.close() } }
        current = null
        while (sources.isNotEmpty()) {
            val make = sources.removeAt(0)
            val s = try { make() } catch (t: Throwable) { CrashLog.note("Décodeur indisponible : $t"); null }
            if (s != null) { current = s; decoderName = s.javaClass.simpleName; CrashLog.note("Décodeur : $decoderName"); return s }
        }
        return null
    }

    init { next() }

    override val durationMs: Long = current?.durationMs?.takeIf { it > 0 } ?: VideoProbe.durationMs(context, uri)

    override fun frameAt(ms: Long): Mat? {
        while (true) {
            val s = current ?: return null
            try {
                val m = s.frameAt(ms)?.limitWidth()
                // A decoder that gives nothing long before the end is broken: try the next one
                if (m != null || durationMs <= 0 || ms >= durationMs - 1000 || sources.isEmpty()) return m
                CrashLog.note("$decoderName ne donne aucune image à ${ms} ms")
            } catch (t: Throwable) {
                CrashLog.note("$decoderName a échoué à ${ms} ms : $t")
            }
            next()
        }
    }

    override fun close() {
        (current as? AutoCloseable)?.let { runCatching { it.close() } }
        current = null
    }
}

/** Duration and preview frame for the setup screen: Android first (fast), FFmpeg if Android can't read the file. */
object VideoProbe {
    fun durationMs(context: Context, uri: Uri): Long =
        RetrieverFrameSource.durationMs(context, uri).takeIf { it > 0 } ?: FfmpegFrameSource.durationMs(context, uri)

    fun preview(context: Context, uri: Uri, ms: Long): Bitmap? =
        RetrieverFrameSource.preview(context, uri, ms) ?: FfmpegFrameSource.preview(context, uri, ms)
}
