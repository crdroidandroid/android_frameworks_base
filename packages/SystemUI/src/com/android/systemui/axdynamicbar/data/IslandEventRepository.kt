package com.android.systemui.axdynamicbar.data

import android.app.Notification
import android.service.notification.StatusBarNotification
import android.util.Log
import com.android.systemui.axdynamicbar.data.source.AospChipIslandManager
import com.android.systemui.axdynamicbar.data.source.AppTrackingIslandManager
import com.android.systemui.axdynamicbar.data.source.BiometricIslandManager
import com.android.systemui.axdynamicbar.data.source.ConnectivityIslandManager
import com.android.systemui.axdynamicbar.data.source.ForegroundAppTracker
import com.android.systemui.axdynamicbar.data.source.LyricsIslandManager
import com.android.systemui.axdynamicbar.data.source.MediaIslandManager
import com.android.systemui.axdynamicbar.data.source.NotificationIslandManager
import com.android.systemui.axdynamicbar.data.source.SmartspaceIslandManager
import com.android.systemui.axdynamicbar.data.source.SystemIslandManager
import com.android.systemui.axdynamicbar.data.source.TorchIslandManager
import com.android.systemui.axdynamicbar.domain.AxDynamicBarSettings
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn

@SysUISingleton
class IslandEventRepository
@Inject
constructor(
    val media: MediaIslandManager,
    val lyrics: LyricsIslandManager,
    val connectivity: ConnectivityIslandManager,
    val system: SystemIslandManager,
    val notification: NotificationIslandManager,
    val appTracking: AppTrackingIslandManager,
    val torch: TorchIslandManager,
    val biometric: BiometricIslandManager,
    val smartspace: SmartspaceIslandManager,
    val aospChip: AospChipIslandManager,
    val foregroundApp: ForegroundAppTracker,
    private val settings: AxDynamicBarSettings,
    @Application private val applicationScope: CoroutineScope,
) {
    companion object {
        private const val TAG = "IslandEventRepository"

        private fun sameIgnoringDrawables(a: IslandEvent, b: IslandEvent): Boolean =
            a === b || a == b ||
                (a.javaClass == b.javaClass && a.id == b.id &&
                    a.withoutDrawables() == b.withoutDrawables())

        private fun StatusBarNotification.isMediaNotification(): Boolean {
            val extras = notification?.extras ?: return false
            if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true
            val template = extras.getString(Notification.EXTRA_TEMPLATE) ?: return false
            return template.endsWith("MediaStyle") ||
                template.endsWith("DecoratedMediaCustomViewStyle")
        }
    }

    @Volatile private var listenersStarted = false

    private val _indicationEvents =
        MutableStateFlow<Map<String, IslandEvent.KeyguardIndication>>(emptyMap())

    fun updateIndicationEvent(event: IslandEvent.KeyguardIndication) {
        _indicationEvents.update { it + (event.indicationType.name to event) }
    }

    fun clearIndicationEvent(type: IslandEvent.KeyguardIndication.IndicationType) {
        _indicationEvents.update { it - type.name }
    }

    fun clearAllIndicationEvents() {
        _indicationEvents.value = emptyMap()
    }

    val events: Flow<List<IslandEvent>> =
        buildEventsFlow()
            .shareIn(
                applicationScope,
                SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
                replay = 1,
            )

    private val disabled get() = settings.disabledEventTypes.value

    private fun isTypeEnabled(typeId: String): Boolean = typeId !in disabled

    fun startListening() {
        if (listenersStarted) return
        listenersStarted = true
        Log.d(TAG, "Starting event listeners")
        syncDisabledTypes()
        if (isTypeEnabled("media")) {
            media.startListening()
            lyrics.startListening(media.mediaEvent)
        }
        if (isTypeEnabled("bluetooth")) connectivity.startBluetooth()
        if (isTypeEnabled("hotspot")) connectivity.startHotspot()
        if (isTypeEnabled("vpn")) connectivity.startVpn()
        if (isTypeEnabled("charging")) system.startCharging()
        if (isTypeEnabled("ringer")) system.startRinger()
        if (isTypeEnabled("clipboard")) system.startClipboard()
        notification.startListening()
        foregroundApp.startListening()
        if (isTypeEnabled("app_switch")) appTracking.startListening()
        if (isTypeEnabled("torch")) torch.startListening()
        if (isTypeEnabled("biometric_unlock")) biometric.startListening()
        if (isTypeEnabled("sports")) smartspace.startListening()
        if (isTypeEnabled("now_playing")) smartspace.startNowPlaying()
    }

    fun stopListening() {
        if (!listenersStarted) return
        listenersStarted = false
        Log.d(TAG, "Stopping event listeners")
        media.stopListening()
        lyrics.stopListening()
        connectivity.stopListening()
        system.stopListening()
        notification.stopListening()
        torch.stopListening()
        appTracking.stopListening()
        foregroundApp.stopListening()
        biometric.stopListening()
        smartspace.stopListening()
        smartspace.stopNowPlaying()
    }

    fun refreshListeners() {
        if (!listenersStarted) return
        syncDisabledTypes()

        if (isTypeEnabled("media")) {
            media.startListening()
            lyrics.startListening(media.mediaEvent)
        } else {
            media.stopListening()
            lyrics.stopListening()
        }

        if (isTypeEnabled("bluetooth")) connectivity.startBluetooth()
        else connectivity.stopBluetooth()
        if (isTypeEnabled("hotspot")) connectivity.startHotspot()
        else connectivity.stopHotspot()
        if (isTypeEnabled("vpn")) connectivity.startVpn()
        else connectivity.stopVpn()

        if (isTypeEnabled("charging")) system.startCharging()
        else system.stopCharging()
        if (isTypeEnabled("ringer")) system.startRinger()
        else system.stopRinger()
        if (isTypeEnabled("clipboard")) system.startClipboard()
        else system.stopClipboard()

        if (isTypeEnabled("app_switch")) appTracking.startListening()
        else appTracking.stopListening()
        if (isTypeEnabled("torch")) torch.startListening()
        else torch.stopListening()
        if (isTypeEnabled("biometric_unlock")) biometric.startListening()
        else biometric.stopListening()

        if (isTypeEnabled("sports")) smartspace.startListening()
        else smartspace.stopListening()
        if (isTypeEnabled("now_playing")) smartspace.startNowPlaying()
        else smartspace.stopNowPlaying()
    }

    private fun syncDisabledTypes() {
        notification.disabledTypes = disabled
    }

    private fun buildEventsFlow(): Flow<List<IslandEvent>> {

        val sportsGroup = combine(
            smartspace.sportsEvents,
            notification.sportsEvents,
        ) { ssSports, notifSports ->
            if (!isTypeEnabled("sports")) emptyList()
            else ssSports + notifSports.filter { ns ->
                ssSports.none { ss ->
                    ss.team1Name.equals(ns.team1Name, ignoreCase = true) &&
                        ss.team2Name.equals(ns.team2Name, ignoreCase = true)
                }
            }
        }
        val nowPlayingSource = combine(
            smartspace.nowPlayingEvent,
            notification.nowPlayingEvent,
        ) { ambient, notif -> ambient ?: notif }
        val promotedGroup = combine(
            notification.promotedOngoingEvents,
            sportsGroup,
        ) { promoted, sports ->
            (if (isTypeEnabled("promoted_ongoing")) promoted else emptyList()) + sports
        }
        val highGroup = combine(
            notification.callEvents,
            torch.torchEvent,
            biometric.biometricEvent
        ) { call, t, bio ->
            val calls = if (isTypeEnabled("call")) call else emptyList()
            // Blink flashlight on call toggles the torch at the configured rate. Each on
            // transition shows up as a new "torch" event, which re-pins the chip and resets
            // its state several times a second, so the call can't be answered or declined.
            val ringing = calls.any { it.callType == "Phone:incoming" }
            calls +
                listOfNotNull(
                    t?.takeIf { isTypeEnabled("torch") && !ringing },
                    bio?.takeIf { isTypeEnabled("biometric_unlock") },
                )
        }
        val mediaWithLyrics =
            combine(media.mediaEvent, lyrics.lyrics) { m, l ->
                if (m == null || l == null || l.track != m.track || l.artist != m.artist) m
                else m.copy(lyrics = l)
            }
        val midGroup =
            combine(
                mediaWithLyrics,
                connectivity.bluetoothEvent,
                connectivity.hotspotEvent,
                system.chargingEvent,
                notification.alarmEvent,
            ) { m, bt, hotspot, charging, alarm ->
                listOfNotNull(
                    m?.takeIf { isTypeEnabled("media") },
                    bt?.takeIf { isTypeEnabled("bluetooth") },
                    hotspot?.takeIf { isTypeEnabled("hotspot") },
                    charging?.takeIf { isTypeEnabled("charging") },
                    alarm?.takeIf { isTypeEnabled("alarm") },
                )
            }
        val lowGroupA =
            combine(
                notification.timerEvent,
                notification.stopwatchEvent,
                system.ringerEvent,
                connectivity.vpnEvent,
                system.clipboardEvent,
            ) { timer, stopwatch, ringer, vpn, clipboard ->
                listOfNotNull(
                    timer?.takeIf { isTypeEnabled("timer") },
                    stopwatch?.takeIf { isTypeEnabled("stopwatch") },
                    ringer?.takeIf { isTypeEnabled("ringer") },
                    vpn?.takeIf { isTypeEnabled("vpn") },
                    clipboard?.takeIf { isTypeEnabled("clipboard") },
                )
            }
        val lowGroup =
            combine(
                lowGroupA,
                appTracking.appSwitchEvent,
                notification.audioRecordingEvent,
                nowPlayingSource,
            ) { a, appSwitch, audioRec, nowPlaying ->
                a + listOfNotNull(
                    appSwitch?.takeIf { isTypeEnabled("app_switch") },
                    audioRec?.takeIf { isTypeEnabled("audio_recording") },
                    nowPlaying?.takeIf { isTypeEnabled("now_playing") },
                )
            }
        val transientGroup = combine(midGroup, lowGroup) { mid, low -> mid + low }

        val indicationGroup = _indicationEvents.map { it.values.toList() }

        val allEvents = combine(
            highGroup,
            transientGroup,
            promotedGroup,
            indicationGroup,
            aospChip.snapshot,
        ) { high, transient, promoted, indication, aosp ->
            val transientFiltered =
                if (aosp.hasChronometerChip) {
                    transient.filterNot { it is IslandEvent.Timer || it is IslandEvent.Stopwatch }
                } else {
                    transient
                }
            val promotedFiltered =
                promoted.filterNot {
                    it is IslandEvent.PromotedOngoing &&
                        (it.sbn.key in aosp.notificationKeys || it.sbn.isMediaNotification())
                }
            val callKeys = high.mapNotNullTo(HashSet()) { (it as? IslandEvent.Call)?.sbn?.key }
            val aospFiltered =
                if (callKeys.isEmpty()) {
                    aosp.events
                } else {
                    aosp.events.filterNot { it.active.notificationKey in callKeys }
                }
            high + transientFiltered + promotedFiltered + indication + aospFiltered
        }

        return allEvents.map { events ->
            events.sorted()
        }.distinctUntilChanged { old, new ->
            old.size == new.size && old.indices.all { i -> sameIgnoringDrawables(old[i], new[i]) }
        }
    }
}
