/*
 * Copyright (C) 2025 The AxionAOSP Project
 *           (C) 2026 Lunaris AOSP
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
package com.android.systemui.pulse

import android.content.Context
import kotlin.math.log10
import kotlin.math.roundToInt

class PulseEngine(
    private val context: Context,
    private val settingsRepo: PulseSettingsRepository,
    private val onDataProcessed: (FloatArray) -> Unit
) {
    private var fftAverage: Array<FFTAverage> = emptyArray()

    fun processFFT(data: ByteArray) {
        val barCount = settingsRepo.getBarCount()
        if (fftAverage.size != barCount) {
            fftAverage = Array(barCount) { FFTAverage() }
        }
        val heightMultiplier = settingsRepo.getHeightMultiplier()
        val output = FloatArray(barCount)
        for (i in 0 until barCount) {
            val realIndex = i * 2 + 2
            val imagIndex = i * 2 + 3
            if (realIndex >= data.size || imagIndex >= data.size) continue
            val rfk = data[realIndex].toInt()
            val ifk = data[imagIndex].toInt()
            val magnitude = (rfk * rfk + ifk * ifk).toFloat()
            var dbValue = if (magnitude > 0) (10 * log10(magnitude.toDouble())).toInt() else 0
            dbValue = fftAverage[i].average(dbValue)
            output[i] = dbValue * FUDGE_FACTOR * heightMultiplier
        }
        onDataProcessed(output)
    }

    fun stop() {
        fftAverage = emptyArray()
    }

    companion object {
        private const val FUDGE_FACTOR = 20f
        const val FULL_SCALE_HEIGHT = 45f * FUDGE_FACTOR
    }

    private class FFTAverage {
        companion object {
            private const val WINDOW_LENGTH = 2
        }

        private val window = FloatArray(WINDOW_LENGTH)
        private var count = 0
        private var index = 0
        private var average = 0f

        fun average(db: Int): Int {
            val newVal = db / WINDOW_LENGTH.toFloat()
            if (count == WINDOW_LENGTH) average -= window[index] else count++
            window[index] = newVal
            average += newVal
            index = (index + 1) % WINDOW_LENGTH
            return average.roundToInt()
        }
    }
}
