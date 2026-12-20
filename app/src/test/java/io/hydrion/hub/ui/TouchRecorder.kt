package io.hydrion.hub.ui

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import org.junit.Assert.assertEquals

internal class TouchRecorder : HapticFeedback {
    val pulses = mutableListOf<HapticFeedbackType>()

    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        pulses += hapticFeedbackType
    }

    fun expect(expected: HapticFeedbackType) = expect(listOf(expected))

    fun expect(expected: List<HapticFeedbackType> = emptyList()) {
        assertEquals(expected, pulses)
        pulses.clear()
    }
}
