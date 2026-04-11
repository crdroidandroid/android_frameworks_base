/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.ui

import android.content.Context
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.compositionContext
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.android.systemui.lifecycle.ViewLifecycleOwner

/** Compose host with its own lifecycle, so it survives being moved between window roots. */
class IslandComposeView(context: Context) : FrameLayout(context) {

    private var lifecycleOwner: ViewLifecycleOwner? = null

    private val composeView =
        ComposeView(context).also {
            it.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

    override fun onAttachedToWindow() {
        val owner = ViewLifecycleOwner(this)
        val savedState =
            object : SavedStateRegistryOwner {
                private val controller =
                    SavedStateRegistryController.create(this).apply { performRestore(null) }
                override val savedStateRegistry = controller.savedStateRegistry
                override val lifecycle: Lifecycle
                    get() = owner.lifecycle
            }
        owner.onCreate()
        lifecycleOwner = owner
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(savedState)
        compositionContext = createLifecycleAwareWindowRecomposer(lifecycle = owner.lifecycle)
        super.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        lifecycleOwner?.onDestroy()
        lifecycleOwner = null
        setViewTreeLifecycleOwner(null)
        setViewTreeSavedStateRegistryOwner(null)
        compositionContext = null
    }

    fun setContent(content: @Composable () -> Unit) {
        composeView.setContent(content)
    }
}
