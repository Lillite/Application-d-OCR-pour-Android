package com.omniocr.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.omniocr.ocr.EngineType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("settings")

enum class MlKitScript(val label: String) { LATIN("Latin"), CHINESE("Chinois"), JAPANESE("Japonais"), KOREAN("Coréen"), DEVANAGARI("Devanagari") }
enum class Accelerator(val label: String) { CPU("CPU (multi-cœurs)"), XNNPACK("XNNPACK (CPU optimisé)"), NNAPI("NNAPI (NPU/GPU)") }
enum class PaddleQuality(val label: String) { MOBILE("Mobile (rapide)"), SERVER("Server (précision max, ~170 Mo)") }

data class AppSettings(
    val engine: EngineType = EngineType.AUTO,
    val mlkitScript: MlKitScript = MlKitScript.LATIN,
    val paddleRec: String = "latin",
    val paddleQuality: PaddleQuality = PaddleQuality.MOBILE,
    val paddleAngleCls: Boolean = true,
    val detLimitSide: Int = 1600,
    val accelerator: Accelerator = Accelerator.CPU,
    val threads: Int = 6,
    val tessLangs: String = "fra+eng",
    val tessBest: Boolean = false,
    val autoDeskew: Boolean = true,
    val enhance: Boolean = true,
    val denoise: Boolean = false,
    val binarize: Boolean = false,
    val upscaleSmall: Boolean = true,
    val detectBarcodes: Boolean = true,
    val keepHistory: Boolean = true,
    val autoCopy: Boolean = false,
    val dynamicColor: Boolean = true,
    val darkMode: Int = 0, // 0 system, 1 light, 2 dark
    val claudeApiKey: String = "",
    val claudeModel: String = "claude-opus-5-5",
    val claudeMarkdown: Boolean = true,
    val translateTarget: String = "fr",
    val fusionWithTesseract: Boolean = false,
    val autoCropCamera: Boolean = true,
)

class SettingsRepository(private val context: Context) {
    private object K {
        val engine = stringPreferencesKey("engine")
        val mlkitScript = stringPreferencesKey("mlkitScript")
        val paddleRec = stringPreferencesKey("paddleRec")
        val paddleQuality = stringPreferencesKey("paddleQuality")
        val paddleAngleCls = booleanPreferencesKey("paddleAngleCls")
        val detLimitSide = intPreferencesKey("detLimitSide")
        val accelerator = stringPreferencesKey("accelerator")
        val threads = intPreferencesKey("threads")
        val tessLangs = stringPreferencesKey("tessLangs")
        val tessBest = booleanPreferencesKey("tessBest")
        val autoDeskew = booleanPreferencesKey("autoDeskew")
        val enhance = booleanPreferencesKey("enhance")
        val denoise = booleanPreferencesKey("denoise")
        val binarize = booleanPreferencesKey("binarize")
        val upscaleSmall = booleanPreferencesKey("upscaleSmall")
        val detectBarcodes = booleanPreferencesKey("detectBarcodes")
        val keepHistory = booleanPreferencesKey("keepHistory")
        val autoCopy = booleanPreferencesKey("autoCopy")
        val dynamicColor = booleanPreferencesKey("dynamicColor")
        val darkMode = intPreferencesKey("darkMode")
        val claudeApiKey = stringPreferencesKey("claudeApiKey")
        val claudeModel = stringPreferencesKey("claudeModel")
        val claudeMarkdown = booleanPreferencesKey("claudeMarkdown")
        val translateTarget = stringPreferencesKey("translateTarget")
        val fusionWithTesseract = booleanPreferencesKey("fusionWithTesseract")
        val autoCropCamera = booleanPreferencesKey("autoCropCamera")
    }

    private inline fun <reified E : Enum<E>> Preferences.enum(key: Preferences.Key<String>, def: E): E =
        this[key]?.let { v -> runCatching { enumValueOf<E>(v) }.getOrNull() } ?: def

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            engine = p.enum(K.engine, d.engine),
            mlkitScript = p.enum(K.mlkitScript, d.mlkitScript),
            paddleRec = p[K.paddleRec] ?: d.paddleRec,
            paddleQuality = p.enum(K.paddleQuality, d.paddleQuality),
            paddleAngleCls = p[K.paddleAngleCls] ?: d.paddleAngleCls,
            detLimitSide = p[K.detLimitSide] ?: d.detLimitSide,
            accelerator = p.enum(K.accelerator, d.accelerator),
            threads = p[K.threads] ?: d.threads,
            tessLangs = p[K.tessLangs] ?: d.tessLangs,
            tessBest = p[K.tessBest] ?: d.tessBest,
            autoDeskew = p[K.autoDeskew] ?: d.autoDeskew,
            enhance = p[K.enhance] ?: d.enhance,
            denoise = p[K.denoise] ?: d.denoise,
            binarize = p[K.binarize] ?: d.binarize,
            upscaleSmall = p[K.upscaleSmall] ?: d.upscaleSmall,
            detectBarcodes = p[K.detectBarcodes] ?: d.detectBarcodes,
            keepHistory = p[K.keepHistory] ?: d.keepHistory,
            autoCopy = p[K.autoCopy] ?: d.autoCopy,
            dynamicColor = p[K.dynamicColor] ?: d.dynamicColor,
            darkMode = p[K.darkMode] ?: d.darkMode,
            claudeApiKey = p[K.claudeApiKey] ?: d.claudeApiKey,
            claudeModel = p[K.claudeModel] ?: d.claudeModel,
            claudeMarkdown = p[K.claudeMarkdown] ?: d.claudeMarkdown,
            translateTarget = p[K.translateTarget] ?: d.translateTarget,
            fusionWithTesseract = p[K.fusionWithTesseract] ?: d.fusionWithTesseract,
            autoCropCamera = p[K.autoCropCamera] ?: d.autoCropCamera,
        )
    }

    val flow: Flow<AppSettings> = context.dataStore.data.map { read(it) }

    suspend fun current(): AppSettings = flow.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val cur = read(p)
            val n = transform(cur)
            p[K.engine] = n.engine.name; p[K.mlkitScript] = n.mlkitScript.name; p[K.paddleRec] = n.paddleRec
            p[K.paddleQuality] = n.paddleQuality.name; p[K.paddleAngleCls] = n.paddleAngleCls; p[K.detLimitSide] = n.detLimitSide
            p[K.accelerator] = n.accelerator.name; p[K.threads] = n.threads; p[K.tessLangs] = n.tessLangs; p[K.tessBest] = n.tessBest
            p[K.autoDeskew] = n.autoDeskew; p[K.enhance] = n.enhance; p[K.denoise] = n.denoise; p[K.binarize] = n.binarize
            p[K.upscaleSmall] = n.upscaleSmall; p[K.detectBarcodes] = n.detectBarcodes; p[K.keepHistory] = n.keepHistory
            p[K.autoCopy] = n.autoCopy; p[K.dynamicColor] = n.dynamicColor; p[K.darkMode] = n.darkMode
            p[K.claudeApiKey] = n.claudeApiKey; p[K.claudeModel] = n.claudeModel; p[K.claudeMarkdown] = n.claudeMarkdown
            p[K.translateTarget] = n.translateTarget; p[K.fusionWithTesseract] = n.fusionWithTesseract; p[K.autoCropCamera] = n.autoCropCamera
        }
    }
}
