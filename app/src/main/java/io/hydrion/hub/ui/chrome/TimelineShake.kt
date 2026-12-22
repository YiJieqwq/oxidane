package io.hydrion.hub.ui.chrome

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.sqrt

/** Reject isolated bumps. A deliberate shake has two quick reversals on roughly the same axis. */
internal class TimelineShakeDetector {
    private var previous = -1L
    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var strokeX = 0f
    private var strokeY = 0f
    private var strokeZ = 0f
    private var strokeTime = 0L
    private var strokes = 0
    private var quietUntil = 0L
    private var releasedAt = -1L
    var touching = false
        private set

    fun touch(pressed: Boolean, time: Long) {
        touching = pressed
        strokes = 0
        // The UI thread can receive sensor samples from the drag after ACTION_UP.
        if (!pressed) releasedAt = time
    }

    fun reset() {
        previous = -1L
        strokes = 0
    }

    // Sensor timestamps are monotonic nanoseconds. Estimate gravity with a time-based
    // low pass so portrait, landscape and different sampling rates behave alike.
    fun sample(time: Long, x: Float, y: Float, z: Float): Boolean {
        if (time <= releasedAt || time <= previous || !x.isFinite() || !y.isFinite() || !z.isFinite()) return false
        val elapsed = time - previous
        val first = previous < 0
        previous = time
        if (first || elapsed > 400_000_000L) {
            gravityX = x
            gravityY = y
            gravityZ = z
            strokes = 0
            return false
        }
        val weight = elapsed / (300_000_000f + elapsed)
        gravityX += weight * (x - gravityX)
        gravityY += weight * (y - gravityY)
        gravityZ += weight * (z - gravityZ)
        val dx = x - gravityX
        val dy = y - gravityY
        val dz = z - gravityZ
        val power = dx * dx + dy * dy + dz * dz
        if (power < 12f * 12f) return false
        if (touching || time < quietUntil) {
            // Require an actual pause, even if one shake continues for several seconds.
            quietUntil = time + QuietNanos
            return false
        }
        val magnitude = sqrt(power)
        if (time - strokeTime > 320_000_000L) strokes = 0
        if (strokes != 0) {
            if (time - strokeTime < 50_000_000L) return false
            val dot = dx * strokeX + dy * strokeY + dz * strokeZ
            if (dot > -.5f * magnitude) return false
        }
        strokeX = dx / magnitude
        strokeY = dy / magnitude
        strokeZ = dz / magnitude
        strokeTime = time
        if (++strokes < 3) return false
        strokes = 0
        quietUntil = time + QuietNanos
        return true
    }

    private companion object {
        const val QuietNanos = 750_000_000L
    }
}

@Composable
internal fun TimelineShakeEffect(rail: TimelineRailSetting) {
    if (!LocalWindowInfo.current.isWindowFocused) return
    val app = LocalContext.current.applicationContext
    val manager = remember(app) { app.getSystemService(SensorManager::class.java) } ?: return
    val sensor = remember(manager) { manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } ?: return
    LifecycleResumeEffect(manager, sensor, rail) {
        var active = true
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (active && v.size >= 3 && rail.detector.sample(event.timestamp, v[0], v[1], v[2])) rail.switch()
            }
        }
        val registered = try {
            manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        } catch (_: SecurityException) {
            // A restricted device can still use the menu.
            false
        }
        onPauseOrDispose {
            active = false
            if (registered) manager.unregisterListener(listener)
            rail.detector.reset()
        }
    }
}
