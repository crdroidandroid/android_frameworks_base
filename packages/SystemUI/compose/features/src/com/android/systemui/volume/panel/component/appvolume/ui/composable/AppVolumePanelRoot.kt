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

package com.android.systemui.volume.panel.component.appvolume.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.PlatformButton
import com.android.compose.PlatformOutlinedButton
import com.android.compose.PlatformSliderDefaults
import com.android.systemui.compose.modifiers.sysuiResTag
import com.android.systemui.res.R
import com.android.systemui.volume.panel.component.appvolume.ui.viewmodel.AppVolumePanelViewModel
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.AppVolumeSliderViewModel
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.SliderState
import com.android.systemui.volume.panel.component.volume.ui.composable.VolumeSlider
import com.android.systemui.volume.panel.component.volume.ui.composable.VolumeSliderColors

private const val AppVolumePanelTestTag = "AppVolumePanel"
private val padding = 24.dp

@Composable
fun AppVolumePanelRoot(viewModel: AppVolumePanelViewModel, modifier: Modifier = Modifier) {
    val title = stringResource(R.string.app_volume)
    val sliderViewModels by viewModel.sliderViewModels.collectAsStateWithLifecycle()

    Column(
        modifier =
            modifier
                .sysuiResTag(AppVolumePanelTestTag)
                .semantics { paneTitle = title }
                .padding(start = padding, top = padding, end = padding, bottom = 20.dp)
                .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(padding),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )

        if (sliderViewModels.isEmpty()) {
            Text(
                text = stringResource(R.string.app_volume_no_active_apps),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        } else {
            Column(
                modifier =
                    Modifier.weight(weight = 1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                for (sliderViewModel in sliderViewModels) {
                    key(sliderViewModel) { AppVolumeSlider(sliderViewModel) }
                }
            }
        }

        Row(
            modifier = Modifier.heightIn(min = 48.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlatformOutlinedButton(onClick = viewModel::onSettingsClicked) {
                Text(text = stringResource(R.string.volume_panel_dialog_settings_button))
            }
            PlatformButton(onClick = viewModel::onDoneClicked) {
                Text(text = stringResource(R.string.inline_done_button))
            }
        }
    }
}

@Composable
private fun AppVolumeSlider(viewModel: AppVolumeSliderViewModel) {
    val state by viewModel.slider.collectAsStateWithLifecycle()
    if (state == SliderState.Empty) return
    VolumeSlider(
        state = state,
        onValueChange = { viewModel.onValueChanged(state, it) },
        onIconTapped = { viewModel.toggleMuted(state) },
        sliderColors = PlatformSliderDefaults.defaultPlatformSliderColors(),
        modifier = Modifier.fillMaxWidth(),
        hapticsViewModelFactory = viewModel.getSliderHapticsViewModelFactory(),
        onValueChangeFinished = viewModel::onValueChangeFinished,
        materialSliderColors = VolumeSliderColors.Defaults,
    )
}
