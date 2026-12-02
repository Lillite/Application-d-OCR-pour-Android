package com.omniocr.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.omniocr.CrashLog
import com.omniocr.MainActivity
import com.omniocr.OmniApp
import com.omniocr.R
import com.omniocr.data.AppSettings
import com.omniocr.ocr.EngineType
import com.omniocr.ocr.Lexicon
import com.omniocr.ocr.OcrDocument
import com.omniocr.ocr.OcrPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.util.UUID

data class VideoRequest(
    val uri: Uri,
    val options: VideoOptions,
    val engine: EngineType,
    val spellcheck: Boolean,
)

sealed interface VideoJobState {
    data object Idle : VideoJobState
    data class Running(val progress: Float, val position: String, val events: Int, val lastText: String, val title: String) : VideoJobState
    data class Done(val docId: String, val events: Int) : VideoJobState
    data class Failed(val message: String) : VideoJobState
}

/** Shared between the service (producer) and the UI (consumer). */
object VideoJobs {
    internal val _state = MutableStateFlow<VideoJobState>(VideoJobState.Idle)
    val state: StateFlow<VideoJobState> = _state.asStateFlow()
    @Volatile internal var pending: VideoRequest? = null

    fun start(context: Context, request: VideoRequest) {
        pending = request
        val i = Intent(context, VideoOcrService::class.java)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
    }

    fun cancel(context: Context) {
        context.startService(Intent(context, VideoOcrService::class.java).setAction(VideoOcrService.ACTION_CANCEL))
    }

    fun acknowledge() { if (_state.value !is VideoJobState.Running) _state.value = VideoJobState.Idle }
}

/**
 * Foreground service: long videos (an hour of VHS) keep being processed with the screen off,
 * with progress in the notification.
 */
class VideoOcrService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        if (intent?.action == ACTION_CANCEL) {
            job?.cancel(); VideoJobs._state.value = VideoJobState.Idle
            if (job == null) stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat(notification("Préparation…", 0, true))
        val req = VideoJobs.pending ?: run { stopSelfCompat(); return START_NOT_STICKY }
        VideoJobs.pending = null
        if (job?.isActive == true) return START_NOT_STICKY
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OmniOCR:video").apply { acquire(6 * 3600_000L) }
        job = scope.launch {
            try {
                val id = runJob(req)
                val n = (application as OmniApp).history.get(id)?.pages?.size ?: 0
                VideoJobs._state.value = VideoJobState.Done(id, n)
                notifyDone("Vidéo analysée : $n textes trouvés", id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                VideoJobs._state.value = VideoJobState.Idle
            } catch (e: Throwable) {
                CrashLog.note("Échec : $e")
                VideoJobs._state.value = VideoJobState.Failed(e.message ?: e.toString())
                notifyDone("Échec de l'analyse : ${e.message}", null)
            } finally {
                runCatching { wakeLock?.release() }
                stopSelfCompat()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runJob(req: VideoRequest): String {
        val app = application as OmniApp
        val settings: AppSettings = app.settings.current()
        val title = displayName(req.uri) ?: "Vidéo"
        val lexicons = if (req.spellcheck) app.lexicons() else emptyList<Lexicon>()
        val o = req.options
        CrashLog.note("Analyse vidéo : « $title » (${contentResolver.getType(req.uri)}), moteur ${req.engine.label}, " +
            "${o.samplesPerSecond} img/s, ×${o.upscale}, fusion ${o.temporalFusion}, désentrelacer ${o.deinterlace}")
        val source = SafeFrameSource(this, req.uri)
        CrashLog.note("Durée lue : ${VideoOcrCore.fmt(source.durationMs)}")
        var lastText = ""
        var lastNotif = 0L
        val core = VideoOcrCore(source, req.options, lexicons = lexicons, ocr = { bgr ->
            val bmp = matToBitmap(bgr)
            val r = app.ocr.runEngine(bmp, settings, req.engine)
            bmp.recycle()
            if (r.lines.isNotEmpty()) lastText = r.lines.joinToString(" ") { it.text }.take(80)
            r
        })
        core.onProgress = { p, pos, events ->
            VideoJobs._state.value = VideoJobState.Running(p, pos, events, lastText, title)
            val now = System.currentTimeMillis()
            if (now - lastNotif > 1500) {
                lastNotif = now
                CrashLog.note("Position $pos · $events textes · ${source.decoderName}")
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIF_ID, notification("$pos · $events textes — $lastText", (p * 100).toInt(), false))
            }
        }
        val events = try { core.run() } finally { source.close() }

        // Save as a document: one "page" per text event
        val id = UUID.randomUUID().toString()
        val pages = withContext(Dispatchers.IO) {
            events.mapIndexedNotNull { i, e ->
                val text = e.finalText()
                if (text.isBlank()) return@mapIndexedNotNull null
                val name = "ev_$i.jpg"
                e.imageJpeg?.let { app.history.imageFile(id, name).writeBytes(it) }
                val res = e.imageResult
                OcrPage(
                    imageFile = name, width = e.imageWidth, height = e.imageHeight,
                    lines = res?.lines ?: emptyList(), engine = res?.engine ?: req.engine.label,
                    timeMs = 0, text = text, startMs = e.startMs, endMs = e.endMs, frames = e.candidates.size,
                )
            }
        }
        val doc = OcrDocument(id, title, System.currentTimeMillis(), pages, tags = listOf("video"))
        app.history.save(doc)
        return id
    }

    private fun matToBitmap(bgr: Mat): Bitmap {
        val rgba = Mat(); Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
        val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp); rgba.release()
        return bmp
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    // ------------------------------------------------------------------ notifications
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Analyse vidéo", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun openAppIntent(docId: String?): PendingIntent {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (docId != null) i.putExtra(MainActivity.EXTRA_DOC, docId)
        return PendingIntent.getActivity(this, docId?.hashCode() ?: 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notification(text: String, progress: Int, indeterminate: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("OCR vidéo en cours")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, indeterminate)
            .setContentIntent(openAppIntent(null))
            .addAction(0, "Annuler", PendingIntent.getService(this, 1,
                Intent(this, VideoOcrService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE))
            .build()

    private fun notifyDone(text: String, docId: String?) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_DONE_ID,
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("OCR vidéo terminé")
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(docId))
                .build())
    }

    private fun startForegroundCompat(n: Notification) {
        ServiceCompat.startForeground(this, NOTIF_ID, n,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
    }

    private fun stopSelfCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel(); runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    companion object {
        const val ACTION_CANCEL = "com.omniocr.video.CANCEL"
        private const val CHANNEL = "video"
        private const val NOTIF_ID = 42
        private const val NOTIF_DONE_ID = 43
    }
}
