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

import android.content.applicationContext
import android.telephony.telephonyManager
import com.android.systemui.kosmos.Kosmos
import com.android.systemui.kosmos.testDispatcher
import com.android.systemui.plugins.activityStarter
import com.android.systemui.shade.domain.interactor.shadeInteractor
import com.android.systemui.shared.settings.data.repository.systemSettingsRepository
import com.android.systemui.statusbar.pipeline.mobile.data.repository.mobileConnectionsRepository
import com.android.systemui.statusbar.pipeline.mobile.data.repository.subscriptionManager
import com.android.systemui.statusbar.pipeline.shared.data.repository.connectivityRepository
import com.android.systemui.statusbar.pipeline.wifi.data.repository.wifiRepository

val Kosmos.qsDataUsageInteractor by
    Kosmos.Fixture {
        QSDataUsageInteractor(
            context = applicationContext,
            bgDispatcher = testDispatcher,
            systemSettings = systemSettingsRepository,
            connectivityRepository = connectivityRepository,
            wifiRepository = wifiRepository,
            mobileConnectionsRepository = mobileConnectionsRepository,
            shadeInteractor = shadeInteractor,
            activityStarter = activityStarter,
            telephonyManager = telephonyManager,
            subscriptionManager = subscriptionManager,
            wifiManager = null,
        )
    }
