/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.biometrics

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.UserHandle
import android.provider.Settings
import org.json.JSONException
import org.json.JSONObject

/** UDFPS icon and animation overlays chosen in the theme store. */
object UdfpsThemes {
    const val SETTING = Settings.Secure.THEME_CUSTOMIZATION_OVERLAY_PACKAGES
    const val CATEGORY_ICON = "android.theme.customization.udfps_icon"
    const val CATEGORY_ANIMATION = "android.theme.customization.udfps_animation"
    const val ICON = "udfps_icon"
    const val ANIMATION = "udfps_animation"

    class Resource(val resources: Resources, val id: Int)

    /** The drawable [name] of the overlay applied for [category], read from its own package. */
    @JvmStatic
    @JvmOverloads
    fun find(
        context: Context,
        category: String,
        name: String,
        overlays: String? = currentOverlays(context),
    ): Resource? {
        val pkg = try {
            JSONObject(overlays ?: return null).optString(category)
        } catch (e: JSONException) {
            return null
        }
        if (pkg.isEmpty()) return null
        val res = try {
            context.packageManager.getResourcesForApplication(pkg)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        val id = res.getIdentifier(name, "drawable", pkg)
        return if (id != 0) Resource(res, id) else null
    }

    @JvmStatic
    @JvmOverloads
    fun hasIcon(context: Context, overlays: String? = currentOverlays(context)): Boolean =
        find(context, CATEGORY_ICON, ICON, overlays) != null

    private fun currentOverlays(context: Context): String? =
        Settings.Secure.getStringForUser(context.contentResolver, SETTING, UserHandle.USER_CURRENT)
}
