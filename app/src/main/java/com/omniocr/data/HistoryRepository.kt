package com.omniocr.data

import android.content.Context
import android.graphics.Bitmap
import com.omniocr.ocr.OcrDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/** Documents are stored as JSON + JPEG/PNG page images in app-private storage (never leaves the phone). */
class HistoryRepository(context: Context) {
    private val root = File(context.filesDir, "documents").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _docs = MutableStateFlow<List<OcrDocument>>(emptyList())
    val docs: StateFlow<List<OcrDocument>> = _docs.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        val list = root.listFiles()?.mapNotNull { dir ->
            runCatching { json.decodeFromString<OcrDocument>(File(dir, "doc.json").readText()) }.getOrNull()
        } ?: emptyList()
        _docs.value = sort(list)
    }

    private fun sort(l: List<OcrDocument>) = l.sortedWith(compareByDescending<OcrDocument> { it.pinned }.thenByDescending { it.createdAt })

    fun dir(id: String) = File(root, id).apply { mkdirs() }
    fun imageFile(id: String, name: String) = File(dir(id), name)

    suspend fun saveImage(id: String, name: String, bmp: Bitmap): File = withContext(Dispatchers.IO) {
        val f = imageFile(id, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        f
    }

    fun get(id: String): OcrDocument? = _docs.value.firstOrNull { it.id == id }

    suspend fun save(doc: OcrDocument) = withContext(Dispatchers.IO) {
        File(dir(doc.id), "doc.json").writeText(json.encodeToString(OcrDocument.serializer(), doc))
        _docs.update { l -> sort(l.filterNot { it.id == doc.id } + doc) }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        File(root, id).deleteRecursively()
        _docs.update { l -> l.filterNot { it.id == id } }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        root.listFiles()?.forEach { it.deleteRecursively() }
        _docs.value = emptyList()
    }

    fun search(q: String): List<OcrDocument> {
        if (q.isBlank()) return _docs.value
        val terms = q.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return _docs.value.filter { d ->
            val hay = (d.title + " " + d.tags.joinToString(" ") + " " + d.fullText).lowercase()
            terms.all { it in hay }
        }
    }
}
