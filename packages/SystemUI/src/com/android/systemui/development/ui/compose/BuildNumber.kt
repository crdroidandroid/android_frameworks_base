/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.development.ui.compose

import android.text.format.Formatter
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.android.systemui.development.ui.viewmodel.BuildNumberViewModel
import com.android.systemui.lifecycle.rememberViewModel
import com.android.systemui.qs.ui.compose.borderOnFocus
import com.android.systemui.res.R

@Composable
fun BuildNumber(
    viewModelFactory: BuildNumberViewModel.Factory,
    modifier: Modifier = Modifier,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val viewModel = rememberViewModel(traceName = "BuildNumber") { viewModelFactory.create() }

    BuildNumber(viewModel, modifier, textColor)
}

@Composable
fun BuildNumber(
    viewModel: BuildNumberViewModel,
    modifier: Modifier,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    if (viewModel.showDataUsage) {
        DataUsage(viewModel, modifier, textColor)
    } else {
        Spacer(modifier)
    }
}

@Composable
private fun DataUsage(viewModel: BuildNumberViewModel, modifier: Modifier, textColor: Color) {
    val usage = viewModel.dataUsage
    if (usage == null) {
        Spacer(modifier)
        return
    }

    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val period = stringResource(if (usage.weekly) R.string.usage_data_weekly else R.string.usage_data)
    val label =
        usage.label
            ?: stringResource(
                if (usage.isWifi) R.string.usage_wifi_default_suffix
                else R.string.usage_data_default_suffix
            )
    val text =
        remember(usage.bytes, period, label) {
            val size = Formatter.formatFileSize(context, usage.bytes, Formatter.FLAG_IEC_UNITS)
            "$size $period ($label)"
        }
    val openSettingsLabel = stringResource(R.string.usage_data_open_settings_a11y_action)
    val canCycle = usage.canCycleSubscription && !usage.isWifi

    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        modifier =
            modifier
                .borderOnFocus(
                    color = MaterialTheme.colorScheme.secondary,
                    cornerSize = CornerSize(1.dp),
                )
                .focusable()
                .wrapContentWidth()
                .pointerInput(viewModel, canCycle) {
                    detectTapGestures(
                        onTap = { viewModel.onDataUsageClick() },
                        onDoubleTap =
                            if (canCycle) {
                                { _ -> viewModel.onDataUsageDoubleClick() }
                            } else {
                                null
                            },
                        onLongPress = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            viewModel.onDataUsageLongPress()
                        },
                    )
                }
                .semantics {
                    onClick {
                        viewModel.onDataUsageClick()
                        true
                    }
                    onLongClick(openSettingsLabel) {
                        viewModel.onDataUsageLongPress()
                        true
                    }
                }
                .basicMarquee(iterations = 1, initialDelayMillis = 2000)
                .minimumInteractiveComponentSize(),
        color = textColor,
        maxLines = 1,
    )
}
