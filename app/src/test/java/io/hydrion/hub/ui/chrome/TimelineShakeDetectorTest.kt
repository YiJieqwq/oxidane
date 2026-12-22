package io.hydrion.hub.ui.chrome

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class TimelineShakeDetectorTest {
    private val detector = TimelineShakeDetector()
    private var ms = 0L

    private fun sample(x: Float = 0f, y: Float = 0f, z: Float = 9.81f, step: Long = 20L): Boolean {
        ms += step
        return detector.sample(ms * 1_000_000L, x, y, z)
    }

    @Test fun walkingRotationIsolatedBumpsAndSameDirectionPulsesDoNotSwitch() {
        repeat(100) { n ->
            val angle = n * PI / 100
            assertFalse(sample(0f, (9.81 * sin(angle)).toFloat(), (9.81 * cos(angle)).toFloat()))
        }
        repeat(140) { n -> assertFalse(sample((6 * sin(n * .3)).toFloat(), 0f, -9.81f)) }
        assertFalse(sample(step = 800))
        assertFalse(sample(35f))
        assertFalse(sample(-25f))
        repeat(50) { assertFalse(sample()) }
        repeat(8) {
            assertFalse(sample(17f))
            repeat(5) { assertFalse(sample()) }
        }
    }

    @Test fun sustainedMotionOnlyFlipsOnceAndAQuietIntervalRearmsIt() {
        repeat(5) { assertFalse(sample()) }
        fun shake(step: Long, duration: Int) = (0 until duration step step.toInt()).count { t ->
            val a = (22 * sin(t * 2 * PI / 260)).toFloat()
            sample(x = a * .6f, y = a * .8f, step = step)
        }
        assertEquals(1, shake(20, 3000))
        repeat(50) { assertFalse(sample()) }
        assertEquals(1, shake(40, 600))
    }

    @Test fun twoReversalsWorkWithGravityOnAnyAxis() {
        assertFalse(sample(9.81f, 0f, 0f))
        assertFalse(sample(9.81f, 0f, -19f, 90))
        assertFalse(sample(9.81f, 0f, 19f, 90))
        assertTrue(sample(9.81f, 0f, -19f, 90))
    }

    @Test fun aTouchOrInterruptionDiscardsPartlyRecognizedMotion() {
        assertFalse(sample())
        assertFalse(sample(21f, step = 90))
        assertFalse(sample(-21f, step = 90))
        detector.touch(true, ms * 1_000_000L)
        repeat(10) { assertFalse(sample(if (it % 2 == 0) 20f else -20f, step = 90)) }
        detector.touch(false, ms * 1_000_000L)
        repeat(12) { assertFalse(sample(if (it % 2 == 0) 20f else -20f, step = 90)) }
        repeat(50) { assertFalse(sample()) }
        assertFalse(sample(22f, step = 90))
        assertFalse(sample(-22f, step = 90))
        assertTrue(sample(22f, step = 90))
    }

    @Test fun lateSamplesFromAHeldRailCannotSwitchOnRelease() {
        detector.touch(true, 0L)
        detector.touch(false, 400_000_000L)
        assertFalse(sample())
        repeat(4) { assertFalse(sample(if (it % 2 == 0) 20f else -20f, step = 90)) }
        assertFalse(sample(step = 40))
        assertFalse(sample(22f, step = 90))
        assertFalse(sample(-22f, step = 90))
        assertTrue(sample(22f, step = 90))
    }

    @Test fun interruptionAndLongGapDiscardPartialShakes() {
        assertFalse(sample())
        assertFalse(sample(22f, step = 90))
        assertFalse(sample(-22f, step = 90))
        detector.reset()
        assertFalse(sample())
        assertFalse(sample(22f, step = 90))
        assertFalse(sample(-22f, step = 90))
        assertFalse(sample(22f, step = 700))
    }
}
