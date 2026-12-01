/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import com.android.systemui.axdynamicbar.model.LyricLine
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal data class LyricsTrack(
    val packageName: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
)

/** [lines] null with [conclusive] false means the lookup failed and is worth retrying. */
internal class LyricsResult(val lines: List<LyricLine>?, val conclusive: Boolean) {
    companion object {
        val NONE = LyricsResult(null, true)
        val FAILED = LyricsResult(null, false)
    }
}

/** Resolves a track to timed lyrics. Makes blocking calls, so it runs off the main thread. */
internal interface LyricsSource {
    suspend fun fetch(track: LyricsTrack): LyricsResult
}

internal class HttpReply(val code: Int, val body: String?, val retryAfterSec: Int)

internal object LyricsHttp {
    private const val TIMEOUT_MS = 5_000
    private const val MAX_BODY_CHARS = 2 * 1024 * 1024
    const val USER_AGENT = "SystemUI-DynamicBarLyrics/1.0"

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun get(url: String): HttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            val code = connection.responseCode
            val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toIntOrNull() ?: -1
            val body =
                if (code in 200..299) {
                    connection.inputStream.bufferedReader().use { reader ->
                        val out = StringBuilder()
                        val buf = CharArray(8192)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            out.append(buf, 0, n)
                            if (out.length > MAX_BODY_CHARS) return HttpReply(413, null, -1)
                        }
                        out.toString()
                    }
                } else null
            return HttpReply(code, body, retryAfter)
        } finally {
            connection.disconnect()
        }
    }
}
