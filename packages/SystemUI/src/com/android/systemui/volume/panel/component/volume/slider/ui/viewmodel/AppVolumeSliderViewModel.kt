/*
 * Copyright (C) 2024 The Android Open Source Project
 *           (C) 2026 The LibreMobileOS Foundation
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

package com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel

import android.content.Context
import android.content.pm.PackageManager
import com.android.settingslib.volume.domain.interactor.AudioVolumeInteractor
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.common.shared.model.asIcon
import com.android.systemui.dagger.qualifiers.UiBackground
import com.android.systemui.haptics.slider.SliderHapticFeedbackFilter
import com.android.systemui.haptics.slider.compose.ui.SliderHapticsViewModel
import com.android.systemui.settings.UserTracker
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Models the volume slider of a single app. */
class AppVolumeSliderViewModel
@AssistedInject
constructor(
    @Assisted private val packageName: String,
    @Assisted private val coroutineScope: CoroutineScope,
    @UiBackground private val uiBackgroundContext: CoroutineContext,
    private val context: Context,
    private val userTracker: UserTracker,
    private val audioVolumeInteractor: AudioVolumeInteractor,
    private val hapticsViewModelFactory: SliderHapticsViewModel.Factory,
) : SliderViewModel {

    private val volumeChanges = Channel<Float>(Channel.CONFLATED)
    private val muteChanges = Channel<Boolean>(Channel.CONFLATED)
    private val mutableSlider = MutableStateFlow<SliderState>(SliderState.Empty)
    private var isTracking = false

    override val slider: StateFlow<SliderState> = mutableSlider.asStateFlow()

    init {
        volumeChanges
            .receiveAsFlow()
            .onEach { audioVolumeInteractor.setAppVolume(packageName, it) }
            .launchIn(coroutineScope)
        muteChanges
            .receiveAsFlow()
            .onEach { audioVolumeInteractor.setAppMuted(packageName, it) }
            .launchIn(coroutineScope)

        coroutineScope.launch {
            val (label, icon) = withContext(uiBackgroundContext) { loadLabelAndIcon() }
            audioVolumeInteractor
                .getAppVolume(packageName)
                .filterNotNull()
                .distinctUntilChanged()
                .collect { appVolume ->
                    // Keep local state while dragging to avoid the poll fighting the user.
                    if (isTracking && mutableSlider.value is State) return@collect
                    mutableSlider.value =
                        State(
                            volume = appVolume.volume,
                            isMuted = appVolume.isMuted,
                            icon = icon,
                            label = label,
                        )
                }
        }
    }

    override fun onValueChanged(state: SliderState, newValue: Float) {
        val current = mutableSlider.value as? State ?: return
        isTracking = true
        val unmute = newValue > 0f && current.isMuted
        mutableSlider.value = current.copy(volume = newValue, isMuted = current.isMuted && !unmute)
        volumeChanges.trySend(newValue)
        if (unmute) muteChanges.trySend(false)
    }

    override fun onValueChangeFinished() {
        isTracking = false
    }

    override fun toggleMuted(state: SliderState) {
        val current = mutableSlider.value as? State ?: return
        val mute = !current.isMuted
        mutableSlider.value = current.copy(isMuted = mute)
        muteChanges.trySend(mute)
    }

    override fun getSliderHapticsViewModelFactory(): SliderHapticsViewModel.Factory? =
        if (mutableSlider.value != SliderState.Empty) hapticsViewModelFactory else null

    private fun loadLabelAndIcon(): Pair<String, Icon.Loaded> {
        val pm = context.packageManager
        val info =
            try {
                pm.getApplicationInfoAsUser(packageName, 0, userTracker.userId)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        val label = info?.let { pm.getApplicationLabel(it).toString() } ?: packageName
        val drawable = info?.let { pm.getApplicationIcon(it) } ?: pm.defaultActivityIcon
        return label to
            drawable.asIcon(
                contentDescription = ContentDescription.Loaded(label),
                isBitmapImage = true,
            )
    }

    private data class State(
        val volume: Float,
        val isMuted: Boolean,
        override val icon: Icon.Loaded?,
        override val label: String,
    ) : SliderState {
        override val value: Float = if (isMuted) 0f else volume
        override val valueRange: ClosedFloatingPointRange<Float> = 0f..1f
        override val step: Float = 0.05f
        override val hapticFilter: SliderHapticFeedbackFilter = SliderHapticFeedbackFilter()
        override val isEnabled: Boolean = true
        override val disabledMessage: String? = null
        override val isMutable: Boolean = true
        override val a11yContentDescription: String = label
        override val a11yClickDescription: String? = null
        override val a11yStateDescription: String? = null
    }

    @AssistedFactory
    interface Factory {
        fun create(packageName: String, coroutineScope: CoroutineScope): AppVolumeSliderViewModel
    }
}
