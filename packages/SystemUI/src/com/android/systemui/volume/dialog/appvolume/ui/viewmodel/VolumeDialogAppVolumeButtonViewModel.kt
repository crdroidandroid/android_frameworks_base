/*
 * Copyright (C) 2026 crDroid Android Project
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

package com.android.systemui.volume.dialog.appvolume.ui.viewmodel

import android.app.ActivityManager
import android.provider.Settings
import com.android.settingslib.volume.domain.interactor.AudioVolumeInteractor
import com.android.systemui.shared.settings.data.repository.SystemSettingsRepository
import com.android.systemui.statusbar.policy.DeviceProvisionedController
import com.android.systemui.volume.Events
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialog
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogVisibilityInteractor
import com.android.systemui.volume.dialog.shared.model.VolumeDialogVisibilityModel
import com.android.systemui.volume.domain.model.VolumePanelRoute
import com.android.systemui.volume.ui.navigation.VolumeNavigator
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@VolumeDialogScope
class VolumeDialogAppVolumeButtonViewModel
@Inject
constructor(
    @VolumeDialog coroutineScope: CoroutineScope,
    systemSettingsRepository: SystemSettingsRepository,
    audioVolumeInteractor: AudioVolumeInteractor,
    private val deviceProvisionedController: DeviceProvisionedController,
    private val visibilityInteractor: VolumeDialogVisibilityInteractor,
    private val volumeNavigator: VolumeNavigator,
) {

    val isVisible: StateFlow<Boolean> =
        combine(
                visibilityInteractor.dialogVisibility.filterIsInstance(
                    VolumeDialogVisibilityModel.Visible::class
                ),
                systemSettingsRepository.boolSetting(Settings.System.SHOW_APP_VOLUME, false),
            ) { model, isEnabled ->
                isEnabled &&
                    deviceProvisionedController.isCurrentUserSetup() &&
                    model.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE
            }
            .distinctUntilChanged()
            .flatMapLatest { isAllowed ->
                if (isAllowed) {
                    audioVolumeInteractor.appVolumeSessions.map { sessions ->
                        sessions.any { it.isActive }
                    }
                } else {
                    flowOf(false)
                }
            }
            .distinctUntilChanged()
            .stateIn(coroutineScope, SharingStarted.Eagerly, false)

    fun onButtonClicked() {
        visibilityInteractor.dismissDialog(Events.DISMISS_REASON_SETTINGS_CLICKED)
        volumeNavigator.openVolumePanel(VolumePanelRoute.APP_VOLUME_PANEL)
    }
}
