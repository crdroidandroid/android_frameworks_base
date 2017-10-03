/*
 * Copyright (C) 2018-2026 crDroid Android Project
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

package com.android.systemui.crdroid.batterybar

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import android.util.AttributeSet
import android.util.MathUtils
import android.view.View
import android.view.animation.AccelerateInterpolator
import com.android.systemui.Dependency
import com.android.systemui.tuner.TunerService
import kotlin.math.max
import kotlin.math.min

class BatteryBarController(context: Context, attrs: AttributeSet?) :
    View(context, attrs), TunerService.Tunable {

    private val paint = Paint()

    private var enabled = false
    private var style = STYLE_REGULAR
    private var thickness = 2
    private var color = DEFAULT_COLOR
    private var chargingColor = DEFAULT_CHARGING_COLOR
    private var lowColor = DEFAULT_LOW_COLOR
    private var animateCharging = true
    private var useChargingColor = true
    private var blendColor = true
    private var blendColorReversed = false

    private var level = 0
    private var charging = false
    private var screenOn = true
    private var shown = false

    private var chargerFraction = 0f
    private var lastStep = -1L

    private val chargeAnimator =
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ANIM_DURATION
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { onAnimationFrame(it) }
        }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> onBatteryChanged(intent)
                    Intent.ACTION_SCREEN_OFF -> setScreenOn(false)
                    Intent.ACTION_SCREEN_ON -> setScreenOn(true)
                }
            }
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            ?.let { onBatteryChanged(it) }
        Dependency.get(TunerService::class.java).addTunable(this, *TUNABLES)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        context.unregisterReceiver(receiver)
        Dependency.get(TunerService::class.java).removeTunable(this)
        stopAnimation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyThickness()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        updateAnimation()
    }

    override fun onTuningChanged(key: String?, newValue: String?) {
        when (key) {
            STATUSBAR_BATTERY_BAR -> enabled = TunerService.parseIntegerSwitch(newValue, false)
            STATUSBAR_BATTERY_BAR_STYLE ->
                style = TunerService.parseInteger(newValue, STYLE_REGULAR)
            STATUSBAR_BATTERY_BAR_THICKNESS -> {
                thickness = TunerService.parseInteger(newValue, 2)
                applyThickness()
            }
            STATUSBAR_BATTERY_BAR_COLOR ->
                color = TunerService.parseInteger(newValue, DEFAULT_COLOR)
            STATUSBAR_BATTERY_BAR_CHARGING_COLOR ->
                chargingColor = TunerService.parseInteger(newValue, DEFAULT_CHARGING_COLOR)
            STATUSBAR_BATTERY_BAR_BATTERY_LOW_COLOR ->
                lowColor = TunerService.parseInteger(newValue, DEFAULT_LOW_COLOR)
            STATUSBAR_BATTERY_BAR_ANIMATE ->
                animateCharging = TunerService.parseIntegerSwitch(newValue, true)
            STATUSBAR_BATTERY_BAR_ENABLE_CHARGING_COLOR ->
                useChargingColor = TunerService.parseIntegerSwitch(newValue, true)
            STATUSBAR_BATTERY_BAR_BLEND_COLOR ->
                blendColor = TunerService.parseIntegerSwitch(newValue, true)
            STATUSBAR_BATTERY_BAR_BLEND_COLOR_REVERSE ->
                blendColorReversed = TunerService.parseIntegerSwitch(newValue, false)
            else -> return
        }
        updateAnimation()
        invalidate()
    }

    private fun onBatteryChanged(intent: Intent) {
        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val newLevel = if (scale > 0) (rawLevel * 100 / scale).coerceIn(0, 100) else rawLevel
        val newCharging =
            intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0) ==
                BatteryManager.BATTERY_STATUS_CHARGING
        if (newLevel == level && newCharging == charging) return
        level = newLevel
        charging = newCharging
        updateAnimation()
        invalidate()
    }

    private fun setScreenOn(on: Boolean) {
        screenOn = on
        updateAnimation()
    }

    private fun applyThickness() {
        val lp = layoutParams ?: return
        val px = (resources.displayMetrics.density * thickness + 0.5f).toInt()
        if (lp.height != px) {
            lp.height = px
            layoutParams = lp
        }
    }

    private fun updateAnimation() {
        val run =
            enabled && animateCharging && charging && level < 100 && screenOn && shown &&
                isAttachedToWindow
        if (run) {
            if (!chargeAnimator.isStarted) chargeAnimator.start()
        } else if (chargeAnimator.isStarted) {
            stopAnimation()
            invalidate()
        }
    }

    private fun stopAnimation() {
        chargeAnimator.cancel()
        lastStep = -1L
    }

    private fun onAnimationFrame(animator: ValueAnimator) {
        // Only redraw when the 60fps step changes so the display isn't held at its peak rate.
        val step = (animator.currentPlayTime % ANIM_DURATION) / ANIM_FRAME_MS
        if (step == lastStep) return
        lastStep = step
        chargerFraction =
            CHARGER_INTERPOLATOR.getInterpolation(step * ANIM_FRAME_MS / ANIM_DURATION.toFloat())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!enabled || width == 0 || height == 0) return
        paint.color = colorForLevel()
        val w = width.toFloat()
        val showCharger = chargeAnimator.isStarted
        when (style) {
            STYLE_SYMMETRIC -> {
                drawSegment(canvas, w / 2, w / 2, -1, showCharger)
                drawSegment(canvas, w / 2, w / 2, 1, showCharger)
            }
            STYLE_REVERSE -> drawSegment(canvas, w, w, -1, showCharger)
            else -> drawSegment(canvas, 0f, w, 1, showCharger)
        }
    }

    private fun drawSegment(
        canvas: Canvas,
        origin: Float,
        length: Float,
        dir: Int,
        showCharger: Boolean,
    ) {
        val fill = length * level / 100f
        drawSpan(canvas, origin, dir, 0f, fill)
        if (showCharger) {
            val chargerWidth = CHARGER_WIDTH_DP * resources.displayMetrics.density
            val pos = MathUtils.lerp(length, fill, chargerFraction)
            drawSpan(canvas, origin, dir, pos, min(pos + chargerWidth, length))
        }
    }

    private fun drawSpan(canvas: Canvas, origin: Float, dir: Int, from: Float, to: Float) {
        if (to <= from) return
        val a = origin + dir * from
        val b = origin + dir * to
        canvas.drawRect(min(a, b), 0f, max(a, b), height.toFloat(), paint)
    }

    private fun colorForLevel(): Int =
        when {
            charging && useChargingColor -> chargingColor
            blendColor -> blendColors(color, lowColor, blendColorReversed, level)
            level > BATTERY_LOW_VALUE -> color
            else -> lowColor
        }

    companion object {
        const val STYLE_REGULAR = 0
        const val STYLE_SYMMETRIC = 1
        const val STYLE_REVERSE = 2

        private const val ANIM_DURATION = 1000L
        private const val ANIM_FRAME_MS = 1000L / 60
        private const val CHARGER_WIDTH_DP = 4f
        private const val BATTERY_LOW_VALUE = 20

        private const val DEFAULT_COLOR = 0xff76c124.toInt()
        private const val DEFAULT_CHARGING_COLOR = 0xffffc90f.toInt()
        private const val DEFAULT_LOW_COLOR = 0xfff90028.toInt()

        private val CHARGER_INTERPOLATOR = AccelerateInterpolator()

        private const val STATUSBAR_BATTERY_BAR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR
        private const val STATUSBAR_BATTERY_BAR_STYLE =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_STYLE
        private const val STATUSBAR_BATTERY_BAR_THICKNESS =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_THICKNESS
        private const val STATUSBAR_BATTERY_BAR_COLOR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_COLOR
        private const val STATUSBAR_BATTERY_BAR_CHARGING_COLOR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_CHARGING_COLOR
        private const val STATUSBAR_BATTERY_BAR_BATTERY_LOW_COLOR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_BATTERY_LOW_COLOR
        private const val STATUSBAR_BATTERY_BAR_ANIMATE =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_ANIMATE
        private const val STATUSBAR_BATTERY_BAR_ENABLE_CHARGING_COLOR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_ENABLE_CHARGING_COLOR
        private const val STATUSBAR_BATTERY_BAR_BLEND_COLOR =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_BLEND_COLOR
        private const val STATUSBAR_BATTERY_BAR_BLEND_COLOR_REVERSE =
            "system:" + Settings.System.STATUSBAR_BATTERY_BAR_BLEND_COLOR_REVERSE

        private val TUNABLES =
            arrayOf(
                STATUSBAR_BATTERY_BAR,
                STATUSBAR_BATTERY_BAR_STYLE,
                STATUSBAR_BATTERY_BAR_THICKNESS,
                STATUSBAR_BATTERY_BAR_COLOR,
                STATUSBAR_BATTERY_BAR_CHARGING_COLOR,
                STATUSBAR_BATTERY_BAR_BATTERY_LOW_COLOR,
                STATUSBAR_BATTERY_BAR_ANIMATE,
                STATUSBAR_BATTERY_BAR_ENABLE_CHARGING_COLOR,
                STATUSBAR_BATTERY_BAR_BLEND_COLOR,
                STATUSBAR_BATTERY_BAR_BLEND_COLOR_REVERSE,
            )

        private fun blendColors(
            fullColor: Int,
            emptyColor: Int,
            reversed: Boolean,
            percent: Int,
        ): Int {
            val full = FloatArray(3)
            val empty = FloatArray(3)
            Color.colorToHSV(fullColor, full)
            Color.colorToHSV(emptyColor, empty)
            val factor = percent / 100f
            var hue =
                if (reversed) {
                    if (empty[0] < full[0]) empty[0] += 360f
                    empty[0] - (empty[0] - full[0]) * factor
                } else {
                    if (empty[0] > full[0]) full[0] += 360f
                    empty[0] + (full[0] - empty[0]) * factor
                }
            if (hue > 360f) hue -= 360f else if (hue < 0f) hue += 360f
            val hsv =
                floatArrayOf(
                    hue,
                    empty[1] + (full[1] - empty[1]) * factor,
                    empty[2] + (full[2] - empty[2]) * factor,
                )
            val emptyAlpha = Color.alpha(emptyColor)
            val alpha = (emptyAlpha + (Color.alpha(fullColor) - emptyAlpha) * factor).toInt()
            return Color.HSVToColor(alpha, hsv)
        }
    }
}
