/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.shared

import android.app.ActivityManager
import android.graphics.Canvas
import android.os.SystemProperties
import android.view.CrossWindowBlurListeners
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.systemui.res.R
import java.util.function.Consumer
import kotlin.math.roundToInt

internal object IslandBlurDefaults {
    private const val TINT_ALPHA = 0.54f

    val HighlightWidth: Dp = 1.dp

    @Composable
    fun tintColor(): Color =
        colorResource(
                if (isSystemInDarkTheme()) android.R.color.system_accent2_800
                else android.R.color.system_accent2_50
            )
            .copy(alpha = TINT_ALPHA)

    /** Rim lit from above: bright along the top edge, fading toward the bottom. */
    @Composable
    fun highlightBrush(): Brush {
        val dark = isSystemInDarkTheme()
        return Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (dark) 0.20f else 0.70f),
                Color.White.copy(alpha = if (dark) 0.04f else 0.15f),
            )
        )
    }
}

private val blurCapable =
    CrossWindowBlurListeners.CROSS_WINDOW_BLUR_SUPPORTED &&
        ActivityManager.isHighEndGfx() &&
        !SystemProperties.getBoolean("persist.sysui.disableBlur", false)

@Composable
private fun rememberCrossWindowBlurEnabled(): Boolean {
    val context = LocalContext.current
    var enabled by remember {
        mutableStateOf(blurCapable && CrossWindowBlurListeners.getInstance().isCrossWindowBlurEnabled)
    }
    DisposableEffect(context) {
        val wm = if (blurCapable) context.getSystemService(WindowManager::class.java) else null
        val listener = Consumer<Boolean> { enabled = it }
        wm?.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        onDispose { wm?.removeCrossWindowBlurEnabledListener(listener) }
    }
    return blurCapable && enabled
}

/**
 * Cross-window blur behind the node, tinted with [tintColor]. [fallbackColor] is painted wherever
 * the platform won't blur.
 */
@Composable
internal fun Modifier.islandBlurBackground(
    enabled: Boolean,
    fallbackColor: Color,
    tintColor: Color,
    cornerRadius: Dp,
    alpha: Float = 1f,
    highlight: Brush? = null,
    highlightWidth: Dp = IslandBlurDefaults.HighlightWidth,
): Modifier {
    val view = LocalView.current
    val blurEnabled = rememberCrossWindowBlurEnabled() && enabled
    val blurRadius =
        LocalContext.current.resources.getDimensionPixelSize(R.dimen.max_shade_window_blur_radius)
    val layer = remember(view) { IslandBlurLayer(view) }
    DisposableEffect(layer) { onDispose(layer::release) }
    val tint = tintColor.toArgb()
    val surfaceAlpha = alpha.coerceIn(0f, 1f)

    return drawWithContent {
        val corner = cornerRadius.toPx()
        var drewBlur = false
        if (blurEnabled && surfaceAlpha > 0f) {
            drawIntoCanvas {
                drewBlur =
                    layer.draw(
                        it.nativeCanvas,
                        size.width.roundToInt(),
                        size.height.roundToInt(),
                        corner,
                        blurRadius,
                        tint,
                        (surfaceAlpha * 255).roundToInt(),
                    )
            }
        }
        if (!drewBlur) {
            layer.hide()
            if (surfaceAlpha > 0f) {
                drawRoundRect(fallbackColor, cornerRadius = CornerRadius(corner), alpha = surfaceAlpha)
            }
        }
        drawContent()
        val stroke = highlightWidth.toPx()
        if (highlight != null && surfaceAlpha > 0f && stroke > 0f) {
            val inset = stroke / 2f
            drawRoundRect(
                brush = highlight,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                cornerRadius = CornerRadius((corner - inset).coerceAtLeast(0f)),
                style = Stroke(width = stroke),
                alpha = surfaceAlpha,
            )
        }
    }
}

/** One blur region of [view]'s window, kept in step with the alpha of the views above it. */
private class IslandBlurLayer(private val view: View) {
    private var drawable: BackgroundBlurDrawable? = null
    private var requestedAlpha = 0
    private var hostAlpha = 1f
    private var observer: ViewTreeObserver? = null
    private val preDrawListener =
        ViewTreeObserver.OnPreDrawListener {
            syncHostAlpha()
            true
        }

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        corner: Float,
        blurRadius: Int,
        color: Int,
        alpha: Int,
    ): Boolean {
        if (!canvas.isHardwareAccelerated || width <= 0 || height <= 0 || blurRadius <= 0) {
            return false
        }
        val d =
            drawable
                ?: view.viewRootImpl?.createBackgroundBlurDrawable()?.also { drawable = it }
                ?: return false
        requestedAlpha = alpha
        d.setVisible(true, false)
        d.setBlurRadius(blurRadius)
        d.setColor(color)
        d.setBounds(0, 0, width, height)
        d.setCornerRadius(corner)
        // Record at full strength so the region keeps its position while a parent is faded out.
        d.alpha = alpha
        d.draw(canvas)
        hostAlpha = computeHostAlpha()
        d.alpha = (alpha * hostAlpha).roundToInt()
        observe()
        return true
    }

    fun hide() {
        drawable?.let {
            it.alpha = 0
            it.setVisible(false, false)
        }
        stopObserving()
    }

    fun release() {
        hide()
        drawable = null
    }

    private fun syncHostAlpha() {
        val d = drawable ?: return
        val alpha = computeHostAlpha()
        if (alpha != hostAlpha) {
            hostAlpha = alpha
            d.alpha = (requestedAlpha * alpha).roundToInt()
        }
    }

    private fun computeHostAlpha(): Float {
        if (!view.isAttachedToWindow) return 0f
        var alpha = 1f
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return 0f
            alpha *= current.alpha * current.transitionAlpha
            current = current.parent as? View
        }
        return if (alpha.isFinite()) alpha.coerceIn(0f, 1f) else 0f
    }

    private fun observe() {
        if (observer != null) return
        observer = view.viewTreeObserver.also { it.addOnPreDrawListener(preDrawListener) }
    }

    private fun stopObserving() {
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDrawListener)
        observer = null
    }
}
