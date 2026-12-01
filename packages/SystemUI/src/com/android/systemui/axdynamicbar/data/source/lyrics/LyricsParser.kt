/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import android.util.Xml
import com.android.systemui.axdynamicbar.model.LyricLine
import com.android.systemui.axdynamicbar.model.LyricWord
import java.io.StringReader
import kotlin.math.abs
import kotlin.math.roundToLong
import org.xmlpull.v1.XmlPullParser

/** Parses LRC, enhanced LRC, YRC, TTML and LRCLIB lyricsfile documents into timed lines. */
internal object LyricsParser {

    private const val MAX_TRANSLATION_DELTA_MS = 1_000L
    private const val LAST_WORD_MIN_MS = 400L
    private const val LAST_WORD_PER_CHAR_MS = 80L

    private val TIME_TAG = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val WORD_TAG = Regex("<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>")
    private val OFFSET_TAG = Regex("\\[offset:\\s*([+-]?\\d+)\\s*]", RegexOption.IGNORE_CASE)
    private val YRC_LINE = Regex("^\\[(\\d+),(\\d+)](.*)")
    private val YRC_WORD = Regex("\\((\\d+),(\\d+),\\d+\\)([^(]*)")
    private val CREDIT =
        Regex(
            "(?i)^(lyricist|lyrics by|composer|composed by|arranger|written by|music|producer)" +
                "\\s*[:：].*|^(作词|作曲|编曲|制作人|演唱)\\s*[:：].*"
        )

    /** Any line or word timed document; null when it holds no timed line. */
    fun parse(text: String?): List<LyricLine>? {
        val doc = text?.trim().orEmpty()
        if (doc.isEmpty()) return null
        val lines =
            when {
                looksLikeTtml(doc) -> parseTtml(doc)
                doc.lineSequence().any { YRC_LINE.containsMatchIn(it.trim()) } &&
                    YRC_WORD.containsMatchIn(doc) -> parseYrc(doc)
                WORD_TAG.containsMatchIn(doc) -> parseEnhancedLrc(doc)
                else -> parseLrc(doc)
            }
        return finish(lines)
    }

    /** The common lyric server reply: line, word timed and translated documents. */
    fun parseReply(lrc: String?, yrc: String?, translation: String?): List<LyricLine>? {
        val lines =
            yrc?.takeIf { it.isNotBlank() }?.let { parse(it) } ?: parse(lrc) ?: return null
        val translated = translation?.let { parse(it) }.orEmpty()
        if (translated.isEmpty()) return lines
        return lines.map { line ->
            if (line.text.isEmpty()) line
            else line.copy(translation = closest(translated, line.timeMs)?.takeIf { it != line.text })
        }
    }

    /** LRCLIB's lyricsfile: an indented list of lines, each with start_ms and optional words. */
    fun parseLyricsFile(doc: String?): List<LyricLine>? {
        if (doc.isNullOrBlank() || !doc.contains("start_ms:")) return null
        class Piece(val text: String) {
            var begin = -1L
            var end = -1L
            val words = ArrayList<Piece>()
        }
        val lines = ArrayList<LyricLine>()
        var line: Piece? = null
        var word: Piece? = null
        var inWords = false
        var lineIndent = -1

        fun endWord() {
            val w = word ?: return
            if (w.text.isNotEmpty() && w.begin >= 0) line?.words?.add(w)
            word = null
        }
        fun endLine() {
            endWord()
            val l = line ?: return
            line = null
            if (l.begin < 0 || l.text.isEmpty()) return
            val words =
                l.words.mapIndexed { i, w ->
                    val end =
                        if (w.end >= w.begin) w.end
                        else l.words.getOrNull(i + 1)?.begin ?: maxOf(l.end, w.begin)
                    LyricWord(w.begin, end, w.text)
                }
            lines += LyricLine(l.begin, l.text, words)
        }

        for (raw in doc.lineSequence()) {
            val stripped = raw.trim()
            if (stripped.isEmpty() || stripped.startsWith("#")) continue
            val indent = raw.length - raw.trimStart(' ').length
            when {
                stripped.startsWith("plain:") || stripped.startsWith("metadata:") ||
                    stripped.startsWith("version:") -> inWords = false
                stripped.startsWith("- text:") -> {
                    val value = unquote(stripped.removePrefix("- text:").trim())
                    if (!inWords || indent <= lineIndent) {
                        endLine()
                        line = Piece(value)
                        lineIndent = indent
                        inWords = false
                    } else {
                        endWord()
                        word = Piece(value)
                    }
                }
                stripped.startsWith("words:") -> inWords = true
                stripped.startsWith("start_ms:") -> {
                    val t = millis(stripped.removePrefix("start_ms:"))
                    (word ?: line)?.begin = t
                }
                stripped.startsWith("end_ms:") -> {
                    val t = millis(stripped.removePrefix("end_ms:"))
                    (word ?: line)?.end = t
                }
            }
        }
        endLine()
        return finish(lines)
    }

    private fun finish(lines: List<LyricLine>): List<LyricLine>? {
        val sorted =
            lines
                .map { if (it.words.isEmpty()) it else it.copy(words = onSongClock(it.words, it.timeMs)) }
                .sortedBy { it.timeMs }
                .distinctBy { it.timeMs }
                .dropWhile { it.text.isEmpty() }
        return sorted.takeIf { it.isNotEmpty() }
    }

    // Some sources time words from the start of their line rather than of the song.
    private fun onSongClock(words: List<LyricWord>, lineMs: Long): List<LyricWord> {
        if (lineMs <= 0L) return words
        val first = words.minOf { it.beginMs }
        if (first + 1_000L >= lineMs) return words
        return words.map { it.copy(beginMs = it.beginMs + lineMs, endMs = it.endMs + lineMs) }
    }

    private fun closest(lines: List<LyricLine>, timeMs: Long): String? =
        lines
            .minByOrNull { abs(it.timeMs - timeMs) }
            ?.takeIf { abs(it.timeMs - timeMs) <= MAX_TRANSLATION_DELTA_MS && it.text.isNotEmpty() }
            ?.text

    private fun offsetOf(doc: String): Long =
        OFFSET_TAG.find(doc)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    private fun tagMs(match: MatchResult, offset: Long): Long {
        val (min, sec, frac) = match.destructured
        val seconds = sec.toLong()
        if (seconds >= 60) return -1
        val ms = if (frac.isEmpty()) 0L else (frac + "00").take(3).toLong()
        // A positive offset shows the lyrics sooner.
        return (min.toLong() * 60_000L + seconds * 1_000L + ms - offset).coerceAtLeast(0L)
    }

    private fun cueText(text: String): String {
        val t = text.trim()
        return if (CREDIT.matches(t)) "" else t
    }

    // Line times at the very start of a line, and where its text begins.
    private fun leadingTags(raw: String, offset: Long): Pair<List<Long>, Int> {
        val times = ArrayList<Long>()
        var at = 0
        while (true) {
            val m = TIME_TAG.find(raw, at) ?: break
            if (m.range.first != at) break
            tagMs(m, offset).takeIf { it >= 0 }?.let { times += it }
            at = m.range.last + 1
        }
        return times to at
    }

    private fun parseLrc(doc: String): List<LyricLine> {
        val offset = offsetOf(doc)
        val lines = ArrayList<LyricLine>()
        for (raw in doc.lineSequence()) {
            val (times, start) = leadingTags(raw.trim(), offset)
            if (times.isEmpty()) continue
            val body = raw.trim().substring(start)
            val text = cueText(body)
            if (text.isEmpty() && body.isNotBlank()) continue
            times.forEach { lines += LyricLine(it, text) }
        }
        return lines
    }

    private fun parseEnhancedLrc(doc: String): List<LyricLine> {
        val offset = offsetOf(doc)
        class Built(val time: Long, val text: String, val words: MutableList<LyricWord>)
        val built = ArrayList<Built>()
        for (raw in doc.lineSequence()) {
            val trimmed = raw.trim()
            val (times, start) = leadingTags(trimmed, offset)
            if (times.isEmpty()) continue
            val body = trimmed.substring(start)
            val words = ArrayList<LyricWord>()
            val text = StringBuilder()
            var cursor = 0
            var openBegin = times[0]
            for (m in WORD_TAG.findAll(body)) {
                val before = body.substring(cursor, m.range.first)
                if (before.isNotEmpty()) {
                    words += LyricWord(openBegin, -1, before)
                    text.append(before)
                }
                openBegin = tagMs(m, offset).takeIf { it >= 0 } ?: openBegin
                cursor = m.range.last + 1
            }
            val tail = body.substring(cursor)
            if (tail.isNotEmpty()) {
                words += LyricWord(openBegin, -1, tail)
                text.append(tail)
            }
            val lineText = cueText(text.toString())
            if (lineText.isEmpty()) {
                if (body.isBlank()) times.forEach { built += Built(it, "", ArrayList()) }
                continue
            }
            for (i in 0 until words.size - 1) {
                val next = words[i + 1].beginMs
                words[i] = words[i].copy(endMs = maxOf(next, words[i].beginMs))
            }
            times.forEach { built += Built(it, text.toString().trim(), ArrayList(words)) }
        }
        built.sortBy { it.time }
        return built.mapIndexed { i, line ->
            val words = line.words
            if (words.isNotEmpty()) {
                val last = words.last()
                val nextLine = built.getOrNull(i + 1)?.time
                val end =
                    if (nextLine != null && nextLine > last.beginMs) nextLine
                    else last.beginMs + maxOf(LAST_WORD_MIN_MS, last.text.length * LAST_WORD_PER_CHAR_MS)
                words[words.size - 1] = last.copy(endMs = end)
            }
            LyricLine(line.time, line.text, words)
        }
    }

    private fun parseYrc(doc: String): List<LyricLine> {
        val lines = ArrayList<LyricLine>()
        for (raw in doc.lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val m = YRC_LINE.find(trimmed) ?: continue
            val begin = m.groupValues[1].toLongOrNull() ?: continue
            val words =
                YRC_WORD.findAll(m.groupValues[3])
                    .mapNotNull { w ->
                        val b = w.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                        val d = w.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                        w.groupValues[3].takeIf { it.isNotEmpty() }?.let { LyricWord(b, b + d, it) }
                    }
                    .sortedBy { it.beginMs }
                    .toList()
            val text = words.joinToString("") { it.text }
            if (cueText(text).isEmpty()) continue
            lines += LyricLine(begin, text.trim(), words)
        }
        return lines
    }

    private fun looksLikeTtml(doc: String): Boolean =
        doc.contains("<tt ") || doc.contains("<tt>") || doc.contains("<p ") || doc.contains("<p>")

    private class TtmlPiece(val text: String, val begin: Long, val end: Long)

    private fun parseTtml(doc: String): List<LyricLine> {
        val lines = ArrayList<LyricLine>()
        try {
            val parser = Xml.newPullParser()
            runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) }
            parser.setInput(StringReader(doc))
            var pieces: MutableList<TtmlPiece>? = null
            var span: StringBuilder? = null
            val gap = StringBuilder()
            var pBegin = -1L
            var pEnd = -1L
            var sBegin = -1L
            var sEnd = -1L
            var pDepth = 0
            var sDepth = 0
            var skip = false

            fun flushGap() {
                if (gap.isNotEmpty()) pieces?.add(TtmlPiece(gap.toString(), -1, -1))
                gap.setLength(0)
            }

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG ->
                        when (parser.name) {
                            "p" -> {
                                if (pDepth == 0) {
                                    pieces = ArrayList()
                                    gap.setLength(0)
                                    pBegin = timeAttr(parser, "begin")
                                    pEnd = timeAttr(parser, "end")
                                    skip = isBackground(parser)
                                }
                                pDepth++
                            }
                            "span" ->
                                if (pDepth > 0 && !skip) {
                                    if (sDepth == 0) {
                                        flushGap()
                                        span = StringBuilder()
                                        sBegin = timeAttr(parser, "begin")
                                        sEnd = timeAttr(parser, "end")
                                    }
                                    sDepth++
                                }
                            "br" ->
                                if (pDepth > 0 && !skip) {
                                    val target = if (sDepth > 0) span else gap
                                    if (target != null && target.isNotEmpty() &&
                                        !target.last().isWhitespace()
                                    ) {
                                        target.append(' ')
                                    }
                                }
                        }
                    XmlPullParser.TEXT ->
                        if (pDepth > 0 && !skip) {
                            (if (sDepth > 0) span else gap)?.append(parser.text.orEmpty())
                        }
                    XmlPullParser.END_TAG ->
                        when (parser.name) {
                            "span" ->
                                if (sDepth > 0 && --sDepth == 0) {
                                    span?.takeIf { it.isNotEmpty() }?.let {
                                        pieces?.add(TtmlPiece(it.toString(), sBegin, sEnd))
                                    }
                                    span = null
                                }
                            "p" ->
                                if (pDepth > 0 && --pDepth == 0 && !skip) {
                                    flushGap()
                                    ttmlLine(pieces.orEmpty(), pBegin, pEnd)?.let { lines += it }
                                }
                        }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return lines
    }

    // Untimed text between spans (usually spaces) runs from the previous word to the next.
    private fun ttmlLine(pieces: List<TtmlPiece>, pBegin: Long, pEnd: Long): LyricLine? {
        if (pieces.isEmpty()) return null
        val texts = pieces.map { it.text }
        val begins = pieces.map { it.begin }
        val ends = pieces.map { it.end }
        val words = ArrayList<LyricWord>()
        for (i in texts.indices) {
            var begin = begins[i]
            var end = ends[i]
            if (begin < 0) {
                begin = (i - 1 downTo 0).map { ends[it] }.firstOrNull { it >= 0 } ?: pBegin
                end = (i + 1 until texts.size).map { begins[it] }.firstOrNull { it >= begin }
                    ?: if (pEnd >= 0) pEnd else begin
            }
            if (end < begin) end = if (pEnd >= begin) pEnd else begin
            if (texts[i].isNotEmpty()) words += LyricWord(begin.coerceAtLeast(0), end, texts[i])
        }
        val text = words.joinToString("") { it.text }
        if (cueText(text).isEmpty() || words.isEmpty()) return null
        val begin = if (pBegin >= 0) pBegin else words.first().beginMs
        return LyricLine(begin, text.trim(), words)
    }

    private fun isBackground(parser: XmlPullParser): Boolean =
        (0 until parser.attributeCount).any { i ->
            val local = parser.getAttributeName(i)?.substringAfterLast(':')
            (local == "role" || local == "songPart") &&
                parser.getAttributeValue(i)?.lowercase()?.let { "background" in it || "bg" in it } == true
        }

    private fun timeAttr(parser: XmlPullParser, name: String): Long {
        val value =
            parser.getAttributeValue(null, name)
                ?: (0 until parser.attributeCount)
                    .firstOrNull { i ->
                        parser.getAttributeName(i).let { it == name || it?.endsWith(":$name") == true }
                    }
                    ?.let { parser.getAttributeValue(it) }
        return clockMs(value)
    }

    private fun clockMs(raw: String?): Long {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return -1
        return try {
            when {
                v.endsWith("ms") && ':' !in v -> v.dropLast(2).trim().toLong()
                v.endsWith("s") && ':' !in v -> (v.dropLast(1).trim().toDouble() * 1000).roundToLong()
                else -> {
                    val parts = v.split(':')
                    val (h, m, s) =
                        when (parts.size) {
                            3 -> Triple(parts[0].toLong(), parts[1].toLong(), parts[2].toDouble())
                            2 -> Triple(0L, parts[0].toLong(), parts[1].toDouble())
                            1 -> Triple(0L, 0L, parts[0].toDouble())
                            else -> return -1
                        }
                    if (h < 0 || m < 0 || s < 0) -1
                    else h * 3_600_000L + m * 60_000L + (s * 1000).roundToLong()
                }
            }
        } catch (_: NumberFormatException) {
            -1
        }
    }

    private fun millis(value: String): Long =
        unquote(value.trim()).substringBefore('.').toLongOrNull() ?: -1

    private fun unquote(value: String): String =
        when {
            value.length >= 2 && value.first() == '\'' && value.last() == '\'' ->
                value.substring(1, value.length - 1).replace("''", "'")
            value.length >= 2 && value.first() == '"' && value.last() == '"' ->
                value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\n", "\n")
            else -> value
        }
}
