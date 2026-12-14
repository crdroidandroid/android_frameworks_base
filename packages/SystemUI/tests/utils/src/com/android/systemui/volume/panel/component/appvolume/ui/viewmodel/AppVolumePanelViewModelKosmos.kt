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

package com.android.systemui.volume.panel.component.appvolume.ui.viewmodel

import com.android.systemui.broadcast.broadcastDispatcher
import com.android.systemui.kosmos.Kosmos
import com.android.systemui.plugins.activityStarter
import com.android.systemui.shared.settings.data.repository.systemSettingsRepository
import com.android.systemui.volume.domain.interactor.audioVolumeInteractor
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.appVolumeSliderViewModelFactory

val Kosmos.appVolumePanelViewModelFactory: AppVolumePanelViewModel.Factory by
    Kosmos.Fixture {
        AppVolumePanelViewModel.Factory(
            audioVolumeInteractor,
            systemSettingsRepository,
            appVolumeSliderViewModelFactory,
            activityStarter,
            broadcastDispatcher,
        )
    }
