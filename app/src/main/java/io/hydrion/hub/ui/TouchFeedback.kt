package io.hydrion.hub.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

private const val Enabled = "enabled"
private val SharedPreferences.touchEnabled get() = getBoolean(Enabled, true)

@Composable
private fun rememberTouchPreferences(): SharedPreferences {
    val app = LocalContext.current.applicationContext
    return remember(app) { app.getSharedPreferences("touch_feedback", Context.MODE_PRIVATE) }
}

@Composable
internal fun ProvideTouchFeedback(content: @Composable () -> Unit) {
    val preferences = rememberTouchPreferences()
    val platform = LocalHapticFeedback.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val feedback = remember(preferences, platform, lifecycle) {
        object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                // An ongoing gesture can outlive a settings change in another window.
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && preferences.touchEnabled) {
                    platform.performHapticFeedback(hapticFeedbackType)
                }
            }
        }
    }
    CompositionLocalProvider(LocalHapticFeedback provides feedback, content = content)
}

internal class TouchFeedbackSetting(val enabled: Boolean, val onChange: (Boolean) -> Unit)

@Composable
internal fun touchFeedbackSetting(): TouchFeedbackSetting {
    val preferences = rememberTouchPreferences()
    val enabled by produceState(preferences.touchEnabled, preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            value = preferences.touchEnabled
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        value = preferences.touchEnabled
        awaitDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val haptics = LocalHapticFeedback.current
    return TouchFeedbackSetting(enabled) { checked ->
        if (checked != preferences.touchEnabled) {
            preferences.edit { putBoolean(Enabled, checked) }
            if (checked) haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
        }
    }
}
