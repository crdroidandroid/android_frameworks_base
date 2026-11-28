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

package com.android.systemui.ax

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ExecutorContentObserver
import android.hardware.SensorPrivacyManager
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.os.UserHandle
import android.provider.Settings
import com.android.axion.platform.AxPlatformClient
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.screenrecord.ScreenRecordUxController
import com.android.systemui.statusbar.connectivity.MobileDataIndicators
import com.android.systemui.statusbar.connectivity.NetworkController
import com.android.systemui.statusbar.connectivity.SignalCallback
import com.android.systemui.statusbar.connectivity.WifiIndicators
import com.android.systemui.statusbar.phone.ManagedProfileController
import com.android.systemui.statusbar.policy.BatteryController
import com.android.systemui.statusbar.policy.BluetoothController
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.statusbar.policy.DataSaverController
import com.android.systemui.statusbar.policy.FlashlightController
import com.android.systemui.statusbar.policy.HotspotController
import com.android.systemui.statusbar.policy.IndividualSensorPrivacyController
import com.android.systemui.statusbar.policy.LocationController
import com.android.systemui.statusbar.policy.RotationLockController
import com.android.systemui.statusbar.policy.CastController
import com.android.systemui.statusbar.policy.CastDevice
import com.android.systemui.statusbar.policy.SecurityController
import com.android.systemui.statusbar.policy.ZenModeController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import lineageos.app.ProfileManager
import lineageos.hardware.LineageHardwareManager
import lineageos.providers.LineageSettings
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@SysUISingleton
class AxPlatformObservers @Inject constructor(
    private val context: Context,
    @Main private val mainExecutor: Executor,
    @Background private val bgDispatcher: CoroutineDispatcher,
    @Application private val scope: CoroutineScope,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val secureSettings: SecureSettings,
    private val stateManager: AxPlatformStateManager,
    private val featureController: AxPlatformFeatureController,
    private val networkController: NetworkController,
    private val bluetoothController: BluetoothController,
    private val hotspotController: HotspotController,
    private val flashlightController: FlashlightController,
    private val locationController: LocationController,
    private val rotationLockController: RotationLockController,
    private val batteryController: BatteryController,
    private val zenModeController: ZenModeController,
    private val dataSaverController: DataSaverController,
    private val configurationController: ConfigurationController,
    private val sensorPrivacyController: IndividualSensorPrivacyController,
    private val managedProfileController: ManagedProfileController,
    private val securityController: SecurityController,
    private val castController: CastController,
    private val screenRecordUxController: ScreenRecordUxController
) {

    private val resolver: ContentResolver = context.contentResolver
    private var lastMobileDataEnabled: Boolean? = null

    private val wifiStateFlow = MutableSharedFlow<Bundle>(
        replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val mobileStateFlow = MutableSharedFlow<Bundle>(
        replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    init {
        scope.launch(bgDispatcher) {
            wifiStateFlow.collect { bundle ->
                stateManager.broadcastState(AxPlatformClient.FEATURE_WIFI, bundle)
            }
        }
        scope.launch(bgDispatcher) {
            mobileStateFlow.collect { bundle ->
                stateManager.broadcastState(AxPlatformClient.FEATURE_MOBILE_DATA, bundle)
            }
        }
    }

    fun registerAll() {
        registerControllerCallbacks()
        registerSettingsObservers()
        registerNfc()
        registerSensorPrivacy()
        registerWorkProfile()
        registerUsbTether()
        registerDream()
        registerReadingMode()
        registerPowerShare()
        registerCaffeine()
        registerVpn()
        registerCast()
        registerProfiles()
        registerSmartPixels()
        registerScreenRecord()
        broadcastDarkMode()
    }

    private fun registerControllerCallbacks() {
        networkController.addCallback(signalCallback)
        bluetoothController.addCallback(bluetoothCallback)
        hotspotController.addCallback(hotspotCallback)
        flashlightController.addCallback(flashlightCallback)
        locationController.addCallback(locationCallback)
        rotationLockController.addCallback(rotationCallback)
        batteryController.addCallback(batteryCallback)
        zenModeController.addCallback(zenCallback)
        dataSaverController.addCallback(dataSaverCallback)
        configurationController.addCallback(configurationListener)
        securityController.addCallback(vpnCallback)
        castController.addCallback(castCallback)
    }

    private fun registerSettingsObservers() {
        stateManager.observeSecure(Settings.Secure.DOZE_ALWAYS_ON, AxPlatformClient.FEATURE_AOD)
        stateManager.observeSecure(
            Settings.Secure.ACCESSIBILITY_DISPLAY_INVERSION_ENABLED,
            AxPlatformClient.FEATURE_COLOR_INVERSION
        )
        stateManager.observeSecure(
            Settings.Secure.ACCESSIBILITY_DISPLAY_DALTONIZER_ENABLED,
            AxPlatformClient.FEATURE_COLOR_CORRECTION
        )
        stateManager.observeSecure(
            AxPlatformFeatureController.SETTING_REDUCE_BRIGHT,
            AxPlatformClient.FEATURE_REDUCE_BRIGHTNESS
        )
        stateManager.observeSecure(
            AxPlatformFeatureController.SETTING_NIGHT_DISPLAY,
            AxPlatformClient.FEATURE_NIGHT_LIGHT
        )
        stateManager.observeSecure(
            AxPlatformFeatureController.SETTING_ONE_HANDED,
            AxPlatformClient.FEATURE_ONE_HANDED_MODE
        )
        stateManager.observeGlobal(
            Settings.Global.AIRPLANE_MODE_ON,
            AxPlatformClient.FEATURE_AIRPLANE_MODE
        )
        stateManager.observeGlobal(
            Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED,
            AxPlatformClient.FEATURE_HEADS_UP
        )
        stateManager.broadcastBool(
            AxPlatformClient.FEATURE_AUTO_SYNC,
            ContentResolver.getMasterSyncAutomatically()
        )
        ContentResolver.addStatusChangeListener(ContentResolver.SYNC_OBSERVER_TYPE_SETTINGS) {
            mainExecutor.execute {
                stateManager.broadcastBool(
                    AxPlatformClient.FEATURE_AUTO_SYNC,
                    ContentResolver.getMasterSyncAutomatically()
                )
            }
        }
    }

    private fun registerNfc() {
        val nfcAdapter = NfcAdapter.getDefaultAdapter(context) ?: return
        stateManager.broadcastBool(AxPlatformClient.FEATURE_NFC, nfcAdapter.isEnabled)
        broadcastDispatcher.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                stateManager.broadcastBool(AxPlatformClient.FEATURE_NFC, nfcAdapter.isEnabled)
            }
        }, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED))
    }

    private fun registerSensorPrivacy() {
        sensorPrivacyController.addCallback(sensorPrivacyCallback)
        if (sensorPrivacyController.supportsSensorToggle(SensorPrivacyManager.Sensors.CAMERA)) {
            stateManager.broadcastBool(
                AxPlatformClient.FEATURE_CAMERA_PRIVACY,
                sensorPrivacyController.isSensorBlocked(SensorPrivacyManager.Sensors.CAMERA)
            )
        }
        if (sensorPrivacyController.supportsSensorToggle(SensorPrivacyManager.Sensors.MICROPHONE)) {
            stateManager.broadcastBool(
                AxPlatformClient.FEATURE_MIC_PRIVACY,
                sensorPrivacyController.isSensorBlocked(SensorPrivacyManager.Sensors.MICROPHONE)
            )
        }
    }

    private fun registerWorkProfile() {
        managedProfileController.addCallback(managedProfileCallback)
        broadcastWorkProfileState()
    }

    private fun registerUsbTether() {
        broadcastDispatcher.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val connected = intent.getBooleanExtra(UsbManager.USB_CONNECTED, false)
                val rndis = intent.getBooleanExtra(UsbManager.USB_FUNCTION_RNDIS, false)
                val ncm = intent.getBooleanExtra(UsbManager.USB_FUNCTION_NCM, false)
                val tethering = rndis || ncm
                stateManager.broadcastState(
                    AxPlatformClient.FEATURE_USB_TETHER,
                    Bundle().apply {
                        putBoolean("enabled", tethering)
                        putBoolean("active", tethering)
                        putBoolean("usbConnected", connected)
                    }
                )
            }
        }, IntentFilter(UsbManager.ACTION_USB_STATE))
    }

    private fun registerDream() {
        featureController.dreamManager ?: return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        broadcastDispatcher.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                broadcastDreamState()
            }
        }, filter)
        secureSettings.registerContentObserverSync(
            Settings.Secure.SCREENSAVER_ENABLED,
            object : ExecutorContentObserver(mainExecutor) {
                override fun onChange(selfChange: Boolean) {
                    broadcastDreamState()
                }
            }
        )
        broadcastDreamState()
    }

    private fun registerReadingMode() {
        val hw = featureController.lineageHardware ?: return
        if (!hw.isSupported(LineageHardwareManager.FEATURE_READING_ENHANCEMENT)) return
        stateManager.broadcastBool(
            AxPlatformClient.FEATURE_READING_MODE,
            hw.get(LineageHardwareManager.FEATURE_READING_ENHANCEMENT)
        )
    }

    private fun registerPowerShare() {
        if (!batteryController.isReverseSupported) return
        batteryController.addCallback(powerShareCallback)
        stateManager.broadcastBool(
            AxPlatformClient.FEATURE_POWER_SHARE,
            batteryController.isReverseOn
        )
    }

    private val signalCallback = object : SignalCallback {
        override fun setWifiIndicators(wifiIndicators: WifiIndicators) {
            val connected = wifiIndicators.statusIcon?.visible == true
            val enabled = wifiIndicators.enabled
            wifiStateFlow.tryEmit(Bundle().apply {
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putBoolean("connected", connected)
                putString("ssid", wifiIndicators.description ?: "")
                putString("statusLabel", wifiIndicators.statusLabel ?: "")
                putBoolean("isDefault", connected && !wifiIndicators.isTransient)
            })
        }

        override fun setMobileDataIndicators(mobileDataIndicators: MobileDataIndicators) {
            val isEnabled = lastMobileDataEnabled ?: (
                networkController.mobileDataController?.isMobileDataEnabled == true
            ).also { lastMobileDataEnabled = it }
            mobileStateFlow.tryEmit(Bundle().apply {
                putBoolean("enabled", isEnabled)
                putBoolean("active", isEnabled)
                putString(
                    "type",
                    mobileDataIndicators.typeContentDescription?.toString() ?: ""
                )
                putString("description", mobileDataIndicators.qsDescription?.toString() ?: "")
                putBoolean("roaming", mobileDataIndicators.roaming)
                putBoolean("isDefault", mobileDataIndicators.isDefault)
                putInt("subId", mobileDataIndicators.subId)
                putBoolean("activityIn", mobileDataIndicators.activityIn)
                putBoolean("activityOut", mobileDataIndicators.activityOut)
                putInt("level", mobileDataIndicators.level)
            })
        }

        override fun setMobileDataEnabled(enabled: Boolean) {
            lastMobileDataEnabled = enabled
        }

        override fun setNoSims(show: Boolean, simDetected: Boolean) {
            if (!simDetected) {
                stateManager.broadcastState(
                    AxPlatformClient.FEATURE_MOBILE_DATA,
                    Bundle().apply {
                        putBoolean("available", false)
                        putBoolean("enabled", false)
                        putBoolean("active", false)
                    }
                )
            }
        }
    }

    private fun getAllBluetoothDevices() = featureController.getAllBluetoothDevices()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var pendingBluetoothEnabled = false
    private val bluetoothBroadcastQueued = AtomicBoolean(false)

    private val bluetoothBroadcastRunnable = Runnable {
        if (!bluetoothBroadcastQueued.compareAndSet(false, true)) return@Runnable
        bluetoothExecutor.execute {
            bluetoothBroadcastQueued.set(false)
            broadcastBluetoothStateInternal(pendingBluetoothEnabled)
        }
    }

    private val bluetoothCallback = object : BluetoothController.Callback {
        override fun onBluetoothStateChange(enabled: Boolean) =
            scheduleBluetoothBroadcast(enabled)
        override fun onBluetoothDevicesChanged() =
            scheduleBluetoothBroadcast(bluetoothController.isBluetoothEnabled)
    }

    private fun scheduleBluetoothBroadcast(enabled: Boolean) {
        pendingBluetoothEnabled = enabled
        mainHandler.removeCallbacks(bluetoothBroadcastRunnable)
        mainHandler.postDelayed(bluetoothBroadcastRunnable,
            BLUETOOTH_BROADCAST_DEBOUNCE_MS)
    }

    private fun broadcastBluetoothStateInternal(enabled: Boolean) {
        val devices = getAllBluetoothDevices()
        val deviceBundles = ArrayList<Bundle>()
        devices.forEach { device ->
            deviceBundles.add(Bundle().apply {
                putString("name", device.getName())
                putString("address", device.getAddress())
                putBoolean("isConnected", device.isConnected())
                putInt("connectionState", device.getMaxConnectionState())
                putInt("bondState", device.getBondState())
                putInt("batteryLevel", device.getBatteryLevel())
            })
        }
        val hasConnected = devices.any { it.isConnected() }
        stateManager.broadcastState(AxPlatformClient.FEATURE_BLUETOOTH, Bundle().apply {
            putBoolean("enabled", enabled)
            putBoolean("active", enabled)
            putBoolean("hasConnectedDevice", hasConnected)
            putParcelableArrayList("devices", deviceBundles)
        })
    }

    private val hotspotCallback = object : HotspotController.Callback {
        override fun onHotspotChanged(enabled: Boolean, numDevices: Int) {
            stateManager.broadcastState(AxPlatformClient.FEATURE_HOTSPOT, Bundle().apply {
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putInt("numDevices", numDevices)
            })
        }
    }

    private val flashlightCallback = object : FlashlightController.FlashlightListener {
        override fun onFlashlightChanged(enabled: Boolean) {
            stateManager.broadcastState(AxPlatformClient.FEATURE_FLASHLIGHT, Bundle().apply {
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putBoolean("available", true)
            })
        }

        override fun onFlashlightError() {}

        override fun onFlashlightAvailabilityChanged(available: Boolean) {
            if (!available) {
                stateManager.broadcastState(AxPlatformClient.FEATURE_FLASHLIGHT, Bundle().apply {
                    putBoolean("enabled", false)
                    putBoolean("active", false)
                    putBoolean("available", false)
                })
            }
        }

        override fun onFlashlightStrengthChanged(level: Int) {}
    }

    private val rotationCallback =
        object : RotationLockController.RotationLockControllerCallback {
            override fun onRotationLockStateChanged(
                rotationLocked: Boolean,
                affordanceVisible: Boolean
            ) {
                stateManager.broadcastState(AxPlatformClient.FEATURE_ROTATION, Bundle().apply {
                    putBoolean("locked", rotationLocked)
                    putBoolean("active", !rotationLocked)
                })
            }
        }

    private val locationCallback = object : LocationController.LocationChangeCallback {
        override fun onLocationSettingsChanged(locationEnabled: Boolean) {
            stateManager.broadcastBool(AxPlatformClient.FEATURE_LOCATION, locationEnabled)
        }
    }

    private val batteryCallback = object : BatteryController.BatteryStateChangeCallback {
        override fun onPowerSaveChanged(isPowerSave: Boolean) {
            stateManager.broadcastBool(AxPlatformClient.FEATURE_BATTERY_SAVER, isPowerSave)
        }
    }

    private val zenCallback = object : ZenModeController.Callback {
        override fun onZenChanged(zen: Int) {
            stateManager.broadcastState(AxPlatformClient.FEATURE_ZEN, Bundle().apply {
                putInt("mode", zen)
                putBoolean("active", zen != 0)
            })
        }
    }

    private val dataSaverCallback = object : DataSaverController.Listener {
        override fun onDataSaverChanged(isDataSaving: Boolean) {
            stateManager.broadcastBool(AxPlatformClient.FEATURE_DATA_SAVER, isDataSaving)
        }
    }

    private val sensorPrivacyCallback =
        object : IndividualSensorPrivacyController.Callback {
            override fun onSensorBlockedChanged(sensor: Int, blocked: Boolean) {
                when (sensor) {
                    SensorPrivacyManager.Sensors.CAMERA ->
                        stateManager.broadcastBool(
                            AxPlatformClient.FEATURE_CAMERA_PRIVACY, blocked
                        )
                    SensorPrivacyManager.Sensors.MICROPHONE ->
                        stateManager.broadcastBool(
                            AxPlatformClient.FEATURE_MIC_PRIVACY, blocked
                        )
                }
            }
        }

    private val managedProfileCallback = object : ManagedProfileController.Callback {
        override fun onManagedProfileChanged() = broadcastWorkProfileState()
        override fun onManagedProfileRemoved() {
            stateManager.broadcastState(
                AxPlatformClient.FEATURE_WORK_PROFILE,
                Bundle().apply {
                    putBoolean("enabled", false)
                    putBoolean("active", false)
                    putBoolean("available", false)
                }
            )
        }
    }

    private fun broadcastWorkProfileState() {
        val hasProfile = managedProfileController.hasActiveProfile()
        val enabled = hasProfile && managedProfileController.isWorkModeEnabled
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_WORK_PROFILE,
            Bundle().apply {
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putBoolean("available", hasProfile)
            }
        )
    }

    private fun broadcastDreamState() {
        val isDreaming = try {
            featureController.dreamManager?.isDreaming == true
        } catch (e: RemoteException) { false }
        val isEnabled = stateManager.getSecureBool(Settings.Secure.SCREENSAVER_ENABLED)
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_DREAM,
            Bundle().apply {
                putBoolean("enabled", isEnabled)
                putBoolean("active", isDreaming)
            }
        )
    }

    private val powerShareCallback = object : BatteryController.BatteryStateChangeCallback {
        override fun onReverseChanged(isReverse: Boolean, level: Int, name: String?) {
            stateManager.broadcastState(
                AxPlatformClient.FEATURE_POWER_SHARE,
                Bundle().apply {
                    putBoolean("enabled", isReverse)
                    putBoolean("active", isReverse)
                }
            )
        }
    }

    private val configurationListener = object : ConfigurationController.ConfigurationListener {
        override fun onUiModeChanged() = broadcastDarkMode()
    }

    private fun broadcastDarkMode() {
        stateManager.broadcastBool(
            AxPlatformClient.FEATURE_DARK_MODE,
            AxPlatformFeatureController.isDarkMode(context.resources.configuration)
        )
    }

    private fun registerCaffeine() {
        stateManager.broadcastBool(
            AxPlatformClient.FEATURE_CAFFEINE,
            featureController.wakeLock.isHeld
        )
        broadcastDispatcher.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (featureController.wakeLock.isHeld) {
                    featureController.wakeLock.release()
                    stateManager.broadcastBool(AxPlatformClient.FEATURE_CAFFEINE, false)
                }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    private val vpnCallback = object : SecurityController.SecurityControllerCallback {
        override fun onStateChanged() {
            stateManager.broadcastState(
                AxPlatformClient.FEATURE_VPN,
                Bundle().apply {
                    val enabled = securityController.isVpnEnabled
                    putBoolean("enabled", enabled)
                    putBoolean("active", enabled)
                    putString("name", securityController.primaryVpnName ?: "")
                }
            )
        }
    }

    private fun registerVpn() {
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_VPN,
            Bundle().apply {
                val enabled = securityController.isVpnEnabled
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putString("name", securityController.primaryVpnName ?: "")
            }
        )
    }

    private val castCallback = object : CastController.Callback {
        override fun onCastDevicesChanged() = broadcastCastState()
    }

    private fun registerCast() {
        broadcastCastState()
    }

    private fun broadcastCastState() {
        val devices = castController.castDevices
        val active = devices.any { it.state == CastDevice.CastState.Connected }
        val connecting = devices.any { it.state == CastDevice.CastState.Connecting }
        val activeName = devices.firstOrNull { it.isCasting }?.name
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_CAST,
            Bundle().apply {
                putBoolean("enabled", active || connecting)
                putBoolean("active", active)
                putBoolean("connecting", connecting)
                putString("deviceName", activeName ?: "")
            }
        )
    }

    private fun registerProfiles() {
        val profileManager = try {
            ProfileManager.getInstance(context)
        } catch (e: Exception) { return }

        val activeProfile = profileManager.activeProfile
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_PROFILES,
            Bundle().apply {
                val enabled = profilesEnabled()
                putBoolean("enabled", enabled)
                putBoolean("active", enabled)
                putString("profileName", activeProfile?.name ?: "")
            }
        )

        val filter = IntentFilter().apply {
            addAction(ProfileManager.INTENT_ACTION_PROFILE_SELECTED)
            addAction(ProfileManager.INTENT_ACTION_PROFILE_UPDATED)
        }
        broadcastDispatcher.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val profile = profileManager.activeProfile
                stateManager.broadcastState(
                    AxPlatformClient.FEATURE_PROFILES,
                    Bundle().apply {
                        val enabled = profilesEnabled()
                        putBoolean("enabled", enabled)
                        putBoolean("active", enabled)
                        putString("profileName", profile?.name ?: "")
                    }
                )
            }
        }, filter)

        val uri = LineageSettings.System.getUriFor(
            LineageSettings.System.SYSTEM_PROFILES_ENABLED
        )
        resolver.registerContentObserver(uri, false, object : ExecutorContentObserver(mainExecutor) {
            override fun onChange(selfChange: Boolean) {
                val profile = profileManager.activeProfile
                stateManager.broadcastState(
                    AxPlatformClient.FEATURE_PROFILES,
                    Bundle().apply {
                        val enabled = profilesEnabled()
                        putBoolean("enabled", enabled)
                        putBoolean("active", enabled)
                        putString("profileName", profile?.name ?: "")
                    }
                )
            }
        }, UserHandle.USER_CURRENT)
    }

    private fun profilesEnabled(): Boolean =
        LineageSettings.System.getIntForUser(
            resolver,
            LineageSettings.System.SYSTEM_PROFILES_ENABLED,
            1, UserHandle.USER_CURRENT
        ) == 1

    private fun registerSmartPixels() {
        stateManager.observeSecure(
            AxPlatformFeatureController.SETTING_SMART_PIXELS,
            AxPlatformClient.FEATURE_SMART_PIXELS
        )
    }

    private val screenRecordCallback = object : ScreenRecordUxController.StateChangeCallback {
        override fun onCountdown(millisUntilFinished: Long) = broadcastScreenRecordState()
        override fun onCountdownEnd() = broadcastScreenRecordState()
        override fun onRecordingStart() = broadcastScreenRecordState()
        override fun onRecordingEnd() = broadcastScreenRecordState()
    }

    private fun registerScreenRecord() {
        screenRecordUxController.addCallback(screenRecordCallback)
        broadcastScreenRecordState()
    }

    private fun broadcastScreenRecordState() {
        val recording = screenRecordUxController.isRecording
        val starting = screenRecordUxController.isStarting
        stateManager.broadcastState(
            AxPlatformClient.FEATURE_SCREEN_RECORD,
            Bundle().apply {
                putBoolean("enabled", recording || starting)
                putBoolean("active", recording)
                putBoolean("starting", starting)
            }
        )
    }

    companion object {
        private const val BLUETOOTH_BROADCAST_DEBOUNCE_MS = 250L
    }
}
