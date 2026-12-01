package com.omniocr.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class RemoteModel(
    val id: String,
    val label: String,
    val url: String,
    val file: File,
    val sizeMb: Int,
    val bundledAsset: String? = null,
)

data class DownloadState(val progress: Float = 0f, val running: Boolean = false, val error: String? = null)

/**
 * Handles every model file used by the app:
 *  - PP-OCRv5 ONNX models (some bundled in the APK, the others downloaded on demand from the RapidOCR model zoo)
 *  - Tesseract traineddata (tessdata_fast / tessdata_best from github.com/tesseract-ocr)
 */
class ModelManager(private val context: Context) {

    private val paddleDir = File(context.filesDir, "models/paddle").apply { mkdirs() }
    private val tessRoot = File(context.filesDir, "models/tesseract").apply { mkdirs() }

    private val _downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadState>> = _downloads.asStateFlow()

    private val _version = MutableStateFlow(0)
    /** Bumped every time a model is added/removed so the UI can refresh. */
    val version: StateFlow<Int> = _version.asStateFlow()

    // ---------------------------------------------------------------- PaddleOCR catalogue
    private val ppBase = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/master/onnx/PP-OCRv5/"

    val paddleDetMobile = RemoteModel("det_mobile", "Détection mobile", ppBase + "det/ch_PP-OCRv5_det_mobile.onnx", File(paddleDir, "det_mobile.onnx"), 5, "models/det_mobile.onnx")
    val paddleDetServer = RemoteModel("det_server", "Détection server (haute précision)", ppBase + "det/ch_PP-OCRv5_det_server.onnx", File(paddleDir, "det_server.onnx"), 88)
    val paddleCls = RemoteModel("cls_mobile", "Orientation des lignes", ppBase + "cls/ch_PP-LCNet_x0_25_textline_ori_cls_mobile.onnx", File(paddleDir, "cls_mobile.onnx"), 1, "models/cls_mobile.onnx")

    /** Recognition models, keyed by the id stored in settings. */
    val paddleRecModels: List<RemoteModel> = listOf(
        rec("latin", "Latin (FR, EN, ES, DE, IT, PT… 40+ langues)", "latin_PP-OCRv5_rec_mobile.onnx", 8, "models/rec_latin.onnx"),
        rec("ch", "Chinois + Anglais + Japonais (mobile)", "ch_PP-OCRv5_rec_mobile.onnx", 17, "models/rec_ch.onnx"),
        rec("ch_server", "Chinois/Anglais/Japonais — server (précision max)", "ch_PP-OCRv5_rec_server.onnx", 85),
        rec("en", "Anglais (spécialisé)", "en_PP-OCRv5_rec_mobile.onnx", 8),
        rec("korean", "Coréen", "korean_PP-OCRv5_rec_mobile.onnx", 13),
        rec("cyrillic", "Cyrillique (RU, UK, BG, SR…)", "cyrillic_PP-OCRv5_rec_mobile.onnx", 8),
        rec("eslav", "Slave oriental", "eslav_PP-OCRv5_rec_mobile.onnx", 8),
        rec("arabic", "Arabe / Persan / Ourdou", "arabic_PP-OCRv5_rec_mobile.onnx", 8),
        rec("devanagari", "Devanagari (Hindi, Marathi, Népalais…)", "devanagari_PP-OCRv5_rec_mobile.onnx", 8),
        rec("el", "Grec", "el_PP-OCRv5_rec_mobile.onnx", 8),
        rec("th", "Thaï", "th_PP-OCRv5_rec_mobile.onnx", 8),
        rec("ta", "Tamoul", "ta_PP-OCRv5_rec_mobile.onnx", 8),
        rec("te", "Télougou", "te_PP-OCRv5_rec_mobile.onnx", 8),
    )

    private fun rec(id: String, label: String, file: String, size: Int, asset: String? = null) =
        RemoteModel("rec_$id", label, ppBase + "rec/$file", File(paddleDir, "rec_$id.onnx"), size, asset)

    fun recModel(id: String) = paddleRecModels.firstOrNull { it.id == "rec_$id" } ?: paddleRecModels.first()

    // ---------------------------------------------------------------- Tesseract catalogue
    fun tessDataPath(best: Boolean): File = File(tessRoot, if (best) "best" else "fast").apply { File(this, "tessdata").mkdirs() }

    fun tessModel(lang: String, best: Boolean): RemoteModel {
        val repo = if (best) "tessdata_best" else "tessdata_fast"
        return RemoteModel(
            "tess_${if (best) "best" else "fast"}_$lang", lang,
            "https://github.com/tesseract-ocr/$repo/raw/main/$lang.traineddata",
            File(tessDataPath(best), "tessdata/$lang.traineddata"),
            if (best) 12 else 4,
        )
    }

    fun installedTessLangs(best: Boolean): List<String> =
        File(tessDataPath(best), "tessdata").listFiles()?.filter { it.name.endsWith(".traineddata") && it.length() > 0 }
            ?.map { it.name.removeSuffix(".traineddata") }?.sorted() ?: emptyList()

    // ---------------------------------------------------------------- common
    fun isAvailable(m: RemoteModel) = m.bundledAsset != null || (m.file.exists() && m.file.length() > 0)
    fun isDownloaded(m: RemoteModel) = m.file.exists() && m.file.length() > 0

    /** Returns a local file for the model, copying it out of the APK assets when needed. */
    suspend fun ensureLocal(m: RemoteModel): File = withContext(Dispatchers.IO) {
        if (isDownloaded(m)) return@withContext m.file
        val asset = m.bundledAsset
        if (asset != null) {
            val tmp = File(m.file.path + ".tmp")
            context.assets.open(asset).use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 16) } }
            tmp.renameTo(m.file)
            return@withContext m.file
        }
        download(m)
        m.file
    }

    suspend fun download(m: RemoteModel) = withContext(Dispatchers.IO) {
        _downloads.update { it + (m.id to DownloadState(0f, true)) }
        try {
            m.file.parentFile?.mkdirs()
            val tmp = File(m.file.path + ".part")
            var url = URL(m.url)
            var conn: HttpURLConnection
            var redirects = 0
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000; readTimeout = 60_000; instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "OmniOCR-Android")
                }
                val code = conn.responseCode
                if (code in 300..399 && redirects++ < 8) {
                    url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code pour ${m.label}")
                break
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var read = 0L
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); read += n
                        if (total > 0 && read - lastEmit > 256_000) {
                            lastEmit = read
                            val prog = read.toFloat() / total
                            _downloads.update { it + (m.id to DownloadState(prog, true)) }
                        }
                    }
                }
            }
            if (tmp.length() < 1000) throw IllegalStateException("Fichier invalide")
            m.file.delete(); tmp.renameTo(m.file)
            _downloads.update { it + (m.id to DownloadState(1f, false)) }
            _version.update { it + 1 }
        } catch (e: Exception) {
            _downloads.update { it + (m.id to DownloadState(0f, false, e.message ?: e.toString())) }
            throw e
        }
    }

    fun delete(m: RemoteModel) {
        m.file.delete(); _version.update { it + 1 }
    }

    companion object {
        /** Tesseract language codes with French display names (subset of the 120+ available). */
        val TESS_LANGUAGES: List<Pair<String, String>> = listOf(
            "fra" to "Français", "eng" to "Anglais", "deu" to "Allemand", "spa" to "Espagnol", "ita" to "Italien",
            "por" to "Portugais", "nld" to "Néerlandais", "pol" to "Polonais", "ces" to "Tchèque", "slk" to "Slovaque",
            "ron" to "Roumain", "hun" to "Hongrois", "swe" to "Suédois", "nor" to "Norvégien", "dan" to "Danois",
            "fin" to "Finnois", "est" to "Estonien", "lav" to "Letton", "lit" to "Lituanien", "hrv" to "Croate",
            "slv" to "Slovène", "srp" to "Serbe", "bul" to "Bulgare", "rus" to "Russe", "ukr" to "Ukrainien",
            "bel" to "Biélorusse", "ell" to "Grec", "tur" to "Turc", "ara" to "Arabe", "fas" to "Persan",
            "heb" to "Hébreu", "hin" to "Hindi", "ben" to "Bengali", "tam" to "Tamoul", "tel" to "Télougou",
            "tha" to "Thaï", "vie" to "Vietnamien", "ind" to "Indonésien", "msa" to "Malais", "tgl" to "Tagalog",
            "chi_sim" to "Chinois simplifié", "chi_tra" to "Chinois traditionnel", "jpn" to "Japonais",
            "kor" to "Coréen", "lat" to "Latin", "cat" to "Catalan", "eus" to "Basque", "glg" to "Galicien",
            "bre" to "Breton", "cos" to "Corse", "oci" to "Occitan", "gle" to "Irlandais", "cym" to "Gallois",
            "isl" to "Islandais", "afr" to "Afrikaans", "swa" to "Swahili", "amh" to "Amharique", "kat" to "Géorgien",
            "hye" to "Arménien", "equ" to "Équations (math)", "osd" to "Orientation & script",
        )
    }
}
