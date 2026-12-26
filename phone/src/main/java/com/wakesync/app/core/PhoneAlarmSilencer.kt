package com.wakesync.app.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.AlarmClock
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.service.PhoneAlarmChangeReceiver
import com.wakesync.app.service.PhoneAlarmNotificationListener
import com.wakesync.app.shizuku.ShizukuAlarmManager
import com.wakesync.shared.AlarmScheduleEngine

/**
 * Handles remote "已起床关闭" (RemoteDismiss) sent from the Watch:
 * - If phone alarm is currently ringing: invokes clock notification dismiss action (if available),
 *   sends standard ACTION_DISMISS_ALARM, and/or dispatches Shizuku volume-down + temporary alarm mute.
 * - If dismissed early (during early-wake before the phone's scheduled alarm): arms a bounded
 *   silent-guard window around `originalAlarmAtMs` and tries pre-alarm notification dismissal,
 *   automatically restoring STREAM_ALARM afterward so dormmates stay undisturbed!
 */
object PhoneAlarmSilencer {

    private const val REQ_SILENCE_START = 7301
    private const val REQ_SILENCE_END = 7302

    @Volatile
    private var savedVolume: Int? = null

    @Volatile
    private var savedWasMuted: Boolean = false

    suspend fun handleWatchRemoteDismiss(
        context: Context,
        store: PhoneSyncStore,
        shizukuManager: ShizukuAlarmManager?,
        originalAlarmAtMs: Long,
        silencePhone: Boolean
    ): String {
        if (!silencePhone || !store.config.value.autoSilencePhoneOnWatchDismiss) {
            return "已保留手机闹钟兜底"
        }

        val now = System.currentTimeMillis()
        val deltaToOriginal = originalAlarmAtMs - now

        // 1. Always try clicking Dismiss/跳过 on any visible Clock notification (works for both ringing & upcoming!)
        val dismissedNotif = PhoneAlarmNotificationListener.tryInvokeAlarmDismissAction()

        // 2. If phone alarm is ringing right now (or within 25s of firing)
        if (deltaToOriginal <= 25_000L) {
            muteAlarmStreamTemporarily(context)
            val keySent = shizukuManager?.silenceActiveAlarmKey() == true
            tryStandardDismissIntent(context)
            scheduleRestoreAfter(context, now + 75_000L)
            return when {
                dismissedNotif -> "已通过通知动作关闭手机闹钟并暂静"
                keySent -> "已通过 Shizuku 静音手机闹钟（75秒后恢复音量）"
                else -> "已暂静手机闹钟通道（75秒后自动恢复）"
            }
        }

        // 3. Early-wake dismissal (e.g. dismissed 2 minutes before 07:30 phone alarm)
        if (dismissedNotif) {
            return "已提前关闭即将响起的手机闹钟"
        }

        if (deltaToOriginal in 25_001L..20 * 60_000L) {
            val startAt = (originalAlarmAtMs - 12_000L).coerceAtLeast(now + 1_000L)
            val endAt = originalAlarmAtMs + 75_000L
            scheduleSilenceWindow(context, startAt, endAt)
            return "已为 ${AlarmScheduleEngine.formatHm(originalAlarmAtMs)} 布防静默窗（防止手机外放）"
        }

        return "已确认手表关闭"
    }

    fun onSilenceWindowStart(context: Context, store: PhoneSyncStore) {
        muteAlarmStreamTemporarily(context)
        PhoneAlarmNotificationListener.tryInvokeAlarmDismissAction()
        store.appendLog("手机静默防外放窗已激活", "已暂静闹钟外放通道，稍后自动恢复")
    }

    fun onSilenceWindowEnd(context: Context, store: PhoneSyncStore) {
        restoreAlarmStream(context)
        store.appendLog("手机闹钟音量已自动恢复")
    }

    @Synchronized
    fun muteAlarmStreamTemporarily(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (savedVolume == null) {
                savedVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
                savedWasMuted = am.isStreamMute(AudioManager.STREAM_ALARM)
            }
            am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_MUTE, 0)
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, 0, 0) }
        }
    }

    @Synchronized
    fun restoreAlarmStream(context: Context) {
        val orig = savedVolume ?: return
        val wasMuted = savedWasMuted
        savedVolume = null
        savedWasMuted = false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (!wasMuted) {
                am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_UNMUTE, 0)
            }
            am.setStreamVolume(AudioManager.STREAM_ALARM, orig, 0)
        }
    }

    private fun tryStandardDismissIntent(context: Context) {
        runCatching {
            val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
                putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
            }
        }
    }

    private fun scheduleSilenceWindow(context: Context, startAtMs: Long, endAtMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val startPi = PendingIntent.getBroadcast(
            context,
            REQ_SILENCE_START,
            Intent(context, PhoneAlarmChangeReceiver::class.java).apply {
                action = PhoneAlarmChangeReceiver.ACTION_SILENCE_WINDOW_START
            },
            flags
        )
        scheduleExact(am, startAtMs, startPi)
        scheduleRestoreAfter(context, endAtMs)
    }

    private fun scheduleRestoreAfter(context: Context, endAtMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val endPi = PendingIntent.getBroadcast(
            context,
            REQ_SILENCE_END,
            Intent(context, PhoneAlarmChangeReceiver::class.java).apply {
                action = PhoneAlarmChangeReceiver.ACTION_SILENCE_WINDOW_END
            },
            flags
        )
        scheduleExact(am, endAtMs, endPi)
    }

    private fun scheduleExact(am: AlarmManager, atMs: Long, pi: PendingIntent) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, atMs, pi)
            }
        }
    }
}
