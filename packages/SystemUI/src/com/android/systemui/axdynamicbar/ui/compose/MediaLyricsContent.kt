/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.ui.compose

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.axdynamicbar.model.LyricLine
import com.android.systemui.axdynamicbar.shared.SpaceXxs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private fun IslandEvent.Media.positionNow(): Long {
    if (!isPlaying || positionUpdateTime <= 0L) return position
    val elapsed = (SystemClock.elapsedRealtime() - positionUpdateTime).coerceAtLeast(0L)
    return position + (elapsed * playbackSpeed.coerceAtLeast(0f)).toLong()
}

/** Index of the line being sung, waking only when the next line is due. */
@Composable
internal fun rememberLyricIndex(event: IslandEvent.Media): Int {
    val lyrics = event.lyrics
    val index by
        produceState(
            initialValue = lyrics?.indexAt(event.positionNow()) ?: -1,
            lyrics,
            event.isPlaying,
            event.position,
            event.positionUpdateTime,
            event.playbackSpeed,
        ) {
            if (lyrics == null) {
                value = -1
                return@produceState
            }
            while (true) {
                val position = event.positionNow()
                val i = lyrics.indexAt(position)
                value = i
                if (!event.isPlaying) break
                val next = lyrics.lines.getOrNull(i + 1) ?: break
                val speed = event.playbackSpeed.takeIf { it > 0f } ?: 1f
                delay(((next.timeMs - position) / speed).toLong().coerceAtLeast(16L))
            }
        }
    return index
}

private val LocalLyricsKeepScreenOn = compositionLocalOf { false }

@Composable
internal fun ProvideLyricsKeepScreenOn(enabled: StateFlow<Boolean>, content: @Composable () -> Unit) {
    val on by enabled.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalLyricsKeepScreenOn provides on, content = content)
}

/** Current and next lines for the expanded media card; the current one sweeps as it is sung. */
@Composable
internal fun MediaLyricLines(
    event: IslandEvent.Media,
    primary: Color,
    secondary: Color,
    modifier: Modifier = Modifier,
    centered: Boolean = false,
) {
    val align = if (centered) TextAlign.Center else TextAlign.Start
    val lines = event.lyrics?.lines ?: return
    if (LocalLyricsKeepScreenOn.current && event.isPlaying) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }
    val index = rememberLyricIndex(event)
    AnimatedContent(
        targetState = index,
        transitionSpec = {
            (slideInVertically { it / 2 } + fadeIn()) togetherWith
                (slideOutVertically { -it / 2 } + fadeOut())
        },
        label = "lyric_lines",
        modifier = modifier.fillMaxWidth(),
    ) { i ->
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(SpaceXxs),
            horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            val line = lines.getOrNull(i)
            val style =
                MaterialTheme.typography.bodyMedium.merge(
                    TextStyle(fontWeight = FontWeight.SemiBold, textAlign = align)
                )
            if (line == null || line.text.isBlank()) {
                Text("♪", color = primary, style = style, maxLines = 1)
            } else {
                SweptLine(event, line, lines.getOrNull(i + 1)?.timeMs, primary, style)
                line.translation?.let {
                    Text(
                        it,
                        color = secondary,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = align,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            lines.getOrNull(i + 1)?.text?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    color = secondary,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = align,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private const val UNSUNG_ALPHA = 0.45f
private const val LINE_ONLY_PER_CHAR_MS = 90L
private const val LINE_ONLY_MIN_MS = 1_200L
private const val LINE_ONLY_MAX_MS = 6_000L

private class SweepSpan(val start: Int, val end: Int, val beginMs: Long, val endMs: Long)

// Words keep their own times. A line timed as a whole sweeps at a singing pace, so a pause
// before the next line does not stretch it out.
private fun sweepSpans(text: String, line: LyricLine, nextMs: Long?): List<SweepSpan> {
    if (line.words.isEmpty()) {
        val sung =
            (text.length * LINE_ONLY_PER_CHAR_MS).coerceIn(LINE_ONLY_MIN_MS, LINE_ONLY_MAX_MS)
        val end = minOf(line.timeMs + sung, nextMs?.takeIf { it > line.timeMs } ?: Long.MAX_VALUE)
        return listOf(SweepSpan(0, text.length, line.timeMs, end))
    }
    val spans = ArrayList<SweepSpan>(line.words.size)
    var at = 0
    for (word in line.words) {
        val end = minOf(text.length, at + word.text.length)
        if (end > at) spans += SweepSpan(at, end, word.beginMs, word.endMs)
        at = end
        if (at >= text.length) break
    }
    return spans
}

/** How much of the line is sung: whole characters, then a fraction of the next one. */
private fun sungAt(spans: List<SweepSpan>, positionMs: Long): Pair<Int, Float> {
    var done = 0
    for (span in spans) {
        if (positionMs >= span.endMs) {
            done = span.end
        } else if (positionMs > span.beginMs && span.endMs > span.beginMs) {
            val exact =
                span.start +
                    (positionMs - span.beginMs).toFloat() / (span.endMs - span.beginMs) *
                        (span.end - span.start)
            val whole = exact.toInt().coerceIn(span.start, span.end)
            return whole to (exact - whole).coerceIn(0f, 1f)
        } else {
            break
        }
    }
    return done to 0f
}

private fun sungPath(layout: TextLayoutResult, done: Int, fraction: Float): Path {
    val path = Path()
    val length = layout.layoutInput.text.length
    val end = done.coerceIn(0, length)
    if (end > 0) path.addPath(layout.getPathForRange(0, end))
    if (fraction > 0f && end < length) {
        val box = layout.getBoundingBox(end)
        val slice = box.width * fraction
        val rtl = layout.getBidiRunDirection(end) == ResolvedTextDirection.Rtl
        path.addRect(
            if (rtl) Rect(box.right - slice, box.top, box.right, box.bottom)
            else Rect(box.left, box.top, box.left + slice, box.bottom)
        )
    }
    return path
}

@Composable
private fun SweptLine(
    event: IslandEvent.Media,
    line: LyricLine,
    nextMs: Long?,
    color: Color,
    style: TextStyle,
) {
    val text = if (line.words.isEmpty()) line.text else line.words.joinToString("") { it.text }
    val spans = remember(line, nextMs, text) { sweepSpans(text, line, nextMs) }
    val lineEnd = spans.maxOfOrNull { it.endMs } ?: line.timeMs
    val position = remember { mutableLongStateOf(event.positionNow()) }
    // Frames are only drawn while the line is being sung; the position is read in draw alone.
    LaunchedEffect(line, event.isPlaying, event.position, event.positionUpdateTime) {
        position.longValue = event.positionNow()
        if (!event.isPlaying) return@LaunchedEffect
        while (position.longValue < lineEnd) {
            withFrameMillis {}
            position.longValue = event.positionNow()
        }
    }
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    Box(Modifier.fillMaxWidth()) {
        Text(
            text,
            color = color.copy(alpha = color.alpha * UNSUNG_ALPHA),
            style = style,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout = it },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text,
            color = color,
            style = style,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.fillMaxWidth().drawWithContent {
                    val l = layout ?: return@drawWithContent
                    val (done, fraction) = sungAt(spans, position.longValue)
                    if (done == 0 && fraction == 0f) return@drawWithContent
                    if (done >= text.length) {
                        drawContent()
                        return@drawWithContent
                    }
                    clipPath(sungPath(l, done, fraction)) { this@drawWithContent.drawContent() }
                },
        )
    }
}
