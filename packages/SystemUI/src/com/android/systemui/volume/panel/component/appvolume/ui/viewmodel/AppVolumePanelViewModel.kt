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

import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import com.android.settingslib.volume.domain.interactor.AudioVolumeInteractor
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.shared.settings.data.repository.SystemSettingsRepository
import com.android.systemui.volume.VolumePanelDialogReceiver
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.AppVolumeSliderViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job

/** Controls the per-app volume panel. */
class AppVolumePanelViewModel(
    private val scope: CoroutineScope,
    private val onDismiss: () -> Unit,
    audioVolumeInteractor: AudioVolumeInteractor,
    systemSettingsRepository: SystemSettingsRepository,
    private val sliderViewModelFactory: AppVolumeSliderViewModel.Factory,
    private val activityStarter: ActivityStarter,
    broadcastDispatcher: BroadcastDispatcher,
) {

    private val sliders = mutableMapOf<String, Slider>()

    val sliderViewModels: StateFlow<List<AppVolumeSliderViewModel>> =
        systemSettingsRepository
            .boolSetting(Settings.System.SHOW_APP_VOLUME, false)
            .flatMapLatest { isEnabled ->
                if (isEnabled) {
                    audioVolumeInteractor.appVolumeSessions.map { sessions ->
                        sessions.filter { it.isActive }.map { it.packageName }.distinct()
                    }
                } else {
                    flowOf(emptyList())
                }
            }
            .distinctUntilChanged()
            .map(::updateSliders)
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        broadcastDispatcher
            .broadcastFlow(IntentFilter(VolumePanelDialogReceiver.DISMISS_ACTION))
            .onEach { onDismiss() }
            .launchIn(scope)
    }

    fun onDoneClicked() {
        onDismiss()
    }

    fun onSettingsClicked() {
        activityStarter.startActivityDismissingKeyguard(
            /* intent = */ Intent(Settings.ACTION_SOUND_SETTINGS),
            /* onlyProvisioned = */ false,
            /* dismissShade = */ true,
            /* disallowEnterPictureInPictureWhileLaunching = */ false,
            /* callback = */ { onDismiss() },
            /* flags = */ Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            /* animationController = */ null,
            /* userHandle = */ null,
        )
    }

    // Reuse sliders of apps that are still active so they keep their state and icon.
    private fun updateSliders(packageNames: List<String>): List<AppVolumeSliderViewModel> {
        val iterator = sliders.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in packageNames) {
                entry.value.scope.cancel()
                iterator.remove()
            }
        }
        return packageNames.map { sliders.getOrPut(it) { createSlider(it) }.viewModel }
    }

    private fun createSlider(packageName: String): Slider {
        val sliderScope = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        return Slider(sliderScope, sliderViewModelFactory.create(packageName, sliderScope))
    }

    private class Slider(val scope: CoroutineScope, val viewModel: AppVolumeSliderViewModel)

    class Factory
    @Inject
    constructor(
        private val audioVolumeInteractor: AudioVolumeInteractor,
        private val systemSettingsRepository: SystemSettingsRepository,
        private val sliderViewModelFactory: AppVolumeSliderViewModel.Factory,
        private val activityStarter: ActivityStarter,
        private val broadcastDispatcher: BroadcastDispatcher,
    ) {
        fun create(scope: CoroutineScope, onDismiss: () -> Unit): AppVolumePanelViewModel =
            AppVolumePanelViewModel(
                scope,
                onDismiss,
                audioVolumeInteractor,
                systemSettingsRepository,
                sliderViewModelFactory,
                activityStarter,
                broadcastDispatcher,
            )
    }
}
