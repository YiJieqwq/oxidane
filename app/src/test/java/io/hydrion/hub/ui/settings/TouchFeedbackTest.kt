package io.hydrion.hub.ui.settings

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.R
import io.hydrion.hub.ui.ProvideTouchFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
class TouchFeedbackTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun settingsSyncAcrossWindowsAndGateEvenGesturesAlreadyInProgress() {
        val delegate = TouchRecorder()
        val events = delegate.pulses
        val generation = mutableIntStateOf(0)
        lateinit var current: HapticFeedback
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalHapticFeedback provides delegate) {
                    key(generation.intValue) {
                        Column(Modifier.fillMaxSize()) {
                            listOf("vibration", "震动").forEach { query ->
                                Box(Modifier.weight(1f)) {
                                    ProvideTouchFeedback {
                                        val feedback = LocalHapticFeedback.current
                                        SideEffect { current = feedback }
                                        SettingsHome(query, {}, { fail("The switch must not navigate") }, {})
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val rows = ui.onAllNodesWithText("Haptic feedback").assertCountEquals(2)
        rows[0].assertIsOn()
        rows[1].assertIsOn()
        val held = ui.runOnIdle { current.also { it.performHapticFeedback(HapticFeedbackType.LongPress) } }
        rows[0].performClick().assertIsOff()
        rows[1].assertIsOff()
        ui.runOnIdle {
            held.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            assertEquals(listOf(HapticFeedbackType.LongPress), events)
            generation.intValue++
        }
        rows[0].assertIsOff()
        rows[1].assertIsOff()
        ui.runOnIdle { current.performHapticFeedback(HapticFeedbackType.KeyboardTap) }
        rows[1].performClick().assertIsOn()
        rows[0].assertIsOn()
        ui.runOnIdle {
            current.performHapticFeedback(HapticFeedbackType.ContextClick)
            assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.ToggleOn, HapticFeedbackType.ContextClick), events)
        }
    }

    @Test fun aLateCompletionDoesNotBuzzInTheBackgroundOrReplayWhenResumed() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val platform = TouchRecorder()
        val events = platform.pulses
        lateinit var feedback: HapticFeedback
        ui.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            ui.activity.setContent {
                CompositionLocalProvider(LocalHapticFeedback provides platform, LocalLifecycleOwner provides owner) {
                    ProvideTouchFeedback {
                        val current = LocalHapticFeedback.current
                        SideEffect { feedback = current }
                    }
                }
            }
        }
        ui.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            feedback.performHapticFeedback(HapticFeedbackType.Confirm)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            feedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        }
        ui.runOnIdle { assertEquals(listOf(HapticFeedbackType.KeyboardTap), events) }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h620dp-night-xhdpi")
    fun switchHasOneActionInGeneralAndTheDisabledAccountRowStaysDisabled() {
        ui.runOnIdle {
            ui.activity.setContent { ProvideTouchFeedback { SettingsHome("", {}, {}, {}) } }
        }
        ui.onNodeWithText(ui.activity.getString(R.string.settings_signed_in_accounts)).assertIsNotEnabled()
        ui.onNodeWithText("触感反馈").performScrollTo().assertIsDisplayed().assertIsOn()
            .performClick().assertIsOff()
        ui.onNodeWithText(ui.activity.getString(R.string.settings_style)).assertHasClickAction()
    }
}
