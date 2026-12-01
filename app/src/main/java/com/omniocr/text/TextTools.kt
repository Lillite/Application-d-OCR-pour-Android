package com.omniocr.text

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.tasks.await
import java.util.Locale

enum class EntityType(val label: String) {
    EMAIL("E-mail"), URL("Lien"), PHONE("Téléphone"), IBAN("IBAN"), DATE("Date"), AMOUNT("Montant"),
    SIRET("SIRET/SIREN"), PLATE("Plaque"), WIFI("Wi-Fi"), CRYPTO("Adresse crypto"),
}

data class Entity(val type: EntityType, val value: String)

object EntityExtractor {
    private val patterns = listOf(
        EntityType.EMAIL to Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        EntityType.URL to Regex("(?i)\\b((?:https?://|www\\.)[^\\s<>\"']+|[a-z0-9-]+\\.(?:com|fr|org|net|io|eu|be|ch|ca|de|app|dev|gouv\\.fr)(?:/[^\\s<>\"']*)?)"),
        EntityType.IBAN to Regex("\\b[A-Z]{2}\\d{2}(?:\\s?[A-Z0-9]{4}){2,7}(?:\\s?[A-Z0-9]{1,4})?\\b"),
        EntityType.PHONE to Regex("(?<![\\w])(?:\\+\\d{1,3}[\\s.-]?)?(?:\\(?0?\\d{1,4}\\)?[\\s.-]?)?(?:\\d{2}[\\s.-]?){3,4}\\d{2}(?![\\w])"),
        EntityType.DATE to Regex("\\b(?:\\d{1,2}[/.-]\\d{1,2}[/.-]\\d{2,4}|\\d{4}-\\d{2}-\\d{2}|\\d{1,2}\\s+(?:janv\\.?|janvier|févr\\.?|février|mars|avr\\.?|avril|mai|juin|juil\\.?|juillet|août|sept\\.?|septembre|oct\\.?|octobre|nov\\.?|novembre|déc\\.?|décembre|jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\.?\\s+\\d{4})\\b", RegexOption.IGNORE_CASE),
        EntityType.AMOUNT to Regex("(?:[€$£]\\s?\\d[\\d\\s.,]*\\d|\\d[\\d\\s.,]*\\d?\\s?(?:€|EUR|USD|\\$|£|CHF))"),
        EntityType.SIRET to Regex("\\b(?:SIRE[NT]\\s*:?\\s*)\\d[\\d ]{8,16}\\d\\b", RegexOption.IGNORE_CASE),
        EntityType.PLATE to Regex("\\b[A-Z]{2}-\\d{3}-[A-Z]{2}\\b"),
        EntityType.CRYPTO to Regex("\\b(?:bc1[a-z0-9]{25,59}|0x[a-fA-F0-9]{40})\\b"),
    )

    fun extract(text: String): List<Entity> {
        val out = LinkedHashSet<Entity>()
        val emailSpans = ArrayList<IntRange>()
        for ((type, re) in patterns) {
            for (m in re.findAll(text)) {
                val v = m.value.trim().trimEnd('.', ',', ';', ')')
                if (type == EntityType.EMAIL) emailSpans += m.range
                if (type == EntityType.URL && emailSpans.any { it.first <= m.range.first && m.range.last <= it.last }) continue
                if (type == EntityType.PHONE && v.count { it.isDigit() } !in 9..15) continue
                if (type == EntityType.IBAN && !validIban(v)) continue
                out += Entity(type, v)
            }
        }
        // Wi-Fi credentials printed on routers
        val ssid = Regex("(?i)(?:SSID|Wi-?Fi|Réseau)\\s*[:=]\\s*(\\S+)").find(text)?.groupValues?.get(1)
        val key = Regex("(?i)(?:WPA|Clé|Key|Password|Mot de passe|PSK)[^:=\\n]*[:=]\\s*(\\S+)").find(text)?.groupValues?.get(1)
        if (ssid != null && key != null) out += Entity(EntityType.WIFI, "$ssid / $key")
        return out.toList()
    }

    private fun validIban(raw: String): Boolean {
        val s = raw.replace(" ", "")
        if (s.length !in 15..34) return false
        val r = (s.substring(4) + s.substring(0, 4)).map { if (it.isLetter()) (it - 'A' + 10).toString() else it.toString() }.joinToString("")
        var mod = 0
        for (ch in r) { mod = (mod * 10 + (ch - '0')) % 97 }
        return mod == 1
    }

    fun intentFor(e: Entity): Intent? = when (e.type) {
        EntityType.EMAIL -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${e.value}"))
        EntityType.URL -> Intent(Intent.ACTION_VIEW, Uri.parse(if (e.value.startsWith("http")) e.value else "https://${e.value}"))
        EntityType.PHONE -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${e.value.filter { it.isDigit() || it == '+' }}"))
        EntityType.DATE -> Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, e.value)
        else -> null
    }

    fun contactIntent(text: String, entities: List<Entity>): Intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
        type = ContactsContract.RawContacts.CONTENT_TYPE
        entities.firstOrNull { it.type == EntityType.EMAIL }?.let { putExtra(ContactsContract.Intents.Insert.EMAIL, it.value) }
        entities.firstOrNull { it.type == EntityType.PHONE }?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it.value) }
        text.lines().firstOrNull { it.isNotBlank() }?.let { putExtra(ContactsContract.Intents.Insert.NAME, it.trim()) }
        putExtra(ContactsContract.Intents.Insert.NOTES, text.take(1000))
    }
}

object Translator {
    val languages: List<Pair<String, String>> by lazy {
        TranslateLanguage.getAllLanguages().map { it to Locale.forLanguageTag(it).getDisplayLanguage(Locale.FRENCH).replaceFirstChar { c -> c.uppercase() } }
            .sortedBy { it.second }
    }

    suspend fun translate(text: String, source: String?, target: String): String {
        val src = source?.let { TranslateLanguage.fromLanguageTag(it) } ?: TranslateLanguage.ENGLISH
        val tgt = TranslateLanguage.fromLanguageTag(target) ?: TranslateLanguage.FRENCH
        if (src == tgt) return text
        val client = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build())
        try {
            client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            // translate paragraph by paragraph to keep structure
            return text.split("\n").map { line -> if (line.isBlank()) line else client.translate(line).await() }.joinToString("\n")
        } finally { client.close() }
    }
}

class Speaker(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    private var ready = false
    override fun onInit(status: Int) { ready = status == TextToSpeech.SUCCESS }
    fun speak(text: String, lang: String?) {
        if (!ready) return
        lang?.let { tts.language = Locale.forLanguageTag(it) }
        text.chunked(3900).forEachIndexed { i, chunk ->
            tts.speak(chunk, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "omni$i")
        }
    }
    fun stop() = tts.stop()
    fun shutdown() = tts.shutdown()
}
