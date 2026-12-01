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
        OpenCVLoader.initLocal()
        settings = SettingsRepository(this)
        models = ModelManager(this)
        history = HistoryRepository(this)
        ocr = OcrManager(this, models)
        exporter = Exporter(this, history)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) ocr.trim()
    }
}
