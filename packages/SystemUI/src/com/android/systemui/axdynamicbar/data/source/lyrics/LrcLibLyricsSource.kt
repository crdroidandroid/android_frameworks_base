/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import android.util.Log
import com.android.systemui.axdynamicbar.model.LyricLine
import kotlin.math.abs
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * LRCLIB: an exact lookup by length first, then searches scored by title, artist and length.
 * Counts its requests, so it is made anew for each lookup.
 */
internal class LrcLibLyricsSource : LyricsSource {

    private companion object {
        const val TAG = "LrcLibLyricsSource"
        const val API = "https://lrclib.net/api/"
        const val MAX_RESULTS = 10
        const val MAX_REQUESTS = 5
        const val MAX_ATTEMPTS = 2
        const val RETRY_DELAY_MS = 1_500L
        const val MAX_RETRY_AFTER_S = 15
        const val SYNCED_TOLERANCE_MS = 5_000L

        val SEPARATOR = Regex("\\s+[-–—|•]\\s+")
        val PARENTHETICAL =
            Regex(
                "(?i)\\s*[(\\[]([^)\\]]*(?:feat|featuring|ft\\.?|with|remaster|live|video|version|" +
                    "edit|acoustic|single|studio|mono|stereo|re-recorded|lyric|mv|hd|hq|audio|" +
                    "visualizer|official)[^)\\]]*)[)\\]]"
            )
        val META_TERMS =
            Regex(
                "(?i)\\s*\\b(official\\s+music\\s+video|official\\s+video|official\\s+audio|" +
                    "lyric\\s+video|music\\s+video|lyric\\s+card|lyrics|lyric|visualizer|" +
                    "uncensored|clean\\s+version|extended\\s+mix)\\b"
            )
        val TRAILING_FEAT = Regex("(?i)\\s+\\b(feat\\.?|featuring|ft\\.?|with)\\b.*")
        val ARTIST_SPLIT =
            Regex("(?i)\\s*[,/;]\\s*|\\s+\\b(feat\\.?|featuring|ft\\.?|and|&)\\b\\s+")
        val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
        val QUOTES = Regex("[\"']")
        val SPACES = Regex("\\s+")
    }

    private var requests = 0

    override suspend fun fetch(track: LyricsTrack): LyricsResult {
        requests = 0
        var conclusive = true
        val artist = cleanArtist(track.artist)
        val title = cleanTitle(track.title, splitSeparators = false)
        val seconds = track.durationMs / 1000L
        if (seconds > 0L) {
            val reply =
                request(
                    "get?artist_name=" + LyricsHttp.encode(artist) +
                        "&track_name=" + LyricsHttp.encode(title) + "&duration=$seconds"
                )
            val body = reply?.body?.takeIf { reply.code == 200 }
            if (body != null) {
                lines(JSONObject(body))?.let { return LyricsResult(it, true) }
            } else if (reply?.code != 404) {
                conclusive = false
            }
        }
        for ((a, t) in candidates(track.artist, track.title)) {
            if (requests >= MAX_REQUESTS) {
                conclusive = false
                break
            }
            val reply = request("search?q=" + LyricsHttp.encode("$a $t"))
            val body = reply?.body?.takeIf { reply.code == 200 }
            if (body == null) {
                if (reply?.code != 404) conclusive = false
                continue
            }
            best(JSONArray(body), a, t, track.durationMs)?.let { return LyricsResult(it, true) }
        }
        return if (conclusive) LyricsResult.NONE else LyricsResult.FAILED
    }

    // Retries rate limits it is told to wait out, and server errors after a short pause.
    private suspend fun request(path: String): HttpReply? {
        var wait = RETRY_DELAY_MS
        repeat(MAX_ATTEMPTS) {
            if (requests >= MAX_REQUESTS) return null
            requests++
            val reply =
                try {
                    LyricsHttp.get(API + path)
                } catch (e: Exception) {
                    Log.w(TAG, "LRCLIB request failed", e)
                    null
                }
            val code = reply?.code ?: -1
            when (code) {
                429 -> {
                    val after = reply?.retryAfterSec ?: -1
                    if (after > MAX_RETRY_AFTER_S) return null
                    delay((after.takeIf { it > 0 } ?: 5) * 1000L)
                }
                -1, 408, 500, 502, 503, 504 -> {
                    delay(wait)
                    wait *= 2
                }
                else -> return reply
            }
        }
        return null
    }

    private fun candidates(artist: String, title: String): List<Pair<String, String>> =
        listOf(
                cleanArtist(artist) to cleanTitle(title, splitSeparators = false),
                artist.trim() to title.trim(),
                cleanArtist(artist) to cleanTitle(title, splitSeparators = true),
            )
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
            .distinct()

    // The entry whose title, artist and length match best, with synced lyrics close in length.
    private fun best(items: JSONArray, artist: String, title: String, durationMs: Long): List<LyricLine>? {
        var bestScore = Int.MIN_VALUE
        var best: List<LyricLine>? = null
        for (i in 0 until minOf(items.length(), MAX_RESULTS)) {
            val item = items.optJSONObject(i) ?: continue
            val meta = matchScore(artist, title, item.text("artistName"), item.text("trackName"))
            if (meta < 80) continue
            val resultMs = item.optDouble("duration", 0.0).times(1000).toLong()
            val comparable = durationMs > 0L && resultMs > 0L
            val diff = if (comparable) abs(durationMs - resultMs) else Long.MAX_VALUE
            val usable = if (comparable) diff <= SYNCED_TOLERANCE_MS else meta >= 90
            if (!usable) continue
            val lines = lines(item) ?: continue
            val score =
                meta +
                    when {
                        !comparable -> 0
                        diff <= 2_000L -> 30
                        else -> 20
                    } +
                    if (lines.any { it.words.isNotEmpty() }) 10 else 0
            if (score > bestScore) {
                bestScore = score
                best = lines
            }
        }
        return best
    }

    private fun lines(item: JSONObject): List<LyricLine>? {
        if (item.optBoolean("instrumental")) return null
        return LyricsParser.parseLyricsFile(item.text("lyricsfile"))
            ?: LyricsParser.parse(item.text("syncedLyrics"))
    }

    private fun matchScore(qArtist: String, qTitle: String, rArtist: String, rTitle: String): Int {
        val qa = normalize(qArtist)
        val qt = normalize(qTitle)
        val ra = normalize(rArtist)
        val rt = normalize(rTitle)
        if (qa.isEmpty() || qt.isEmpty()) return 0
        return when {
            ra == qa && rt == qt -> 100
            rt == qt && qa in ra -> 90
            ra == qa && qt in rt -> 80
            qa in ra && qt in rt -> 60
            else -> 0
        }
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(NON_ALNUM, " ").replace(SPACES, " ").trim()

    private fun cleanTitle(title: String, splitSeparators: Boolean): String {
        var cleaned = if (splitSeparators) title.split(SEPARATOR, 2)[0] else title
        cleaned = cleaned.replace(PARENTHETICAL, "").replace(META_TERMS, "")
        cleaned = cleaned.replace(TRAILING_FEAT, "").replace(QUOTES, "").replace(SPACES, " ")
        return cleaned.trim()
    }

    private fun cleanArtist(artist: String): String = artist.split(ARTIST_SPLIT, 2)[0].trim()

    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key, "")
}
