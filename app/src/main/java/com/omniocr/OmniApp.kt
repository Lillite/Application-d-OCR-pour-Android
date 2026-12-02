package com.omniocr

import android.app.Application
import android.content.ComponentCallbacks2
import com.omniocr.data.Exporter
import com.omniocr.data.HistoryRepository
import com.omniocr.data.ModelManager
import com.omniocr.data.SettingsRepository
import com.omniocr.ocr.OcrManager
import org.opencv.android.OpenCVLoader

class OmniApp : Application() {
    lateinit var settings: SettingsRepository; private set
    lateinit var models: ModelManager; private set
    lateinit var history: HistoryRepository; private set
    lateinit var ocr: OcrManager; private set
    lateinit var exporter: Exporter; private set

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        OpenCVLoader.initLocal()
        settings = SettingsRepository(this)
        models = ModelManager(this)
        history = HistoryRepository(this)
        ocr = OcrManager(this, models)
        exporter = Exporter(this, history)
    }

    @Volatile private var lex: List<com.omniocr.ocr.Lexicon>? = null

    /** FR + EN word lists (OpenSubtitles frequencies), loaded once. */
    fun lexicons(): List<com.omniocr.ocr.Lexicon> = lex ?: synchronized(this) {
        lex ?: listOf("fr", "en").map { l -> assets.open("dict/$l.txt").use { com.omniocr.ocr.Lexicon.load(l, it) } }.also { lex = it }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) ocr.trim()
    }
}
