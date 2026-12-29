/*
 * Copyright (C) 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.connectivity

import android.content.Context
import android.content.res.ThemeEngine
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import com.android.internal.R as InternalR
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.qs.tileimpl.ThemedTileIcons
import com.android.systemui.res.R
import com.android.systemui.statusbar.core.NewStatusBarIcons
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object ThemeIconController {

    private val SIGNAL_4BAR_ICONS = intArrayOf(
        InternalR.drawable.ic_signal_cellular_0_4_bar,
        InternalR.drawable.ic_signal_cellular_1_4_bar,
        InternalR.drawable.ic_signal_cellular_2_4_bar,
        InternalR.drawable.ic_signal_cellular_3_4_bar,
        InternalR.drawable.ic_signal_cellular_4_4_bar,
    )

    private val SIGNAL_5BAR_ICONS = intArrayOf(
        InternalR.drawable.ic_signal_cellular_0_5_bar,
        InternalR.drawable.ic_signal_cellular_1_5_bar,
        InternalR.drawable.ic_signal_cellular_2_5_bar,
        InternalR.drawable.ic_signal_cellular_3_5_bar,
        InternalR.drawable.ic_signal_cellular_4_5_bar,
        InternalR.drawable.ic_signal_cellular_5_5_bar,
    )

    private val _themeVersion = MutableStateFlow(0L)
    val themeVersion: StateFlow<Long> = _themeVersion.asStateFlow()

    private val refreshCallbacks = CopyOnWriteArrayList<Runnable>()

    @JvmStatic
    fun registerRefreshCallback(callback: Runnable) {
        refreshCallbacks.add(callback)
    }

    @JvmStatic
    fun unregisterRefreshCallback(callback: Runnable) {
        refreshCallbacks.remove(callback)
    }

    @JvmStatic
    fun onThemeChanged(tiles: Collection<com.android.systemui.plugins.qs.QSTile>) {
        QSTileImpl.ResourceIcon.clearCache()
        for (tile in tiles) {
            tile.refreshState()
        }

        _themeVersion.value++

        for (cb in refreshCallbacks) {
            cb.run()
        }
    }

    @JvmStatic
    fun getThemedSignalIcon(context: Context, level: Int, numLevels: Int): Drawable? {
        val icons = if (numLevels > 5) SIGNAL_5BAR_ICONS else SIGNAL_4BAR_ICONS
        val resId = icons.getOrNull(level) ?: return null
        val d =
            ThemeEngine.getInstance(context)
                ?.getSystemThemeIconDrawable(context.resources.getResourceEntryName(resId))
                ?: ThemedTileIcons.getOverlaidDrawable(context, resId)
                ?: return null
        return scaleDrawable(context, d, getSignalIconSize(context))
    }

    @JvmStatic
    fun hasThemedSignalIcons(context: Context): Boolean {
        val resId = SIGNAL_4BAR_ICONS[0]
        val name = context.resources.getResourceEntryName(resId)
        return ThemeEngine.getInstance(context)?.isTargetedResource(name) == true ||
            ThemedTileIcons.isOverlaid(context, resId)
    }

    @JvmStatic
    fun getThemedWifiIcon(context: Context, resId: Int): Drawable? {
        val d = ThemedTileIcons.getDrawable(context, resId) ?: return null
        return scaleDrawable(context, d, getWifiIconSize(context))
    }

    @JvmStatic
    fun applyThemedSignalIcon(
        context: Context, iconView: ImageView, parentGroup: android.view.ViewGroup,
        level: Int, numLevels: Int, fallback: Runnable
    ) {
        val themed = getThemedSignalIcon(context, level, numLevels)
        if (themed != null) {
            iconView.setImageDrawable(themed)
        } else {
            fallback.run()
        }
        parentGroup.invalidate()
    }

    private fun getSignalIconSize(context: Context): IconSize {
        if (NewStatusBarIcons.isEnabled) {
            return getIconSize(
                context,
                R.dimen.status_bar_signal_overlay_width,
                R.dimen.status_bar_signal_overlay_height,
            )
        }
        val size = context.resources.getDimensionPixelSize(R.dimen.status_bar_mobile_signal_size)
        return IconSize(size, size)
    }

    private fun getWifiIconSize(context: Context): IconSize {
        if (NewStatusBarIcons.isEnabled) {
            return getIconSize(
                context,
                R.dimen.status_bar_wifi_overlay_width,
                R.dimen.status_bar_wifi_overlay_height,
            )
        }
        val size = context.resources.getDimensionPixelSize(R.dimen.status_bar_wifi_signal_size)
        return IconSize(size, size)
    }

    private fun getIconSize(context: Context, widthRes: Int, heightRes: Int): IconSize =
        IconSize(
            context.resources.getDimensionPixelSize(widthRes),
            context.resources.getDimensionPixelSize(heightRes),
        )

    private fun scaleDrawable(context: Context, d: Drawable, size: IconSize): Drawable {
        val width = size.width.coerceAtLeast(1)
        val height = size.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val intrinsicWidth = if (d.intrinsicWidth > 0) d.intrinsicWidth else width
        val intrinsicHeight = if (d.intrinsicHeight > 0) d.intrinsicHeight else height
        val scale = min(width.toFloat() / intrinsicWidth, height.toFloat() / intrinsicHeight)
        val scaledWidth = (intrinsicWidth * scale).roundToInt().coerceIn(1, width)
        val scaledHeight = (intrinsicHeight * scale).roundToInt().coerceIn(1, height)
        val left = (width - scaledWidth) / 2
        val top = (height - scaledHeight) / 2
        val oldBounds = Rect(d.bounds)
        d.setBounds(left, top, left + scaledWidth, top + scaledHeight)
        d.draw(canvas)
        d.setBounds(oldBounds)
        return BitmapDrawable(context.resources, bitmap.trimTransparentPadding())
    }

    private fun Bitmap.trimTransparentPadding(): Bitmap {
        val bounds = findOpaqueBounds() ?: return this
        if (
            bounds.left == 0 &&
                bounds.top == 0 &&
                bounds.right == width &&
                bounds.bottom == height
        ) {
            return this
        }
        return Bitmap.createBitmap(
            this,
            bounds.left,
            bounds.top,
            bounds.width(),
            bounds.height(),
        )
    }

    private fun Bitmap.findOpaqueBounds(): Rect? {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        val pixels = IntArray(width)
        for (y in 0 until height) {
            getPixels(pixels, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                if ((pixels[x] ushr 24) == 0) {
                    continue
                }
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        if (right < left || bottom < top) {
            return null
        }
        return Rect(left, top, right + 1, bottom + 1)
    }

    private data class IconSize(val width: Int, val height: Int)
}
