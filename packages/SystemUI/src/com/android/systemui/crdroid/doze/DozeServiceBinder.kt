/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.crdroid.doze

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import java.util.concurrent.Executor
import javax.inject.Inject

/**
 * Keeps the crDroid doze sensor service (tilt, pick-up, hand wave and pocket gestures) alive.
 *
 * The service lives in crDroidSettings, inside the Settings process. On its own it is a plain
 * started service, so the Settings process falls into the cached state once its UI is gone and
 * the cached app freezer suspends it: sensor events then go unhandled. Binding to it from
 * SystemUI, a persistent process, keeps the Settings process out of the cached state.
 *
 * We only bind while at least one gesture is enabled (and always-on display is off, as the
 * service is not used then), so the Settings process can still be frozen when the gestures are
 * not in use.
 */
@SysUISingleton
class DozeServiceBinder
@Inject
constructor(
    @Application private val context: Context,
    @Background private val bgExecutor: Executor,
    @Background private val bgHandler: Handler,
    private val userTracker: UserTracker,
) : CoreStartable {

    // Only accessed on the background executor/handler
    private var boundUser: Int = UserHandle.USER_NULL

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (DEBUG) Log.d(TAG, "Connected to $name")
            }

            override fun onServiceDisconnected(name: ComponentName) {
                // The Settings process died; the binding stays and the service is recreated.
                if (DEBUG) Log.d(TAG, "Disconnected from $name")
            }

            override fun onBindingDied(name: ComponentName) {
                // E.g. Settings was force-stopped or updated: the binding is gone for good.
                Log.w(TAG, "Binding to $name died, rebinding if still needed")
                bgExecutor.execute {
                    unbind()
                    update()
                }
            }
        }

    private val settingsObserver =
        object : ContentObserver(bgHandler) {
            override fun onChange(selfChange: Boolean) {
                update()
            }
        }

    private val userCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                bgExecutor.execute {
                    unbind()
                    update()
                }
            }
        }

    override fun start() {
        if (!hasDozeSensors()) {
            if (DEBUG) Log.d(TAG, "No doze sensors on this device")
            return
        }
        val resolver = context.contentResolver
        for (key in OBSERVED_KEYS) {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                settingsObserver,
                UserHandle.USER_ALL,
            )
        }
        userTracker.addCallback(userCallback, bgExecutor)
        bgExecutor.execute { update() }
    }

    private fun update() {
        val user = userTracker.userId
        val wanted = isServiceNeeded(user)
        if (wanted && boundUser != user) {
            unbind()
            bind(user)
        } else if (!wanted) {
            unbind()
        }
    }

    private fun bind(user: Int) {
        val intent = Intent().setComponent(DOZE_SERVICE)
        val bound =
            try {
                context.bindServiceAsUser(
                    intent,
                    connection,
                    Context.BIND_AUTO_CREATE,
                    UserHandle.of(user),
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "Not allowed to bind to $DOZE_SERVICE", e)
                false
            }
        if (bound) {
            boundUser = user
            if (DEBUG) Log.d(TAG, "Bound to doze service for user $user")
        } else {
            Log.w(TAG, "Unable to bind to $DOZE_SERVICE")
            // bindService() may still hold a reference on failure
            try {
                context.unbindService(connection)
            } catch (e: IllegalArgumentException) {
                // Nothing was registered
            }
        }
    }

    private fun unbind() {
        if (boundUser == UserHandle.USER_NULL) return
        try {
            context.unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Not bound anymore
        }
        if (DEBUG) Log.d(TAG, "Unbound from doze service for user $boundUser")
        boundUser = UserHandle.USER_NULL
    }

    /** Mirrors Utils.enableService() in crDroidSettings. */
    private fun isServiceNeeded(user: Int): Boolean {
        val res = context.resources
        val alwaysOn =
            getInt(
                Settings.Secure.DOZE_ALWAYS_ON,
                res.getBoolean(com.android.internal.R.bool.config_dozeAlwaysOnEnabled),
                user,
            )
        if (alwaysOn) return false
        return getInt(Settings.Secure.DOZE_TILT_GESTURE, false, user) ||
            getInt(
                Settings.Secure.DOZE_PICK_UP_GESTURE,
                res.getBoolean(com.android.internal.R.bool.config_dozePickupGestureEnabled),
                user,
            ) ||
            getInt(Settings.Secure.DOZE_HANDWAVE_GESTURE, false, user) ||
            getInt(Settings.Secure.DOZE_POCKET_GESTURE, false, user)
    }

    private fun getInt(key: String, def: Boolean, user: Int): Boolean =
        Settings.Secure.getIntForUser(context.contentResolver, key, if (def) 1 else 0, user) != 0

    /** Mirrors the sensor availability checks in crDroidSettings' doze Utils. */
    private fun hasDozeSensors(): Boolean {
        val res = context.resources
        return res.getBoolean(com.android.internal.R.bool.config_dozePulseTilt) ||
            res.getBoolean(com.android.internal.R.bool.config_dozePulsePickup) ||
            (res.getBoolean(R.bool.doze_proximity_check_before_pulse) &&
                res.getBoolean(com.android.internal.R.bool.config_dozePulseProximity))
    }

    companion object {
        private const val TAG = "DozeServiceBinder"
        private const val DEBUG = false

        private val DOZE_SERVICE =
            ComponentName(
                "com.android.settings",
                "com.crdroid.settings.fragments.ui.doze.DozeService",
            )

        private val OBSERVED_KEYS =
            arrayOf(
                Settings.Secure.DOZE_ALWAYS_ON,
                Settings.Secure.DOZE_TILT_GESTURE,
                Settings.Secure.DOZE_PICK_UP_GESTURE,
                Settings.Secure.DOZE_HANDWAVE_GESTURE,
                Settings.Secure.DOZE_POCKET_GESTURE,
            )
    }
}
