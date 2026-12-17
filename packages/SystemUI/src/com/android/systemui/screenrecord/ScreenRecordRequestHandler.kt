/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.screenrecord

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.StopReason
import android.os.UserHandle
import com.android.systemui.CoreStartable
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import java.util.concurrent.Executor
import javax.inject.Inject

/** Lets trusted system apps start, stop and watch screen recording. */
@SysUISingleton
class ScreenRecordRequestHandler
@Inject
constructor(
    private val context: Context,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val controller: ScreenRecordUxController,
    @Main private val mainExecutor: Executor,
) : CoreStartable {

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_TOGGLE -> toggle()
                    ACTION_STOP -> stop()
                    ACTION_QUERY -> sendState()
                }
            }
        }

    private val callback =
        object : ScreenRecordUxController.StateChangeCallback {
            override fun onCountdown(millisUntilFinished: Long) {
                if (countingDown) return
                countingDown = true
                sendState()
            }

            override fun onCountdownEnd() {
                countingDown = false
                sendState()
            }

            override fun onRecordingStart() = sendState()

            override fun onRecordingEnd() = sendState()
        }

    private var countingDown = false

    override fun start() {
        controller.addCallback(callback)
        broadcastDispatcher.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(ACTION_TOGGLE)
                addAction(ACTION_STOP)
                addAction(ACTION_QUERY)
            },
            executor = mainExecutor,
            user = UserHandle.ALL,
            flags = Context.RECEIVER_EXPORTED,
            permission = PERMISSION,
        )
    }

    private fun toggle() {
        when {
            controller.isStarting -> controller.cancelCountdown()
            controller.isRecording -> controller.stopRecording(StopReason.STOP_QS_TILE)
            else -> controller.createScreenRecordDialog(null).show()
        }
    }

    private fun stop() {
        when {
            controller.isStarting -> controller.cancelCountdown()
            controller.isRecording -> controller.stopRecording(StopReason.STOP_QS_TILE)
        }
    }

    private fun sendState() {
        context.sendBroadcastAsUser(
            Intent(ACTION_STATE)
                .putExtra(EXTRA_RECORDING, controller.isRecording)
                .putExtra(EXTRA_STARTING, controller.isStarting),
            UserHandle.ALL,
            PERMISSION,
        )
    }

    companion object {
        private const val PERMISSION = "com.android.systemui.permission.SELF"
        const val ACTION_TOGGLE = "com.android.systemui.screenrecord.action.TOGGLE"
        const val ACTION_STOP = "com.android.systemui.screenrecord.action.STOP"
        const val ACTION_QUERY = "com.android.systemui.screenrecord.action.QUERY"
        const val ACTION_STATE = "com.android.systemui.screenrecord.action.STATE"
        const val EXTRA_RECORDING = "recording"
        const val EXTRA_STARTING = "starting"
    }
}
