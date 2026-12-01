/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import android.util.Log
import org.json.JSONObject

/**
 * A lyric server the user configured, in one of two forms:
 * - a base address, asked at /v2/lyrics for word timing and /v1/lyrics for line timing, answering
 *   JSON with lrc, yrc and translation fields;
 * - an address ending in /lyrics, asked with q, title and artist, answering JSON whose lyrics
 *   field holds TTML, enhanced LRC or LRC.
 */
internal class HttpLyricsSource(url: String) : LyricsSource {
    private val base = url.trimEnd('/')
    private val isDocument = base.substringBefore('?').endsWith("/lyrics")

    override suspend fun fetch(track: LyricsTrack): LyricsResult {
        var conclusive = true
        for (url in urls(track)) {
            try {
                val reply = LyricsHttp.get(url)
                val body = reply.body?.takeIf { reply.code == 200 }
                if (body != null) {
                    parse(JSONObject(body))?.let { return LyricsResult(it, true) }
                } else if (reply.code != 404) {
                    conclusive = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Lyrics lookup on $base failed", e)
                conclusive = false
            }
        }
        return if (conclusive) LyricsResult.NONE else LyricsResult.FAILED
    }

    private fun urls(track: LyricsTrack): List<String> {
        val title = LyricsHttp.encode(track.title)
        val artist = LyricsHttp.encode(track.artist)
        if (isDocument) {
            val join = if ('?' in base) '&' else '?'
            val q = LyricsHttp.encode("${track.title} ${track.artist}".trim())
            return listOf("$base${join}q=$q&title=$title&artist=$artist")
        }
        val query =
            "?title=$title&artist=$artist&durationMs=${track.durationMs}" +
                "&sourcePackage=" + LyricsHttp.encode(track.packageName)
        return listOf("$base/v2/lyrics$query", "$base/v1/lyrics$query")
    }

    private fun parse(reply: JSONObject) =
        if (isDocument) {
            LyricsParser.parse(first(reply, "lyrics", "lrc", "lyric"))
        } else {
            LyricsParser.parseReply(
                lrc = first(reply, "lrc", "lyric", "original"),
                yrc = first(reply, "yrc"),
                translation = first(reply, "ytlrc", "tlyric", "translation", "translated"),
            )
        }

    private fun first(reply: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            when (val value = reply.opt(key)) {
                is JSONObject -> value.optString("lyric", "")
                is String -> value
                else -> null
            }?.takeIf { it.isNotBlank() }
        }

    private companion object {
        const val TAG = "HttpLyricsSource"
    }
}
