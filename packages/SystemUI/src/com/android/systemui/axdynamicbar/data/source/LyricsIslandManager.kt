/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source

import android.content.Context
import android.icu.util.ULocale
import android.os.SystemClock
import android.util.LruCache
import com.android.systemui.axdynamicbar.data.source.lyrics.HttpLyricsSource
import com.android.systemui.axdynamicbar.data.source.lyrics.LrcLibLyricsSource
import com.android.systemui.axdynamicbar.data.source.lyrics.LyricsLanguage
import com.android.systemui.axdynamicbar.data.source.lyrics.LyricsTrack
import com.android.systemui.axdynamicbar.domain.AxDynamicBarSettings
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.axdynamicbar.model.LyricLine
import com.android.systemui.axdynamicbar.model.MediaLyrics
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Timed lyrics of the playing track, from the user's lyric servers and then LRCLIB, with the
 * chosen romanization or translation.
 */
@SysUISingleton
class LyricsIslandManager
@Inject
constructor(
    @Application private val scope: CoroutineScope,
    @Application private val context: Context,
    @Background private val backgroundDispatcher: CoroutineDispatcher,
    private val settings: AxDynamicBarSettings,
) {
    private companion object {
        const val RETRY_DELAY_MS = 15_000L
        const val MAX_ATTEMPTS = 3
        const val MISS_TTL_MS = 12 * 60 * 60 * 1000L
    }

    private data class Request(
        val track: LyricsTrack,
        val sources: List<String>,
        val language: Int,
        val target: String,
        val online: Boolean,
    ) {
        val key: String
            get() = "${track.artist}\u0000${track.title}\u0000${sources.joinToString(";")}"

        val shownKey: String
            get() = "$key\u0000$language\u0000$target\u0000$online"
    }

    // A miss is kept with its time, so the track is asked about again after a while.
    private class Entry(val lines: List<LyricLine>?, val atMs: Long)

    private val _lyrics = MutableStateFlow<MediaLyrics?>(null)
    val lyrics: StateFlow<MediaLyrics?> = _lyrics.asStateFlow()

    private val cache = LruCache<String, Entry>(32)

    // Lines as shown, after romanizing or translating.
    private val shown = LruCache<String, List<LyricLine>>(8)

    private var job: Job? = null

    fun startListening(media: Flow<IslandEvent.Media?>) {
        if (job != null) return
        job =
            scope.launch {
                combine(
                        media,
                        settings.lyricsEnabled,
                        settings.lyricsSources,
                        combine(settings.lyricsLanguage, settings.lyricsTranslateTo, ::Pair),
                        settings.lyricsOnlineTranslation,
                    ) { m, on, sources, (language, translateTo), online ->
                        if (!on || m == null || m.track.isBlank() || m.artist.isBlank()) null
                        else
                            Request(
                                LyricsTrack(m.packageName, m.track, m.artist, m.duration),
                                sources,
                                language,
                                LyricsLanguage.target(translateTo).toLanguageTag(),
                                online,
                            )
                    }
                    .distinctUntilChanged()
                    .collectLatest { request ->
                        val current = _lyrics.value
                        if (request == null) {
                            _lyrics.value = null
                            return@collectLatest
                        }
                        if (current != null &&
                            (current.track != request.track.title ||
                                current.artist != request.track.artist)
                        ) {
                            _lyrics.value = null
                        }
                        val lines =
                            (cached(request.key) ?: lookUp(request))?.takeIf { it.isNotEmpty() }
                        if (lines == null) {
                            _lyrics.value = null
                            return@collectLatest
                        }
                        // Shown in the original first, so a slow translation never holds them up.
                        if (request.language != AxDynamicBarSettings.LYRICS_ORIGINAL &&
                            shown.get(request.shownKey) == null
                        ) {
                            _lyrics.value =
                                MediaLyrics(
                                    request.track.title,
                                    request.track.artist,
                                    LyricsLanguage.withoutExtras(lines),
                                )
                        }
                        val inLanguage = inLanguage(request, lines)
                        _lyrics.value =
                            MediaLyrics(request.track.title, request.track.artist, inLanguage)
                    }
            }
    }

    fun stopListening() {
        job?.cancel()
        job = null
        _lyrics.value = null
    }

    private suspend fun inLanguage(request: Request, lines: List<LyricLine>): List<LyricLine> {
        shown.get(request.shownKey)?.let { return it }
        val result =
            withContext(backgroundDispatcher) {
                when (request.language) {
                    AxDynamicBarSettings.LYRICS_ROMANIZED -> LyricsLanguage.romanize(lines)
                    AxDynamicBarSettings.LYRICS_TRANSLATED ->
                        LyricsLanguage.translate(
                            context,
                            lines,
                            ULocale.forLanguageTag(request.target),
                            request.online,
                        )
                    else -> LyricsLanguage.withoutExtras(lines)
                }
            } ?: return LyricsLanguage.withoutExtras(lines)
        shown.put(request.shownKey, result)
        return result
    }

    private fun cached(key: String): List<LyricLine>? {
        val entry = cache.get(key) ?: return null
        if (entry.lines != null) return entry.lines
        if (SystemClock.elapsedRealtime() - entry.atMs < MISS_TTL_MS) return emptyList()
        cache.remove(key)
        return null
    }

    private suspend fun lookUp(request: Request): List<LyricLine>? {
        repeat(MAX_ATTEMPTS) { attempt ->
            var conclusive = true
            val sources = request.sources.map { HttpLyricsSource(it) } + LrcLibLyricsSource()
            for (source in sources) {
                val result = withContext(backgroundDispatcher) { source.fetch(request.track) }
                result.lines?.let {
                    cache.put(request.key, Entry(it, SystemClock.elapsedRealtime()))
                    return it
                }
                if (!result.conclusive) conclusive = false
            }
            if (conclusive) {
                cache.put(request.key, Entry(null, SystemClock.elapsedRealtime()))
                return null
            }
            if (attempt < MAX_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        return null
    }
}
