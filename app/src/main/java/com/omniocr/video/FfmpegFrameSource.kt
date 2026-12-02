package com.omniocr.video

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.bytedeco.ffmpeg.avcodec.AVCodec
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVInputFormat
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avformat
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.ffmpeg.global.swscale
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.ffmpeg.swscale.SwsFilter
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.DoublePointer
import org.bytedeco.javacpp.IntPointer
import org.bytedeco.javacpp.PointerPointer
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Software decoding with FFmpeg: reads every container and codec Android itself refuses
 * (old AVI with DivX / Xvid / MS-MPEG4, MPEG-1/2, WMV, RealVideo…) and every modern one
 * (MKV with 10-bit HEVC / AV1 / HDR) as plain 8-bit BGR, downscaled to at most [maxWidth] pixels
 * wide so that 4K sources cannot exhaust the memory.
 *
 * Frames are decoded sequentially; requests must come with increasing timestamps. A large jump
 * forward (or the first request after [startMs]) seeks to the closest keyframe first.
 */
class FfmpegFrameSource(context: Context, uri: Uri, private val maxWidth: Int = MAX_WIDTH) : FrameSource, AutoCloseable {
    private val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IllegalStateException("Impossible d'ouvrir le fichier")
    private var fmt: AVFormatContext? = AVFormatContext(null)
    private var dec: AVCodecContext? = null
    private val pkt: AVPacket = avcodec.av_packet_alloc()
    private val frame: AVFrame = avutil.av_frame_alloc()
    private var sws: SwsContext? = null
    private var dst: BytePointer? = null
    private var dstSize = 0
    private var streamIndex = -1
    private var tbNum = 1
    private var tbDen = 1
    private var startPts = 0L
    override var durationMs: Long = 0L
        private set
    private var lastMs = Long.MIN_VALUE
    private var eof = false
    private var flushed = false

    init {
        try {
            check(avformat.avformat_open_input(fmt, "/proc/self/fd/${pfd.fd}", null as AVInputFormat?, null as AVDictionary?) >= 0) {
                "Format de fichier non reconnu"
            }
            check(avformat.avformat_find_stream_info(fmt, null as PointerPointer<*>?) >= 0) { "Impossible de lire les flux de la vidéo" }
            streamIndex = avformat.av_find_best_stream(fmt, avutil.AVMEDIA_TYPE_VIDEO, -1, -1, null as AVCodec?, 0)
            check(streamIndex >= 0) { "Aucune piste vidéo dans ce fichier" }
            val stream = fmt!!.streams(streamIndex)
            val par = stream.codecpar()
            val codec = avcodec.avcodec_find_decoder(par.codec_id())
                ?: throw IllegalStateException("Codec vidéo non pris en charge")
            dec = avcodec.avcodec_alloc_context3(codec)
            check(avcodec.avcodec_parameters_to_context(dec, par) >= 0) { "Codec vidéo illisible" }
            dec!!.thread_count(0) // all cores
            check(avcodec.avcodec_open2(dec, codec, null as AVDictionary?) >= 0) { "Impossible d'ouvrir le décodeur vidéo" }
            tbNum = stream.time_base().num(); tbDen = stream.time_base().den().coerceAtLeast(1)
            startPts = stream.start_time().takeIf { it != avutil.AV_NOPTS_VALUE } ?: 0L
            durationMs = when {
                fmt!!.duration() > 0 -> fmt!!.duration() / 1000 // AV_TIME_BASE = microseconds
                stream.duration() > 0 -> stream.duration() * 1000 * tbNum / tbDen
                else -> 0L
            }
        } catch (t: Throwable) {
            close(); throw t
        }
    }

    private fun ptsToMs(pts: Long): Long = (pts - startPts) * 1000 * tbNum / tbDen

    private fun msToPts(ms: Long): Long = ms * tbDen / (1000L * tbNum.coerceAtLeast(1)) + startPts

    private fun seek(ms: Long) {
        avformat.av_seek_frame(fmt, streamIndex, msToPts(ms), avformat.AVSEEK_FLAG_BACKWARD)
        avcodec.avcodec_flush_buffers(dec)
        eof = false; flushed = false
    }

    /** Next decoded frame (in [frame]), or false at the end of the stream. */
    private fun decodeNext(): Boolean {
        while (true) {
            val r = avcodec.avcodec_receive_frame(dec, frame)
            if (r >= 0) return true
            if (r == avutil.AVERROR_EOF) return false
            // EAGAIN: feed one more packet
            if (eof) {
                if (flushed) return false
                avcodec.avcodec_send_packet(dec, null as AVPacket?); flushed = true
                continue
            }
            if (avformat.av_read_frame(fmt, pkt) < 0) { eof = true; continue }
            if (pkt.stream_index() == streamIndex) avcodec.avcodec_send_packet(dec, pkt) // broken packets are just skipped
            avcodec.av_packet_unref(pkt)
        }
    }

    override fun frameAt(ms: Long): Mat? {
        // first call, going backwards, or a big jump forward: seek instead of decoding everything
        if (lastMs == Long.MIN_VALUE && ms > 2000 || ms < lastMs - 500 || ms - lastMs > 15_000 && lastMs != Long.MIN_VALUE) seek(ms)
        val target = ms - 20
        while (decodeNext()) {
            val pts = frame.best_effort_timestamp().takeIf { it != avutil.AV_NOPTS_VALUE } ?: frame.pts()
            val t = if (pts == avutil.AV_NOPTS_VALUE) lastMs + 1 else ptsToMs(pts)
            lastMs = t
            if (t >= target) return toBgr().also { avutil.av_frame_unref(frame) }
            avutil.av_frame_unref(frame)
        }
        return null
    }

    private fun toBgr(): Mat {
        val sw = frame.width(); val sh = frame.height()
        var dw = sw; var dh = sh
        if (sw > maxWidth) { dw = maxWidth; dh = (sh.toLong() * maxWidth / sw).toInt() }
        dw = dw and 1.inv(); dh = dh and 1.inv()
        sws = swscale.sws_getCachedContext(sws, sw, sh, frame.format(), dw, dh, avutil.AV_PIX_FMT_BGR24,
            swscale.SWS_AREA, null as SwsFilter?, null as SwsFilter?, null as DoublePointer?)
            ?: throw IllegalStateException("Conversion d'image impossible")
        val stride = dw * 3
        val size = stride * dh
        if (dst == null || dstSize < size) { dst?.close(); dst = BytePointer(size.toLong()); dstSize = size }
        val dstData = PointerPointer<BytePointer>(1).put(0, dst)
        val dstStride = IntPointer(1).put(0, stride)
        swscale.sws_scale(sws, frame.data(), frame.linesize(), 0, sh, dstData, dstStride)
        dstData.close(); dstStride.close()
        val bytes = ByteArray(size)
        dst!!.position(0).get(bytes, 0, size)
        val m = Mat(dh, dw, CvType.CV_8UC3)
        m.put(0, 0, bytes)
        return m
    }

    override fun close() {
        runCatching { sws?.let { swscale.sws_freeContext(it) } }; sws = null
        runCatching { dst?.close() }; dst = null
        runCatching { avutil.av_frame_free(frame) }
        runCatching { avcodec.av_packet_free(pkt) }
        runCatching { dec?.let { avcodec.avcodec_free_context(it) } }; dec = null
        runCatching { fmt?.let { if (!it.isNull) avformat.avformat_close_input(it) } }; fmt = null
        runCatching { pfd.close() }
    }

    companion object {
        /** Frames are never bigger than Full HD: text stays perfectly readable, memory stays small. */
        const val MAX_WIDTH = 1920

        fun durationMs(context: Context, uri: Uri): Long =
            runCatching { FfmpegFrameSource(context, uri).use { it.durationMs } }.getOrDefault(0L)

        fun preview(context: Context, uri: Uri, ms: Long): Bitmap? = runCatching {
            FfmpegFrameSource(context, uri, maxWidth = 1280).use { src ->
                val m = src.frameAt(ms) ?: return@use null
                val rgba = Mat(); Imgproc.cvtColor(m, rgba, Imgproc.COLOR_BGR2RGBA); m.release()
                val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(rgba, bmp); rgba.release()
                bmp
            }
        }.getOrNull()
    }
}
