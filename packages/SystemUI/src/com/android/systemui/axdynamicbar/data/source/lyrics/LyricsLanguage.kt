/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import android.content.Context
import android.icu.text.Transliterator
import android.icu.util.ULocale
import android.os.CancellationSignal
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import android.view.translation.TranslationCapability
import android.view.translation.TranslationContext
import android.view.translation.TranslationManager
import android.view.translation.TranslationRequest
import android.view.translation.TranslationRequestValue
import android.view.translation.TranslationResponse
import android.view.translation.TranslationResponseValue
import android.view.translation.TranslationSpec
import android.view.translation.Translator
import com.android.systemui.axdynamicbar.model.LyricLine
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/**
 * Puts a romanization or a translation under each line. Translations go through the on-device
 * translation service, and online through Google Translate only when allowed.
 */
internal object LyricsLanguage {
    private const val TAG = "LyricsLanguage"
    private const val SAMPLE_LINES = 40
    private const val MIN_HINT_HITS = 2
    private const val DEVICE_BATCH = 20
    private const val ONLINE_BATCH_LINES = 40
    private const val ONLINE_BATCH_CHARS = 3_500
    private const val TIMEOUT_MS = 20_000L
    private const val ONLINE_URL = "https://translate.googleapis.com/translate_a/single"
    private val MARKER = Regex("⟦(\\d+)⟧")

    // Common function words, for Latin lyrics the classifier leaves undecided.
    private val WORD_HINTS =
        mapOf(
            "en" to setOf("the", "you", "and", "your", "love", "dont", "its", "that", "me", "my"),
            "de" to setOf("und", "ich", "nicht", "dich", "das", "ein", "mir", "auf", "für", "ist"),
            "es" to setOf("que", "por", "con", "una", "los", "las", "amor", "para", "está"),
            "fr" to setOf("les", "des", "une", "pas", "dans", "est", "pour", "avec", "moi"),
            "pt" to setOf("não", "você", "uma", "para", "com", "meu", "pra", "está"),
            "it" to setOf("che", "non", "una", "per", "sono", "amore", "del", "mio"),
            "id" to setOf("yang", "dan", "aku", "kamu", "tidak", "ini", "untuk"),
        )

    private val romanizer by lazy { Transliterator.getInstance("Any-Latin; Latin-ASCII") }

    fun withoutExtras(lines: List<LyricLine>): List<LyricLine> =
        if (lines.none { it.translation != null }) lines else lines.map { it.copy(translation = null) }

    fun romanize(lines: List<LyricLine>): List<LyricLine> =
        lines.map { line ->
            val roman =
                if (line.text.isEmpty() || !hasNonLatinLetters(line.text)) null
                else synchronized(romanizer) { romanizer.transliterate(line.text) }.trim()
            line.copy(translation = roman?.takeIf { it.isNotEmpty() && it != line.text })
        }

    /** The language tag to translate into: [tag], or the system language when blank. */
    fun target(tag: String): ULocale {
        val locale = if (tag.isBlank()) ULocale.getDefault() else ULocale.forLanguageTag(tag)
        // The translation service matches language codes such as de or zh-Hant, not de-DE.
        return if (locale.language == "zh" && isTraditional(locale)) ULocale.forLanguageTag("zh-Hant")
        else ULocale(locale.language)
    }

    /** Null when no translator answered, so the song is tried again next time. */
    suspend fun translate(
        context: Context,
        lines: List<LyricLine>,
        target: ULocale,
        allowOnline: Boolean,
    ): List<LyricLine>? {
        val texts = lines.map { it.text }
        val sample = texts.filter { it.isNotBlank() }.take(SAMPLE_LINES).joinToString("\n")
        if (sample.isEmpty()) return withoutExtras(lines)
        val source = detect(context, sample, target.language)
        if (source != null && sameLanguage(ULocale(source), target)) return withoutExtras(lines)
        val translated =
            source?.let { onDevice(context, ULocale(it), target, texts) }
                ?: if (allowOnline) online(source ?: "auto", onlineCode(target), texts) else null
        if (translated == null) {
            Log.i(TAG, "No ${target.language} translation for lyrics in ${source ?: "unknown"}")
            return if (suppliedMatches(lines, target)) lines else null
        }
        return lines.mapIndexed { i, line ->
            val t = translated[i]?.trim()
            line.copy(translation = t?.takeIf { it.isNotEmpty() && !it.equals(line.text.trim(), true) })
        }
    }

    // A translation the lyric server sent is kept when it is already in the wanted language.
    private fun suppliedMatches(lines: List<LyricLine>, target: ULocale): Boolean {
        val sample = lines.mapNotNull { it.translation }.take(SAMPLE_LINES).joinToString("\n")
        if (sample.isEmpty()) return false
        val language = scriptLanguage(sample) ?: wordGuess(sample) ?: return false
        return language == target.language
    }

    private fun detect(context: Context, sample: String, target: String): String? {
        val classified = classify(context, sample)
        val guessed = wordGuess(sample)
        if (classified == null) {
            // Undecided Latin lyrics are most often English, unless English is the target.
            return guessed ?: scriptLanguage(sample)
                ?: if (mostlyLatin(sample) && target != "en") "en" else null
        }
        // The classifier leans on the device language; a clear word lead elsewhere wins.
        return if (guessed != null && guessed != classified && classified == target) guessed
        else classified
    }

    private fun sameLanguage(a: ULocale, b: ULocale): Boolean =
        a.language == b.language && (a.language != "zh" || isTraditional(a) == isTraditional(b))

    private fun isTraditional(locale: ULocale): Boolean =
        locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")

    // Google Translate names a few languages by older codes.
    private fun onlineCode(target: ULocale): String =
        when (target.language) {
            "zh" -> if (isTraditional(target)) "zh-TW" else "zh-CN"
            "nb" -> "no"
            "fil" -> "tl"
            else -> target.language
        }

    private fun classify(context: Context, sample: String): String? =
        try {
            val classifier =
                context.getSystemService(TextClassificationManager::class.java)?.textClassifier
            val result = classifier?.detectLanguage(TextLanguage.Request.Builder(sample).build())
            (0 until (result?.localeHypothesisCount ?: 0))
                .mapNotNull { result?.getLocale(it)?.language }
                .firstOrNull { it.isNotEmpty() && it != "und" }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Language detection failed", e)
            null
        }

    private fun wordGuess(sample: String): String? {
        val tokens =
            sample.lowercase().replace("'", "").replace("’", "")
                .split(Regex("[^\\p{L}]+"))
                .filter { it.length > 1 }
        val scores = WORD_HINTS.mapValues { (_, hints) -> tokens.count { it in hints } }
        val ranked = scores.entries.sortedByDescending { it.value }
        val best = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)?.value ?: 0
        return best.key.takeIf { best.value >= MIN_HINT_HITS && best.value >= second + MIN_HINT_HITS }
    }

    private fun scriptLanguage(sample: String): String? {
        var han = false
        var kana = false
        var hangul = false
        for (cp in sample.take(400).codePoints().toArray()) {
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana = true
                Character.UnicodeScript.HANGUL -> hangul = true
                Character.UnicodeScript.HAN -> han = true
                Character.UnicodeScript.ARABIC -> return "ar"
                Character.UnicodeScript.CYRILLIC -> return "ru"
                Character.UnicodeScript.THAI -> return "th"
                Character.UnicodeScript.DEVANAGARI -> return "hi"
                Character.UnicodeScript.BENGALI -> return "bn"
                Character.UnicodeScript.TAMIL -> return "ta"
                Character.UnicodeScript.TELUGU -> return "te"
                Character.UnicodeScript.GURMUKHI -> return "pa"
                Character.UnicodeScript.HEBREW -> return "he"
                Character.UnicodeScript.GREEK -> return "el"
                else -> {}
            }
        }
        return when {
            kana -> "ja"
            hangul -> "ko"
            han -> "zh"
            else -> null
        }
    }

    private fun mostlyLatin(sample: String): Boolean {
        val letters = sample.take(400).codePoints().filter { Character.isLetter(it) }.toArray()
        val latin = letters.count { Character.UnicodeScript.of(it) == Character.UnicodeScript.LATIN }
        return letters.size >= 20 && latin * 5 >= letters.size * 4
    }

    private fun hasNonLatinLetters(text: String): Boolean =
        text.codePoints().anyMatch {
            Character.isLetter(it) &&
                Character.UnicodeScript.of(it) != Character.UnicodeScript.LATIN
        }

    private suspend fun onDevice(
        context: Context,
        source: ULocale,
        target: ULocale,
        texts: List<String>,
    ): List<String?>? {
        val manager = context.getSystemService(TranslationManager::class.java) ?: return null
        try {
            val state =
                manager
                    .getOnDeviceTranslationCapabilities(
                        TranslationSpec.DATA_FORMAT_TEXT,
                        TranslationSpec.DATA_FORMAT_TEXT,
                    )
                    .firstOrNull {
                        sameLanguage(it.sourceSpec.locale, source) &&
                            sameLanguage(it.targetSpec.locale, target)
                    }
                    ?.state
            when (state) {
                TranslationCapability.STATE_NOT_AVAILABLE -> return null
                TranslationCapability.STATE_AVAILABLE_TO_DOWNLOAD,
                TranslationCapability.STATE_DOWNLOADING,
                TranslationCapability.STATE_REMOVED_AND_AVAILABLE -> {
                    // The translation service downloads languages from its own settings.
                    Log.i(TAG, "On-device ${source.language} to ${target.language} is not downloaded")
                    return null
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Translation capabilities unavailable", e)
            return null
        }
        val translationContext =
            TranslationContext.Builder(
                    TranslationSpec(source, TranslationSpec.DATA_FORMAT_TEXT),
                    TranslationSpec(target, TranslationSpec.DATA_FORMAT_TEXT),
                )
                .build()
        val translator =
            withTimeoutOrNull(TIMEOUT_MS) {
                suspendCancellableCoroutine<Translator?> { cont ->
                    try {
                        manager.createOnDeviceTranslator(translationContext, Runnable::run) { t ->
                            if (cont.isActive) cont.resume(t) else t?.destroy()
                        }
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "On-device translator unavailable", e)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } ?: return null
        try {
            val out = ArrayList<String?>(texts.size)
            for (batch in texts.chunked(DEVICE_BATCH)) {
                out += translateBatch(translator, batch) ?: return null
            }
            return out
        } finally {
            translator.destroy()
        }
    }

    private suspend fun translateBatch(translator: Translator, texts: List<String>): List<String?>? {
        val request = TranslationRequest.Builder()
        texts.forEach { request.addTranslationRequestValue(TranslationRequestValue.forText(it)) }
        val signal = CancellationSignal()
        val response =
            withTimeoutOrNull(TIMEOUT_MS) {
                suspendCancellableCoroutine<TranslationResponse?> { cont ->
                    cont.invokeOnCancellation { signal.cancel() }
                    try {
                        translator.translate(request.build(), signal, Runnable::run) {
                            if (cont.isActive) cont.resume(it)
                        }
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "On-device translation failed", e)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        if (response?.translationStatus != TranslationResponse.TRANSLATION_STATUS_SUCCESS) {
            return null
        }
        val values = response.translationResponseValues
        return texts.indices.map { i ->
            values.get(i)
                ?.takeIf { it.statusCode == TranslationResponseValue.STATUS_SUCCESS }
                ?.text
                ?.toString()
        }
    }

    // Lines go up in batches, each tagged so the reply can be split back into lines.
    private fun online(source: String, target: String, texts: List<String>): List<String?>? {
        val out = ArrayList<String?>(texts.size)
        var start = 0
        while (start < texts.size) {
            var end = start
            var chars = 0
            while (end < texts.size && end - start < ONLINE_BATCH_LINES) {
                if (end > start && chars + texts[end].length > ONLINE_BATCH_CHARS) break
                chars += texts[end].length
                end++
            }
            out += onlineBatch(source, target, texts.subList(start, end)) ?: return null
            start = end
        }
        return out
    }

    private fun onlineBatch(source: String, target: String, texts: List<String>): List<String?>? {
        val payload = texts.mapIndexed { i, t -> "⟦$i⟧ $t" }.joinToString("\n")
        val body =
            "client=gtx&sl=" + LyricsHttp.encode(source) + "&tl=" + LyricsHttp.encode(target) +
                "&dt=t&q=" +
                LyricsHttp.encode(payload)
        val connection = URL(ONLINE_URL).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            // Google answers Android's default Dalvik agent with a redirect to a 429 block page.
            connection.setRequestProperty("User-Agent", LyricsHttp.USER_AGENT)
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val bytes = body.toByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            if (code != 200) {
                Log.w(TAG, "Online translation answered $code")
                return null
            }
            val reply = connection.inputStream.bufferedReader().use { it.readText() }
            val segments = JSONArray(reply).getJSONArray(0)
            val joined =
                (0 until segments.length()).joinToString("") {
                    val segment = segments.optJSONArray(it)
                    if (segment == null || segment.isNull(0)) "" else segment.optString(0, "")
                }
            val lines = arrayOfNulls<String>(texts.size)
            val marks = MARKER.findAll(joined).toList()
            marks.forEachIndexed { k, m ->
                val index = m.groupValues[1].toIntOrNull() ?: return@forEachIndexed
                if (index !in lines.indices) return@forEachIndexed
                val end = marks.getOrNull(k + 1)?.range?.first ?: joined.length
                lines[index] = joined.substring(m.range.last + 1, end).trim()
            }
            // Lines whose marker did not come back stay untranslated.
            val found = lines.count { it != null }
            if (found < lines.size) Log.w(TAG, "Online translation kept $found of ${lines.size} lines")
            if (found * 2 < lines.size) null else lines.map { it?.ifEmpty { null } }
        } catch (e: Exception) {
            Log.w(TAG, "Online translation failed", e)
            null
        } finally {
            connection.disconnect()
        }
    }
}
