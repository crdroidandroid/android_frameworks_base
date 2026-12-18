/*
 * Copyright (C) 2025 The AxionAOSP Project
 *           (C) 2026 crDroid Android Project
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
package com.android.systemui.pulse

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.IBinder
import android.os.IRemoteCallback
import android.os.RemoteException
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.window.InputTransferToken
import com.android.internal.statusbar.LetterboxDetails
import com.android.internal.view.AppearanceRegion
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.media.MediaSessionManager
import com.android.systemui.statusbar.CommandQueue
import com.android.systemui.util.ScrimUtils
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@SysUISingleton
class PulseViewController @Inject constructor(
    private val context: Context,
    private val commandQueue: CommandQueue
) : PulseAudioDataProcessor.DataListener,
    MediaSessionManager.MediaDataListener,
    ScrimUtils.ScrimEventListener {

    private val mainScope = MainScope()
    private var listenersRegistered = false

    private var isMediaPlaying = false
    private var bouncerShowingOrKeyguardDismissing = false
    private var keyguardShowing = false
    private var isDozing = false
    private var isScreenOff = false
    private var mediaColor: Int? = null

    private var navHost: SurfaceControlViewHost? = null
    private var navView: PulseView? = null
    private var navHostCallback: IRemoteCallback? = null
    private var navHostVisible = false
    private var navBarRequestedVisible = true
    private var navBarTransientShown = false

    private val navHostDeathRecipient = IBinder.DeathRecipient {
        mainScope.launch { releaseNavbarHost() }
    }

    private val settingsRepository: PulseSettingsRepository =
        PulseSettingsRepository(context)

    private val view: PulseView =
        PulseView(context)

    private val audioProcessor: PulseAudioDataProcessor =
        PulseAudioDataProcessor(context).apply {
            setDataListener(this@PulseViewController)
        }

    private val bassHaptics: PulseBassHaptics =
        PulseBassHaptics(context)

    private val commandQueueCallbacks = object : CommandQueue.Callbacks {
        override fun onSystemBarAttributesChanged(
            displayId: Int,
            appearance: Int,
            appearanceRegions: Array<AppearanceRegion>,
            navbarColorManagedByIme: Boolean,
            behavior: Int,
            requestedVisibleTypes: Int,
            packageName: String,
            letterboxDetails: Array<LetterboxDetails>,
        ) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            navBarRequestedVisible =
                requestedVisibleTypes and WindowInsets.Type.navigationBars() != 0
            updateState()
        }

        override fun showTransient(displayId: Int, types: Int, isGestureOnSystemBar: Boolean) {
            if (isNavBarTransient(displayId, types)) {
                navBarTransientShown = true
                updateState()
            }
        }

        override fun abortTransient(displayId: Int, types: Int) {
            if (isNavBarTransient(displayId, types)) {
                navBarTransientShown = false
                updateState()
            }
        }

        private fun isNavBarTransient(displayId: Int, types: Int): Boolean =
            displayId == Display.DEFAULT_DISPLAY &&
                types and WindowInsets.Type.navigationBars() != 0
    }

    val pulseEnabled: Boolean
        get() = settingsRepository.isPulseEnabled()

    val navbarEnabled: Boolean
        get() = settingsRepository.isNavbarPulseEnabled()

    val ambientEnabled: Boolean
        get() = settingsRepository.isPulseAmbientEnabled()

    private val isCollapsed: Boolean
        get() = ScrimUtils.get().isPanelFullyCollapsed()

    private val hapticsMode: Int
        get() = settingsRepository.getPulseHapticsMode()

    var pulseRunning: Boolean = false
        set(value) {
            if (value == field) return
            field = value
            updatePulse(value)
        }

    var navPulseRunning: Boolean = false
        set(value) {
            if (value == field) return
            field = value
            updateNavPulse(value)
        }

    init {
        INSTANCE = this

        view.initialize(settingsRepository)
        settingsRepository.setOnSettingsChangedListener { onSettingsChanged() }
        settingsRepository.startObserving()
        commandQueue.addCallback(commandQueueCallbacks)
        onSettingsChanged()
    }

    fun getPulseView(): PulseView = view

    private fun updateState() {
        pulseRunning = pulseEnabled
                && isMediaPlaying
                && !bouncerShowingOrKeyguardDismissing
                && isCollapsed
                && !isScreenOff
                && ((keyguardShowing && !isDozing)
                || (isDozing && ambientEnabled))

        navPulseRunning = navbarEnabled
                && isMediaPlaying
                && !isScreenOff
                && !isDozing
                && navHost != null
                && navHostVisible
                && (navBarRequestedVisible || navBarTransientShown)
                && !(pulseEnabled && keyguardShowing)
    }

    private fun onSettingsChanged() {
        val enabled = settingsRepository.isAnyPulseEnabled()
        if (enabled && !listenersRegistered) {
            ScrimUtils.get().addListener(this)
            MediaSessionManager.get().addListener(this)
            listenersRegistered = true
        } else if (!enabled && listenersRegistered) {
            ScrimUtils.get().removeListener(this)
            MediaSessionManager.get().removeListener(this)
            listenersRegistered = false
        }
        updateState()
        // Force update
        updatePulse(pulseRunning)
        updateNavPulse(navPulseRunning)
    }

    private fun updatePulse(show: Boolean) {
        mainScope.launch {
            view.setVisibility(show)
            updateCapture()
        }
    }

    private fun updateNavPulse(show: Boolean) {
        mainScope.launch {
            val callback = navHostCallback
            navView?.let { v ->
                v.animate().cancel()
                if (show) {
                    notifyNavHostRunning(callback, true)
                    v.alpha = 0f
                    v.setVisibility(true)
                    v.animate().alpha(1f).setDuration(NAV_FADE_DURATION).start()
                } else if (v.visibility == View.VISIBLE) {
                    v.animate().alpha(0f).setDuration(NAV_FADE_DURATION)
                        .withEndAction {
                            v.setVisibility(false)
                            notifyNavHostRunning(callback, false)
                        }.start()
                }
            }
            updateCapture()
        }
    }

    private fun notifyNavHostRunning(callback: IRemoteCallback?, running: Boolean) {
        try {
            callback?.sendResult(Bundle().apply { putBoolean(KEY_RUNNING, running) })
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed to notify navbar pulse state", e)
        }
    }

    private fun updateCapture() {
        val anyPulseEnabled = settingsRepository.isAnyPulseEnabled()
        val running = pulseRunning || navPulseRunning
        if (anyPulseEnabled && (running || (hapticsMode > 1 && isMediaPlaying))) {
            audioProcessor.startCapture()
        } else if (anyPulseEnabled && isMediaPlaying) {
            // Keep the Visualizer effect attached across lock/unlock/shade transitions while media
            // is playing so the AIDL audio HAL doesn't drop buffers tearing down & recreating it.
            audioProcessor.pauseCapture()
            bassHaptics.reset()
        } else {
            audioProcessor.stopCapture()
            bassHaptics.reset()
        }
    }

    fun attachNavbarHost(
        hostToken: IBinder,
        displayId: Int,
        width: Int,
        height: Int,
        callback: IRemoteCallback
    ) {
        releaseNavbarHost()
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(displayId) ?: return

        val pulseView = PulseView(context).apply {
            fitToHeight = true
            setVisibility(false)
            initialize(settingsRepository)
            mediaColor?.let { onMediaColorsChanged(it) }
        }
        val host = SurfaceControlViewHost(context, display,
            InputTransferToken(hostToken), TAG)
        host.setView(pulseView, navHostLayoutParams(width, height))

        try {
            callback.asBinder().linkToDeath(navHostDeathRecipient, 0)
            callback.sendResult(Bundle().apply {
                putParcelable(KEY_SURFACE_PACKAGE, host.surfacePackage)
            })
        } catch (e: RemoteException) {
            Log.w(TAG, "Failed to deliver navbar pulse surface", e)
            host.release()
            return
        }

        navHost = host
        navView = pulseView
        navHostCallback = callback
        updateState()
    }

    fun updateNavbarHost(
        callback: IRemoteCallback,
        width: Int,
        height: Int,
        gravity: Int,
        visible: Boolean
    ) {
        if (callback.asBinder() != navHostCallback?.asBinder()) return
        val host = navHost ?: return
        if (width > 0 && height > 0) {
            host.relayout(navHostLayoutParams(width, height))
        }
        navView?.barGravity = gravity
        navHostVisible = visible && width > 0 && height > 0
        updateState()
    }

    fun releaseNavbarHost(callback: IRemoteCallback) {
        if (callback.asBinder() == navHostCallback?.asBinder()) releaseNavbarHost()
    }

    private fun releaseNavbarHost() {
        navHostCallback?.asBinder()?.unlinkToDeath(navHostDeathRecipient, 0)
        navHostCallback = null
        navView?.animate()?.cancel()
        navView = null
        navHost?.release()
        navHost = null
        navHostVisible = false
        updateState()
    }

    private fun navHostLayoutParams(width: Int, height: Int) =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = TAG
        }

    override fun onDataUpdate(data: PulseData) {
        if (hapticsMode > 0) {
            bassHaptics.process(data.fftBytes)
        }
        if (pulseRunning || navPulseRunning) {
            mainScope.launch {
                if (pulseRunning) view.updateVisualizerData(data)
                if (navPulseRunning) navView?.updateVisualizerData(data)
            }
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        isMediaPlaying = state == PlaybackState.STATE_PLAYING
        updateState()
        mainScope.launch { updateCapture() }
    }

    override fun onMediaColorsChanged(color: Int) {
        mediaColor = color
        if (pulseEnabled) view.onMediaColorsChanged(color)
        if (navbarEnabled) navView?.onMediaColorsChanged(color)
    }

    override fun onKeyguardShowingChanged(showing: Boolean) {
        keyguardShowing = showing
        updateState()
    }

    override fun onDozingChanged(dozing: Boolean) {
        isDozing = dozing
        updateState()
    }

    override fun onExpandedFractionChanged(expandedFraction: Float) {
        updateState()
    }

    override fun onBarStateChanged(state: Int) {
        updateState()
    }

    override fun onQsVisibilityChanged(visible: Boolean) {
        updateState()
    }

    override fun onKeyguardFadingAwayChanged(fadingAway: Boolean) {
        bouncerShowingOrKeyguardDismissing = fadingAway
        updateState()
    }

    override fun onKeyguardGoingAwayChanged(goingAway: Boolean) {
        bouncerShowingOrKeyguardDismissing = goingAway
        updateState()
    }

    override fun onPrimaryBouncerShowingChanged(showing: Boolean) {
        bouncerShowingOrKeyguardDismissing = showing
        updateState()
    }

    override fun onScreenTurnedOff() {
        isScreenOff = true
        updateState()
    }

    override fun onStartedWakingUp() {
        isScreenOff = false
        updateState()
    }

    override fun onUserChanged() {
        settingsRepository.invalidateCache()
        bassHaptics.reset()
        updateState()
    }

    fun destroy() {
        pulseRunning = false
        navPulseRunning = false
        releaseNavbarHost()
        commandQueue.removeCallback(commandQueueCallbacks)
        settingsRepository.stopObserving()
        if (listenersRegistered) {
            ScrimUtils.get().removeListener(this)
            MediaSessionManager.get().removeListener(this)
            listenersRegistered = false
        }
        audioProcessor.cleanup()
        bassHaptics.reset()
        mainScope.cancel()
        if (INSTANCE === this) {
            INSTANCE = null
        }
    }

    companion object {
        private const val TAG = "PulseViewController"
        private const val NAV_FADE_DURATION = 250L

        const val KEY_SURFACE_PACKAGE = "surface_package"
        const val KEY_RUNNING = "running"

        @Volatile
        private var INSTANCE: PulseViewController? = null

        @JvmStatic
        fun get(context: Context): PulseViewController {
            return INSTANCE ?: throw IllegalStateException(
                "PulseViewController not initialized"
            )
        }

        @JvmStatic
        fun peek(): PulseViewController? = INSTANCE
    }
}
