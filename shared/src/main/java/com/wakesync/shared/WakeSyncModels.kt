package com.wakesync.shared

enum class VibrationMode(val label: String, val desc: String) {
    CRESCENDO("渐强震动", "由轻渐强，温和唤醒"),
    STRONG("持续强震", "满幅双拍，防睡过头"),
    PULSE("急促脉冲", "高频短拍，穿透力强");

    companion object {
        fun fromName(name: String?): VibrationMode {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CRESCENDO
        }
    }
}

enum class SyncSource(val label: String) {
    SHIZUKU_FULL("Shizuku 完整列表"),
    NEXT_ALARM_FALLBACK("系统下一次兜底"),
    MANUAL_TEST("手动测试");

    companion object {
        fun fromName(name: String?): SyncSource {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: NEXT_ALARM_FALLBACK
        }
    }
}

enum class WatchSkipReason(val label: String) {
    SYNC_DISABLED("同步已暂停"),
    OFF_WRIST("检测到已摘表"),
    CHARGING("手表充电中"),
    ALREADY_DISMISSED("本次闹钟已关闭")
}

data class SyncedAlarm(
    val id: String,
    val triggerAtMs: Long,
    val label: String = "",
    val sourcePackage: String = "",
    val isSnooze: Boolean = false
)

data class WatchSyncPrefs(
    val earlyWakeMinutes: Int = WakeSyncConstants.DEFAULT_EARLY_WAKE_MIN,
    val skipWhenOffWrist: Boolean = true,
    val skipWhenCharging: Boolean = true,
    val vibrationMode: VibrationMode = VibrationMode.CRESCENDO,
    val autoStopSec: Int = WakeSyncConstants.DEFAULT_AUTO_STOP_SEC,
    val snoozeMinutes: Int = WakeSyncConstants.DEFAULT_SNOOZE_MIN
)

data class ScheduledWakeTarget(
    val alarm: SyncedAlarm,
    val effectiveTriggerAtMs: Long,
    val isEarlyWake: Boolean
)

sealed class WireMessage {
    abstract val seq: Long

    data class SyncList(
        override val seq: Long,
        val sentAtMs: Long,
        val source: SyncSource,
        val alarms: List<SyncedAlarm>,
        val prefs: WatchSyncPrefs? = null
    ) : WireMessage()

    data class RingNow(
        override val seq: Long,
        val alarmId: String,
        val triggerAtMs: Long,
        val label: String,
        val isEarlyWake: Boolean,
        val originalAlarmAtMs: Long,
        val isTest: Boolean = false
    ) : WireMessage()

    data class StopAlarm(
        override val seq: Long,
        val alarmId: String,
        val reason: String
    ) : WireMessage()

    data class RemoteDismiss(
        override val seq: Long,
        val alarmId: String,
        val originalAlarmAtMs: Long,
        val silencePhone: Boolean
    ) : WireMessage()

    data class RemoteSnooze(
        override val seq: Long,
        val alarmId: String,
        val snoozeMinutes: Int,
        val snoozeUntilMs: Long
    ) : WireMessage()

    data class SyncRequest(
        override val seq: Long
    ) : WireMessage()

    data class Ping(
        override val seq: Long,
        val sentAtMs: Long
    ) : WireMessage()

    data class Ack(
        override val seq: Long,
        val ok: Boolean,
        val detail: String = "",
        val batteryPercent: Int = -1,
        val sleepModeActive: Boolean = false,
        val watchAlarmCount: Int = 0
    ) : WireMessage()
}
