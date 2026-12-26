package com.wakesync.watch.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import com.wakesync.shared.VibrationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure-vibration silent wake-up engine for dual-chip round Android watches:
 * 1. Zero audio output (and temporarily mutes STREAM_ALARM during the 1-second system
 *    timer wakeup handoff so even the system countdown makes 0 sound).
 * 2. Sleep-mode aware: checks `sleep_mode` system setting; if active, attempts to toggle
 *    or falls back gracefully so either our custom linear-motor waveform OR the whitelisted
 *    system countdown vibrates silently without ever failing to wake the user.
 * 3. Beat-by-beat coroutine haptic loop (immune to system Clock onDestroy calling vibrator.cancel()).
 * 4. Automatic battery-safe timeout stop.
 */
object WatchVibrationEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var activeMode: VibrationMode = VibrationMode.CRESCENDO

    @Volatile
    private var startedAtMs: Long = 0L

    @Volatile
    private var mutedAlarmStreamForWake: Boolean = false

    @Volatile
    private var clearedSleepModeForWake: Boolean = false

    @Volatile
    var keepNativeClockVibratingForSleepMode: Boolean = false
        private set

    @Volatile
    var forceDismissNativeClockNow: Boolean = false
        private set

    private var vibrateJob: Job? = null
    private var timeoutJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun isActive(): Boolean = active

    /**
     * Prepares silent wakeup before firing the 1-second system timer:
     * - Temporarily mutes STREAM_ALARM so CountdownAlertActivity cannot beep.
     * - Checks if Sleep Mode is currently ON; tries to clear it if permitted, otherwise
     *   marks `keepNativeClockVibratingForSleepMode = true` so the whitelisted native clock
     *   continues vibrating silently in Sleep Mode instead of being dismissed prematurely.
     */
    @Synchronized
    fun prepareSilentSleepWake(context: Context): String {
        val appCtx = context.applicationContext
        muteAlarmStreamTemporarily(appCtx)

        val wasSleepMode = WatchBluetoothHelper.isSleepModeActive(appCtx)
        clearedSleepModeForWake = false
        keepNativeClockVibratingForSleepMode = false
        forceDismissNativeClockNow = false

        if (!wasSleepMode) {
            return "常规息屏唤醒（已静音闹钟流）"
        }

        // Try clearing sleep_mode via WRITE_SETTINGS if permitted by ROM
        val cleared = runCatching {
            if (Settings.System.canWrite(appCtx)) {
                Settings.System.putInt(appCtx.contentResolver, "sleep_mode", 0)
                Settings.System.getInt(appCtx.contentResolver, "sleep_mode", 1) == 0
            } else {
                false
            }
        }.getOrDefault(false)

        return if (cleared) {
            clearedSleepModeForWake = true
            "已穿透睡眠模式并解锁第三方强震（0发声）"
        } else {
            keepNativeClockVibratingForSleepMode = true
            "睡眠模式活跃：借用系统时钟白名单纯震动穿透（0发声）"
        }
    }

    @Synchronized
    fun startVibration(
        context: Context,
        mode: VibrationMode,
        autoStopSec: Int,
        onTimeout: () -> Unit = {}
    ) {
        // Cancel any prior loop WITHOUT wiping the sleep-mode/mute wake flags set by prepareSilentSleepWake()
        timeoutJob?.cancel()
        timeoutJob = null
        vibrateJob?.cancel()
        vibrateJob = null
        runCatching { getVibrator(context.applicationContext)?.cancel() }

        active = true
        activeMode = mode
        startedAtMs = System.currentTimeMillis()
        val appCtx = context.applicationContext

        if (!keepNativeClockVibratingForSleepMode) {
            wakeScreenBriefly(appCtx)
            startBeatLoop(appCtx, mode, initialDelayMs = 0L)
        }

        val timeoutMs = autoStopSec.coerceIn(15, 300) * 1000L
        timeoutJob = scope.launch {
            delay(timeoutMs)
            if (active) {
                if (keepNativeClockVibratingForSleepMode) {
                    forceDismissNativeClockNow = true
                }
                stopVibration(appCtx, restoreSleepMode = false)
                onTimeout()
            }
        }
    }

    @Synchronized
    fun requestForceDismissNativeClock() {
        forceDismissNativeClockNow = true
    }

    @Synchronized
    fun clearForceDismissNativeClock() {
        forceDismissNativeClockNow = false
    }

    @Synchronized
    fun reassertVibration(context: Context) {
        if (!active) return
        startBeatLoop(context.applicationContext, activeMode, initialDelayMs = 220L)
    }

    @Synchronized
    fun stopVibration(context: Context, restoreSleepMode: Boolean = false) {
        active = false
        keepNativeClockVibratingForSleepMode = false
        timeoutJob?.cancel()
        timeoutJob = null
        vibrateJob?.cancel()
        vibrateJob = null

        val appCtx = context.applicationContext
        runCatching { getVibrator(appCtx)?.cancel() }
        restoreAlarmStreamMute(appCtx)
        if (restoreSleepMode && clearedSleepModeForWake) {
            runCatching {
                if (Settings.System.canWrite(appCtx)) {
                    Settings.System.putInt(appCtx.contentResolver, "sleep_mode", 1)
                }
            }
        }
        clearedSleepModeForWake = false
        releaseWakeLock()
    }

    fun restoreAlarmStreamMute(context: Context) {
        if (!mutedAlarmStreamForWake) return
        mutedAlarmStreamForWake = false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_UNMUTE, 0)
        }
    }

    private fun muteAlarmStreamTemporarily(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val alreadyMuted = am.isStreamMute(AudioManager.STREAM_ALARM)
            if (!alreadyMuted) {
                am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_MUTE, 0)
                mutedAlarmStreamForWake = true
            }
        }
    }

    private fun startBeatLoop(context: Context, mode: VibrationMode, initialDelayMs: Long) {
        vibrateJob?.cancel()
        vibrateJob = scope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            while (isActive && active) {
                val interactive = pm?.isInteractive == true
                if (interactive) {
                    val elapsedSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
                    val cycleMs = triggerSingleBeat(context, mode, elapsedSec)
                    delay(cycleMs)
                } else {
                    delay(250L)
                }
            }
        }
    }

    private fun triggerSingleBeat(context: Context, mode: VibrationMode, elapsedSec: Long): Long {
        val vibrator = getVibrator(context) ?: return 1500L
        if (!vibrator.hasVibrator()) return 1500L

        val (timings, amplitudes, cycleMs) = when (mode) {
            VibrationMode.CRESCENDO -> {
                val amp = when {
                    elapsedSec < 4L -> 95
                    elapsedSec < 8L -> 160
                    elapsedSec < 14L -> 215
                    else -> 255
                }
                Triple(
                    longArrayOf(0, 260, 180, 260, 180, 360),
                    intArrayOf(0, amp, 0, amp, 0, minOf(255, amp + 20)),
                    1850L
                )
            }

            VibrationMode.STRONG -> Triple(
                longArrayOf(0, 360, 140, 360, 140, 520),
                intArrayOf(0, 255, 0, 255, 0, 255),
                1900L
            )

            VibrationMode.PULSE -> Triple(
                longArrayOf(0, 180, 100, 180, 100, 180, 100, 320),
                intArrayOf(0, 240, 0, 240, 0, 240, 0, 255),
                1550L
            )
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = if (vibrator.hasAmplitudeControl()) {
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                } else {
                    VibrationEffect.createWaveform(timings, -1)
                }
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, -1)
            }
        }
        return cycleMs
    }

    private fun getVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly(context: Context) {
        releaseWakeLock()
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "WakeSync:AlertScreenWake"
            )
            wl.setReferenceCounted(false)
            wl.acquire(5_000L)
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        wakeLock = null
        runCatching { if (wl.isHeld) wl.release() }
    }
}
