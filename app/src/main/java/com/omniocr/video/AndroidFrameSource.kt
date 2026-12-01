package com.omniocr.video

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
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
        when (rotation) {
            90 -> Core.rotate(bgr, bgr, Core.ROTATE_90_CLOCKWISE)
            180 -> Core.rotate(bgr, bgr, Core.ROTATE_180)
            270 -> Core.rotate(bgr, bgr, Core.ROTATE_90_COUNTERCLOCKWISE)
        }
        return bgr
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
        return bitmapToBgr(bmp).also { bmp.recycle() }
    }

    override fun close() = mmr.release()

    companion object {
        fun bitmapToBgr(bmp: Bitmap): Mat {
            val b = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
            val m = Mat(); Utils.bitmapToMat(b, m); Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2BGR)
            return m
        }

        /** Single preview frame (for the setup screen). */
        private fun <T> withRetriever(context: Context, uri: Uri, block: (MediaMetadataRetriever) -> T): T? {
            val m = MediaMetadataRetriever()
            return try { m.setDataSource(context, uri); block(m) } catch (e: Exception) { null } finally { runCatching { m.release() } }
        }

        fun preview(context: Context, uri: Uri, ms: Long): Bitmap? =
            withRetriever(context, uri) { it.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }

        fun durationMs(context: Context, uri: Uri): Long =
            withRetriever(context, uri) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } ?: 0L
    }
}

/** Hardware sequential decoding, silently switching to MediaMetadataRetriever if anything goes wrong. */
class SafeFrameSource(private val context: Context, private val uri: Uri) : FrameSource, AutoCloseable {
    private var primary: FrameSource? = runCatching { MediaCodecFrameSource(context, uri) }.getOrNull()
    private var fallback: RetrieverFrameSource? = null
    override val durationMs: Long = primary?.durationMs?.takeIf { it > 0 } ?: RetrieverFrameSource.durationMs(context, uri)

    override fun frameAt(ms: Long): Mat? {
        primary?.let { p ->
            try {
                val m = p.frameAt(ms)
                if (m != null || ms < durationMs - 1000) return m
            } catch (e: Exception) {
                (p as? AutoCloseable)?.let { runCatching { it.close() } }
                primary = null
            }
        }
        val f = fallback ?: RetrieverFrameSource(context, uri).also { fallback = it }
        return f.frameAt(ms)
    }

    override fun close() {
        (primary as? AutoCloseable)?.let { runCatching { it.close() } }
        fallback?.let { runCatching { it.close() } }
    }
}
