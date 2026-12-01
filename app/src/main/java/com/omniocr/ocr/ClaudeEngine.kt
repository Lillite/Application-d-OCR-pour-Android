package com.omniocr.ocr

import android.graphics.Bitmap
import android.util.Base64
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.omniocr.image.ImageTools
import java.io.ByteArrayOutputStream
import java.time.Duration

/**
 * Optional cloud engine: Claude vision. Best-in-class for handwriting, complex layouts, tables and
 * forms. Requires the user's own Anthropic API key (Réglages › Claude).
 */
class ClaudeEngine(apiKey: String, private val model: String) : AutoCloseable {

    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofMinutes(3))
        .build()

    fun recognize(bitmap: Bitmap, markdown: Boolean, languageHint: String? = null): EngineResult {
        val t0 = System.currentTimeMillis()
        val img = ImageTools.limit(bitmap, 2000)
        val jpeg = ByteArrayOutputStream().use { bos ->
            img.compress(Bitmap.CompressFormat.JPEG, 90, bos); bos.toByteArray()
        }
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)

        val instructions = buildString {
            append("Transcribe ALL the text visible in this image, exactly as written (same language, same spelling, ")
            append("same numbers and punctuation; do not translate, correct or summarize). Keep the natural reading order. ")
            if (markdown) append("Reproduce the structure in Markdown: headings, bullet lists, tables (as Markdown tables), bold where obvious. ")
            else append("Output plain text, one line per text line, blank line between paragraphs. ")
            append("Use [illisible] for unreadable words. Output ONLY the transcription, with no preamble or commentary. ")
            append("If there is no text at all, output nothing.")
            if (!languageHint.isNullOrBlank()) append(" Expected language(s): $languageHint.")
        }

        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.MEDIUM).build())
            .addUserMessageOfContentBlockParams(
                listOf(
                    ContentBlockParam.ofImage(
                        ImageBlockParam.builder()
                            .source(Base64ImageSource.builder().mediaType(Base64ImageSource.MediaType.IMAGE_JPEG).data(b64).build())
                            .build()
                    ),
                    ContentBlockParam.ofText(TextBlockParam.builder().text(instructions).build()),
                )
            )
            // Server-side fallback if the request is ever declined by a safety classifier
            .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
            .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
            .build()

        val response = client.messages().create(params)
        if (response.stopReason().orElse(null) == StopReason.REFUSAL) {
            throw IllegalStateException("Claude a refusé de traiter cette image.")
        }
        val text = response.content().mapNotNull { b -> b.text().orElse(null)?.text() }.joinToString("\n").trim()
        val plain = if (markdown) stripMarkdown(text) else text
        val lines = plain.lines().filter { it.isNotBlank() }.mapIndexed { i, l ->
            OcrLine(l, 0.97f, Quad(List(8) { 0f }), block = i, source = "claude")
        }
        return EngineResult(lines, "Claude ($model)", System.currentTimeMillis() - t0, markdown = if (markdown) text else null)
    }

    override fun close() { client.close() }

    companion object {
        fun stripMarkdown(md: String): String = md.lines().filterNot { it.trim().matches(Regex("^\\|?\\s*:?-{3,}.*")) }.joinToString("\n") { l ->
            l.replace(Regex("^#{1,6}\\s+"), "")
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("(?<!\\*)\\*(?!\\s)(.+?)(?<!\\s)\\*(?!\\*)"), "$1")
                .let { if (it.trim().startsWith("|")) it.trim().trim('|').split("|").joinToString("\t") { c -> c.trim() } else it }
        }
    }
}
