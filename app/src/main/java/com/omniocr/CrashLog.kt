package com.omniocr

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a readable report of the last crash, shown at the next start so that the user can copy it.
 *  - Kotlin/Java crashes: caught by an uncaught-exception handler (full stack trace).
 *  - Native crashes and kills for lack of memory (no Java code runs then): read back from Android's
 *    exit history at the next start (Android 11+).
 * A few "breadcrumbs" (what the app was doing: which video decoder, which position…) are written
 * to disk as they happen, so they survive even a native crash.
 */
object CrashLog {
    private const val CRASH_FILE = "last_crash.txt"
    private const val CRUMBS_FILE = "breadcrumbs.txt"
    private const val PREFS = "crashlog"
    private const val KEY_SEEN = "seen_exit_ts"
    private const val MAX_CRUMBS = 40

    @Volatile private var dir: File? = null
    private val crumbs = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)

    fun install(context: Context) {
        dir = context.filesDir
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                File(context.filesDir, CRASH_FILE).writeText(
                    header(context) + "Type : plantage (exception Java/Kotlin) dans le fil « ${thread.name} »\n\n" +
                        sw.toString().take(12_000) + "\n" + crumbsText()
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Records what the app is doing (kept on disk, survives a native crash). */
    fun note(text: String) {
        val d = dir ?: return
        synchronized(crumbs) {
            crumbs.addLast("${time.format(Date())}  $text")
            while (crumbs.size > MAX_CRUMBS) crumbs.removeFirst()
            runCatching { File(d, CRUMBS_FILE).writeText(crumbs.joinToString("\n")) }
        }
    }

    private fun crumbsText(): String {
        val d = dir ?: return ""
        val t = runCatching { File(d, CRUMBS_FILE).readText() }.getOrDefault("")
        return if (t.isBlank()) "" else "Dernières étapes :\n$t\n"
    }

    private fun header(context: Context): String {
        val v = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return "OmniOCR $v · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "Date : ${SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRANCE).format(Date())}\n"
    }

    /** Report of the last abnormal end of the app not shown yet, or null. */
    fun pendingReport(context: Context): String? {
        val f = File(context.filesDir, CRASH_FILE)
        if (f.exists()) return runCatching { f.readText() }.getOrNull()
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching { exitReport(context) }.getOrNull()
    }

    /** Call once the report has been shown. */
    fun acknowledge(context: Context) {
        File(context.filesDir, CRASH_FILE).delete()
        File(context.filesDir, CRUMBS_FILE).delete()
        synchronized(crumbs) { crumbs.clear() }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SEEN, System.currentTimeMillis()).apply()
    }

    private fun exitReport(context: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getLong(KEY_SEEN, System.currentTimeMillis() - 7L * 24 * 3600_000)
        val am = context.getSystemService(ActivityManager::class.java)
        val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 10).firstOrNull { e ->
            e.timestamp > seen && e.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE &&
                e.reason in setOf(ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_LOW_MEMORY,
                    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH)
        } ?: return null
        val kind = when (info.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "plantage natif (bibliothèque C/C++)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "arrêtée par Android : plus assez de mémoire"
            ApplicationExitInfo.REASON_ANR -> "l'application ne répondait plus"
            else -> "plantage"
        }
        val sb = StringBuilder()
        sb.append(header(context))
        sb.append("Arrêt à : ${SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRANCE).format(Date(info.timestamp))}\n")
        sb.append("Type : $kind\n")
        info.description?.let { sb.append("Détail : $it\n") }
        sb.append("Mémoire utilisée : ${info.pss / 1024} Mo (PSS), ${info.rss / 1024} Mo (RSS)\n\n")
        // Native crash: keep the readable parts of the tombstone (libraries, functions, abort message)
        if (Build.VERSION.SDK_INT >= 31 && info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            runCatching {
                info.traceInputStream?.use { input ->
                    val bytes = input.readBytes()
                    val strings = Regex("[\\x20-\\x7E]{6,}").findAll(String(bytes, Charsets.ISO_8859_1)).map { it.value }
                        .filter { s -> listOf(".so", "abort", "Abort", "SIG", "Exception", "Error", "fault").any { it in s } }
                        .distinct().take(60).toList()
                    if (strings.isNotEmpty()) sb.append("Trace :\n").append(strings.joinToString("\n")).append("\n\n")
                }
            }
        }
        sb.append(crumbsText())
        return sb.toString()
    }
}
