/*
 * Copyright (C) 2025-2026 crDroid Android Project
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

package com.android.systemui.qs.footer.domain.interactor

import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.NetworkStats
import android.net.NetworkTemplate
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.WorkerThread
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.shade.domain.interactor.ShadeInteractor
import com.android.systemui.shared.settings.data.repository.SystemSettingsRepository
import com.android.systemui.statusbar.pipeline.mobile.data.repository.MobileConnectionsRepository
import com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepository
import com.android.systemui.statusbar.pipeline.wifi.data.repository.WifiRepository
import com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class QSDataUsageModel(
    val bytes: Long,
    val weekly: Boolean,
    val isWifi: Boolean,
    val label: String?,
    val subId: Int,
    val canCycleSubscription: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class QSDataUsageInteractor
@Inject
constructor(
    private val context: Context,
    @Background private val bgDispatcher: CoroutineDispatcher,
    private val systemSettings: SystemSettingsRepository,
    private val connectivityRepository: ConnectivityRepository,
    private val wifiRepository: WifiRepository,
    private val mobileConnectionsRepository: MobileConnectionsRepository,
    private val shadeInteractor: ShadeInteractor,
    private val activityStarter: ActivityStarter,
    private val telephonyManager: TelephonyManager,
    private val subscriptionManager: SubscriptionManager,
    private val wifiManager: WifiManager?,
) {
    private sealed interface Target {
        data class Wifi(val ssid: String) : Target

        data class Mobile(val subId: Int, val multiSim: Boolean) : Target
    }

    private data class Query(val target: Target, val weekly: Boolean)

    private class Cached(val query: Query, val model: QSDataUsageModel, val at: Long)

    private val networkStatsManager by lazy {
        context.getSystemService(NetworkStatsManager::class.java)
    }

    /** (default data sub at selection time, selected sub) */
    private val selectedSub = MutableStateFlow<Pair<Int?, Int>?>(null)

    @Volatile private var cache: Cached? = null

    val enabled: Flow<Boolean> =
        systemSettings
            .intSetting(Settings.System.QS_SHOW_DATA_USAGE, 0)
            .map { it != 0 }
            .distinctUntilChanged()

    private val weekly: Flow<Boolean> =
        systemSettings
            .intSetting(Settings.System.QS_SHOW_DATA_USAGE_WINDOW, WINDOW_DAILY)
            .map { it == WINDOW_WEEKLY }
            .distinctUntilChanged()

    private val target: Flow<Target?> =
        combine(
                connectivityRepository.defaultConnections,
                wifiRepository.wifiNetwork,
                mobileConnectionsRepository.subscriptions,
                mobileConnectionsRepository.defaultDataSubId,
                selectedSub,
            ) { conn, wifi, subs, defaultSub, selected ->
                val ssid = (wifi as? WifiNetworkModel.Active)?.ssid?.sanitizeSsid()
                val ids =
                    subs.filterNot { it.isExclusivelyNonTerrestrial }.map { it.subscriptionId }
                val result: Target? =
                    when {
                        conn.wifi.isDefault && conn.isValidated && ssid != null ->
                            Target.Wifi(ssid)
                        ids.isEmpty() -> null
                        else -> {
                            val subId =
                                selected
                                    ?.takeIf { it.first == defaultSub && it.second in ids }
                                    ?.second
                                    ?: defaultSub?.takeIf { it in ids }
                                    ?: ids.min()
                            Target.Mobile(subId, ids.size > 1)
                        }
                    }
                result
            }
            .distinctUntilChanged()

    /** Emits null when the feature is disabled. */
    val dataUsage: Flow<QSDataUsageModel?> =
        enabled.flatMapLatest { isEnabled ->
            if (!isEnabled) {
                flowOf<QSDataUsageModel?>(null)
            } else {
                shadeInteractor.isQsExpanded
                    .flatMapLatest { expanded ->
                        if (!expanded) {
                            emptyFlow<QSDataUsageModel?>()
                        } else {
                            combine(target, weekly) { t, w -> t?.let { Query(it, w) } }
                                .distinctUntilChanged()
                                .flatMapLatest { query ->
                                    if (query == null) emptyFlow<QSDataUsageModel?>()
                                    else ticker().map { load(query) }
                                }
                        }
                    }
                    .filterNotNull()
            }
        }

    suspend fun setWeekly(weekly: Boolean) {
        systemSettings.setInt(
            Settings.System.QS_SHOW_DATA_USAGE_WINDOW,
            if (weekly) WINDOW_WEEKLY else WINDOW_DAILY,
        )
    }

    fun cycleSubscription(currentSubId: Int) {
        val ids =
            mobileConnectionsRepository.subscriptions.value
                .filterNot { it.isExclusivelyNonTerrestrial }
                .map { it.subscriptionId }
                .sorted()
        if (ids.size < 2) return
        val next = ids[(ids.indexOf(currentSubId).coerceAtLeast(0) + 1) % ids.size]
        selectedSub.value = mobileConnectionsRepository.defaultDataSubId.value to next
    }

    fun openDataUsageSettings() {
        activityStarter.startActivity(
            Intent(Settings.ACTION_DATA_USAGE_SETTINGS),
            true, /* dismissShade */
        )
    }

    private fun ticker(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(REFRESH_INTERVAL_MS)
        }
    }

    private suspend fun load(query: Query): QSDataUsageModel? =
        withContext(bgDispatcher) {
            val now = SystemClock.elapsedRealtime()
            cache
                ?.takeIf { it.query == query && now - it.at < MIN_QUERY_INTERVAL_MS }
                ?.let {
                    return@withContext it.model
                }
            queryUsage(query)?.also { cache = Cached(query, it, now) }
        }

    @WorkerThread
    private fun queryUsage(query: Query): QSDataUsageModel? {
        val end = System.currentTimeMillis()
        val start = windowStart(query.weekly)
        return when (val target = query.target) {
            is Target.Wifi -> {
                val key = wifiManager?.connectionInfo?.networkKey?.takeIf { it.isNotEmpty() }
                val bytes =
                    key?.let { usageBytes(wifiTemplate(it), start, end) }
                        ?: usageBytes(wifiTemplate(null), start, end)
                        ?: return null
                QSDataUsageModel(bytes, query.weekly, true, target.ssid, INVALID_SUB, false)
            }
            is Target.Mobile -> {
                val bytes = usageBytes(mobileTemplate(target.subId), start, end) ?: return null
                val label =
                    subscriptionManager
                        .getActiveSubscriptionInfo(target.subId)
                        ?.displayName
                        ?.toString()
                        ?.takeIf { it.isNotBlank() }
                QSDataUsageModel(
                    bytes,
                    query.weekly,
                    false,
                    label,
                    target.subId,
                    target.multiSim,
                )
            }
        }
    }

    @WorkerThread
    private fun usageBytes(template: NetworkTemplate, start: Long, end: Long): Long? =
        try {
            networkStatsManager.querySummaryForDevice(template, start, end)?.let {
                it.rxBytes + it.txBytes
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to query data usage", e)
            null
        }

    private fun wifiTemplate(networkKey: String?): NetworkTemplate =
        NetworkTemplate.Builder(NetworkTemplate.MATCH_WIFI)
            .apply { networkKey?.let { setWifiNetworkKeys(setOf(it)) } }
            .build()

    @WorkerThread
    private fun mobileTemplate(subId: Int): NetworkTemplate {
        val tm = telephonyManager.createForSubscriptionId(subId)
        val subscriberId =
            tm.subscriberId
                ?: return NetworkTemplate.Builder(NetworkTemplate.MATCH_MOBILE)
                    .setMeteredness(NetworkStats.METERED_YES)
                    .build()
        val merged = tm.mergedImsisFromGroup.toSet()
        val ids = if (subscriberId in merged) merged else setOf(subscriberId)
        return NetworkTemplate.Builder(NetworkTemplate.MATCH_CARRIER)
            .setSubscriberIds(ids)
            .setMeteredness(NetworkStats.METERED_YES)
            .build()
    }

    private fun windowStart(weekly: Boolean): Long {
        var start = ZonedDateTime.now()
        if (weekly) {
            val firstDay = WeekFields.of(Locale.getDefault()).firstDayOfWeek
            start = start.with(TemporalAdjusters.previousOrSame(firstDay))
        }
        return start.toLocalDate().atStartOfDay(start.zone).toInstant().toEpochMilli()
    }

    private fun String.sanitizeSsid(): String? {
        val ssid = removeSurrounding("\"")
        return ssid.takeUnless {
            it.isBlank() ||
                it.equals(WifiManager.UNKNOWN_SSID, ignoreCase = true) ||
                it.equals("<unknown>", ignoreCase = true)
        }
    }

    private companion object {
        const val TAG = "QSDataUsage"
        const val WINDOW_DAILY = 0
        const val WINDOW_WEEKLY = 1
        const val INVALID_SUB = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        const val REFRESH_INTERVAL_MS = 60_000L
        const val MIN_QUERY_INTERVAL_MS = 10_000L
    }
}
