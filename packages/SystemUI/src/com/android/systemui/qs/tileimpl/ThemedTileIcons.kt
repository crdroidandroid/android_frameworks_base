/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.tileimpl

import android.content.Context
import android.content.res.ThemeEngine
import android.graphics.drawable.Drawable
import android.util.TypedValue
import com.android.internal.R as InternalR
import com.android.settingslib.R as SettingsLibR
import com.android.systemui.res.R

/** Maps tile and status bar signal icons to the drawables that themes actually ship. */
object ThemedTileIcons {

    private val WIFI_SIGNAL =
        intArrayOf(
            InternalR.drawable.ic_wifi_signal_0,
            InternalR.drawable.ic_wifi_signal_1,
            InternalR.drawable.ic_wifi_signal_2,
            InternalR.drawable.ic_wifi_signal_3,
            InternalR.drawable.ic_wifi_signal_4,
        )

    /** Returns the themed drawable for [resId], or null if the tile should load it as is. */
    @JvmStatic
    fun getDrawable(context: Context, resId: Int): Drawable? {
        val wifiLevel = wifiLevel(resId)
        if (wifiLevel >= 0) {
            val signalId = WIFI_SIGNAL[wifiLevel]
            ThemeEngine.getInstance(context)
                ?.getSystemThemeIconDrawable(context.resources.getResourceEntryName(signalId))
                ?.let { return it }
            return loadIfOverlaid(context, resId, signalId)
        }
        val fallbackId = fallbackId(resId)
        return if (fallbackId != 0) loadIfOverlaid(context, resId, fallbackId) else null
    }

    private fun loadIfOverlaid(context: Context, resId: Int, fallbackId: Int): Drawable? =
        if (isOverlaid(context, resId)) null else getOverlaidDrawable(context, fallbackId)

    /** Returns the drawable for [resId] only if an overlay replaces it. */
    fun getOverlaidDrawable(context: Context, resId: Int): Drawable? =
        if (isOverlaid(context, resId)) context.getDrawable(resId) else null

    fun isOverlaid(context: Context, resId: Int): Boolean {
        val value = TypedValue()
        context.resources.getValue(resId, value, true)
        return context.assets.apkAssets.getOrNull(value.assetCookie - 1)?.isOverlay == true
    }

    // ic_wifi_N only has four steps, the last one being full signal
    private fun wifiLevel(resId: Int): Int =
        when (resId) {
            InternalR.drawable.ic_wifi_signal_0,
            SettingsLibR.drawable.ic_wifi_0 -> 0
            InternalR.drawable.ic_wifi_signal_1,
            SettingsLibR.drawable.ic_wifi_1 -> 1
            InternalR.drawable.ic_wifi_signal_2,
            SettingsLibR.drawable.ic_wifi_2 -> 2
            InternalR.drawable.ic_wifi_signal_3 -> 3
            InternalR.drawable.ic_wifi_signal_4,
            SettingsLibR.drawable.ic_wifi_3,
            R.drawable.vd_wifi,
            R.drawable.ic_wifi_off,
            R.drawable.ic_wifi_connecting -> 4
            else -> -1
        }

    private fun fallbackId(resId: Int): Int =
        when (resId) {
            SettingsLibR.drawable.ic_wifi_0_error ->
                SettingsLibR.drawable.ic_no_internet_wifi_signal_0
            SettingsLibR.drawable.ic_wifi_1_error ->
                SettingsLibR.drawable.ic_no_internet_wifi_signal_1
            SettingsLibR.drawable.ic_wifi_2_error ->
                SettingsLibR.drawable.ic_no_internet_wifi_signal_2
            SettingsLibR.drawable.ic_wifi_3_error ->
                SettingsLibR.drawable.ic_no_internet_wifi_signal_4
            R.drawable.qs_bluetooth_icon_on,
            R.drawable.qs_bluetooth_icon_off,
            R.drawable.qs_bluetooth_icon_search,
            R.drawable.qs_bluetooth_icon_disconnected -> InternalR.drawable.ic_qs_bluetooth
            R.drawable.qs_airplane_icon_on,
            R.drawable.qs_airplane_icon_off -> InternalR.drawable.ic_qs_airplane
            R.drawable.qs_auto_rotate_icon_on,
            R.drawable.qs_auto_rotate_icon_off -> InternalR.drawable.ic_qs_auto_rotate
            R.drawable.qs_battery_saver_icon_on,
            R.drawable.qs_battery_saver_icon_off -> InternalR.drawable.ic_qs_battery_saver
            R.drawable.qs_dnd_icon_on,
            R.drawable.qs_dnd_icon_off -> InternalR.drawable.ic_qs_dnd
            R.drawable.qs_flashlight_icon_on,
            R.drawable.qs_flashlight_icon_off -> InternalR.drawable.ic_qs_flashlight
            R.drawable.qs_nightlight_icon_on,
            R.drawable.qs_nightlight_icon_off -> InternalR.drawable.ic_qs_night_display_on
            R.drawable.qs_light_dark_theme_icon_on,
            R.drawable.qs_light_dark_theme_icon_off -> InternalR.drawable.ic_qs_ui_mode_night
            R.drawable.qs_hotspot_icon_on,
            R.drawable.qs_hotspot_icon_off,
            R.drawable.qs_hotspot_icon_search -> R.drawable.ic_hotspot
            R.drawable.qs_location_icon_on,
            R.drawable.qs_location_icon_off -> R.drawable.ic_location
            R.drawable.qs_data_saver_icon_on -> R.drawable.ic_data_saver
            R.drawable.qs_data_saver_icon_off -> R.drawable.ic_data_saver_off
            R.drawable.qs_screen_record_icon_on,
            R.drawable.qs_screen_record_icon_off -> R.drawable.ic_screenrecord
            R.drawable.qs_invert_colors_icon_on,
            R.drawable.qs_invert_colors_icon_off -> R.drawable.ic_invert_colors
            R.drawable.qs_extra_dim_icon_on,
            R.drawable.qs_extra_dim_icon_off -> R.drawable.ic_reduce_bright_colors
            else -> 0
        }
}
