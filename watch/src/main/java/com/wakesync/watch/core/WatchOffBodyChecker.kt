package com.wakesync.watch.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Zero-standby-drain on-demand off-body checker (reusing APK9's proven pattern).
 * Registers TYPE_LOW_LATENCY_OFFBODY_DETECT only at the exact alarm moment for <=450ms,
 * then unregisters immediately.
 */
object WatchOffBodyChecker {

    private const val TYPE_LOW_LATENCY_OFFBODY_DETECT = 34

    fun hasOffBodySensor(context: Context): Boolean {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
        return sm.getDefaultSensor(TYPE_LOW_LATENCY_OFFBODY_DETECT) != null
    }

    suspend fun checkIsOffWristOnce(context: Context, timeoutMs: Long = 450L): Boolean? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val sensor = sm.getDefaultSensor(TYPE_LOW_LATENCY_OFFBODY_DETECT) ?: return null

        val result = CompletableDeferred<Boolean?>()
        val thread = HandlerThread("WakeSyncOffBody").apply { start() }
        val handler = Handler(thread.looper)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val v = event?.values?.firstOrNull() ?: return
                // Android spec: 0.0 = off-body, 1.0 = on-body
                result.complete(v < 0.5f)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val registered = runCatching {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
        }.getOrDefault(false)

        if (!registered) {
            runCatching { thread.quitSafely() }
            return null
        }

        return try {
            withTimeoutOrNull(timeoutMs) { result.await() }
        } finally {
            runCatching { sm.unregisterListener(listener) }
            runCatching { thread.quitSafely() }
        }
    }
}
