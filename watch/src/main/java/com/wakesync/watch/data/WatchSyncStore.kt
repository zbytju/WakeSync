package com.wakesync.watch.data

import android.content.Context
import android.content.SharedPreferences
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.SyncSource
import com.wakesync.shared.SyncedAlarm
import com.wakesync.shared.VibrationMode
import com.wakesync.shared.WakeSyncConstants
import com.wakesync.shared.WakeSyncProtocol
import com.wakesync.shared.WatchSyncPrefs
import com.wakesync.shared.WireMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WatchEventLog(
    val timeText: String,
    val title: String,
    val detail: String = ""
)

data class WatchConfigState(
    val syncEnabled: Boolean = true,
    val phoneAddress: String = "",
    val phoneName: String = "",
    val prefs: WatchSyncPrefs = WatchSyncPrefs(),
    val enableSystemTimerWake: Boolean = true
)

data class WatchRuntimeState(
    val isPhoneConnected: Boolean = false,
    val isRfcommListening: Boolean = false,
    val isAlerting: Boolean = false,
    val activeAlarmId: String = "",
    val activeAlarmLabel: String = "",
    val activeOriginalAlarmMs: Long = 0L,
    val activeIsEarlyWake: Boolean = false,
    val activeIsTest: Boolean = false,
    val lastSyncAtMs: Long = 0L,
    val lastSyncSource: SyncSource = SyncSource.NEXT_ALARM_FALLBACK,
    val nextLocalScheduledMs: Long = 0L,
    val lastSleepModeProbe: String = ""
)

class WatchSyncStore private constructor(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<WatchConfigState> = _config.asStateFlow()

    private val _alarms = MutableStateFlow(loadAlarms())
    val alarms: StateFlow<List<SyncedAlarm>> = _alarms.asStateFlow()

    private val _runtime = MutableStateFlow(loadInitialRuntime())
    val runtime: StateFlow<WatchRuntimeState> = _runtime.asStateFlow()

    private val _logs = MutableStateFlow(loadLogs())
    val logs: StateFlow<List<WatchEventLog>> = _logs.asStateFlow()

    private val dismissedIds = HashSet<String>()
    private val dismissedTimes = loadDismissedTimes()

    @Synchronized
    fun updateConfig(transform: (WatchConfigState) -> WatchConfigState): WatchConfigState {
        val next = transform(_config.value)
        _config.value = next
        saveConfig(next)
        return next
    }

    @Synchronized
    fun replaceAlarms(
        incoming: List<SyncedAlarm>,
        source: SyncSource,
        prefsOverride: WatchSyncPrefs? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<SyncedAlarm> {
        val normalized = AlarmScheduleEngine.normalizeAlarms(incoming, nowMs)
        _alarms.value = normalized
        saveAlarms(normalized)
        // Prune dismissed markers that are no longer relevant
        dismissedTimes.retainAll { t -> normalized.any { kotlin.math.abs(it.triggerAtMs - t) <= 5_000L } }
        if (prefsOverride != null) {
            updateConfig { it.copy(prefs = prefsOverride) }
        }
        sp.edit()
            .putLong(KEY_LAST_SYNC_AT, nowMs)
            .putString(KEY_LAST_SYNC_SRC, source.name)
            .apply()
        updateRuntime {
            it.copy(lastSyncAtMs = nowMs, lastSyncSource = source)
        }
        return normalized
    }

    @Synchronized
    fun addSnoozeAlarm(snoozeUntilMs: Long, baseLabel: String): List<SyncedAlarm> {
        val now = System.currentTimeMillis()
        val label = if (baseLabel.isBlank()) "贪睡提醒" else "$baseLabel (贪睡)"
        val snooze = SyncedAlarm(
            id = "snz_$snoozeUntilMs",
            triggerAtMs = snoozeUntilMs,
            label = label,
            sourcePackage = "com.wakesync.watch",
            isSnooze = true
        )
        val merged = AlarmScheduleEngine.normalizeAlarms(_alarms.value + snooze, now)
        _alarms.value = merged
        saveAlarms(merged)
        return merged
    }

    @Synchronized
    fun markAlarmDismissed(alarmId: String, originalAlarmMs: Long) {
        if (alarmId.isNotBlank()) dismissedIds.add(alarmId)
        if (originalAlarmMs > 0L) {
            dismissedTimes.add(originalAlarmMs)
            pruneAndSaveDismissedTimes()
        }
    }

    @Synchronized
    fun isAlarmDismissed(alarmId: String, originalAlarmMs: Long): Boolean {
        if (alarmId.isNotBlank() && dismissedIds.contains(alarmId)) return true
        if (originalAlarmMs > 0L && dismissedTimes.any { kotlin.math.abs(it - originalAlarmMs) <= 5_000L }) {
            return true
        }
        return false
    }

    @Synchronized
    fun getDismissedSnapshot(): Pair<Set<String>, Set<Long>> {
        return dismissedIds.toSet() to dismissedTimes.toSet()
    }

    @Synchronized
    fun updateRuntime(transform: (WatchRuntimeState) -> WatchRuntimeState): WatchRuntimeState {
        val next = transform(_runtime.value)
        _runtime.value = next
        return next
    }

    @Synchronized
    fun appendLog(title: String, detail: String = "") {
        val timeText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val updated = (listOf(WatchEventLog(timeText, title, detail)) + _logs.value).take(30)
        _logs.value = updated
        saveLogs(updated)
    }

    private fun loadConfig(): WatchConfigState {
        val prefs = WatchSyncPrefs(
            earlyWakeMinutes = sp.getInt(KEY_EARLY_MIN, WakeSyncConstants.DEFAULT_EARLY_WAKE_MIN).coerceIn(0, 15),
            skipWhenOffWrist = sp.getBoolean(KEY_SKIP_OFF_WRIST, true),
            skipWhenCharging = sp.getBoolean(KEY_SKIP_CHARGING, true),
            vibrationMode = VibrationMode.fromName(sp.getString(KEY_VIB_MODE, null)),
            autoStopSec = sp.getInt(KEY_AUTO_STOP_SEC, WakeSyncConstants.DEFAULT_AUTO_STOP_SEC).coerceIn(15, 300),
            snoozeMinutes = sp.getInt(KEY_SNOOZE_MIN, WakeSyncConstants.DEFAULT_SNOOZE_MIN).coerceIn(1, 30)
        )
        return WatchConfigState(
            syncEnabled = sp.getBoolean(KEY_SYNC_ENABLED, true),
            phoneAddress = sp.getString(KEY_PHONE_ADDR, "").orEmpty(),
            phoneName = sp.getString(KEY_PHONE_NAME, "").orEmpty(),
            prefs = prefs,
            enableSystemTimerWake = sp.getBoolean(KEY_SYS_TIMER_WAKE, true)
        )
    }

    private fun saveConfig(cfg: WatchConfigState) {
        sp.edit()
            .putBoolean(KEY_SYNC_ENABLED, cfg.syncEnabled)
            .putString(KEY_PHONE_ADDR, cfg.phoneAddress)
            .putString(KEY_PHONE_NAME, cfg.phoneName)
            .putInt(KEY_EARLY_MIN, cfg.prefs.earlyWakeMinutes)
            .putBoolean(KEY_SKIP_OFF_WRIST, cfg.prefs.skipWhenOffWrist)
            .putBoolean(KEY_SKIP_CHARGING, cfg.prefs.skipWhenCharging)
            .putString(KEY_VIB_MODE, cfg.prefs.vibrationMode.name)
            .putInt(KEY_AUTO_STOP_SEC, cfg.prefs.autoStopSec)
            .putInt(KEY_SNOOZE_MIN, cfg.prefs.snoozeMinutes)
            .putBoolean(KEY_SYS_TIMER_WAKE, cfg.enableSystemTimerWake)
            .apply()
    }

    private fun loadInitialRuntime(): WatchRuntimeState {
        return WatchRuntimeState(
            lastSyncAtMs = sp.getLong(KEY_LAST_SYNC_AT, 0L),
            lastSyncSource = SyncSource.fromName(sp.getString(KEY_LAST_SYNC_SRC, null))
        )
    }

    private fun loadDismissedTimes(): HashSet<Long> {
        val raw = sp.getString(KEY_DISMISSED_TIMES, "").orEmpty()
        val now = System.currentTimeMillis()
        val result = HashSet<Long>()
        if (raw.isBlank()) return result
        raw.split(",").forEach { token ->
            val ts = token.trim().toLongOrNull() ?: return@forEach
            if (ts >= now - 24 * 3_600_000L) {
                result.add(ts)
            }
        }
        return result
    }

    private fun pruneAndSaveDismissedTimes() {
        val cutoff = System.currentTimeMillis() - 24 * 3_600_000L
        dismissedTimes.retainAll { it >= cutoff }
        val encoded = dismissedTimes.sortedDescending().take(20).joinToString(",")
        sp.edit().putString(KEY_DISMISSED_TIMES, encoded).apply()
    }

    private fun loadAlarms(): List<SyncedAlarm> {
        val raw = sp.getString(KEY_ALARMS_FRAME, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val msg = WakeSyncProtocol.decode(raw) as? WireMessage.SyncList ?: return emptyList()
        return AlarmScheduleEngine.normalizeAlarms(
            msg.alarms,
            System.currentTimeMillis(),
            pastGraceMs = AlarmScheduleEngine.BOOT_RECOVERY_GRACE_MS
        )
    }

    private fun saveAlarms(list: List<SyncedAlarm>) {
        val frame = WakeSyncProtocol.encode(
            WireMessage.SyncList(0L, System.currentTimeMillis(), SyncSource.NEXT_ALARM_FALLBACK, list, null)
        )
        sp.edit().putString(KEY_ALARMS_FRAME, frame).apply()
    }

    private fun loadLogs(): List<WatchEventLog> {
        val raw = sp.getString(KEY_LOGS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            val parts = line.split("\t")
            if (parts.size < 2) return@mapNotNull null
            WatchEventLog(parts[0], parts[1], parts.getOrNull(2).orEmpty())
        }.take(30)
    }

    private fun saveLogs(logs: List<WatchEventLog>) {
        val encoded = logs.joinToString("\n") {
            "${it.timeText}\t${it.title.replace("\t", " ")}\t${it.detail.replace("\t", " ")}"
        }
        sp.edit().putString(KEY_LOGS, encoded).apply()
    }

    companion object {
        private const val PREFS_NAME = "wakesync_watch_prefs"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_PHONE_ADDR = "phone_addr"
        private const val KEY_PHONE_NAME = "phone_name"
        private const val KEY_EARLY_MIN = "early_min"
        private const val KEY_SKIP_OFF_WRIST = "skip_off_wrist"
        private const val KEY_SKIP_CHARGING = "skip_charging"
        private const val KEY_VIB_MODE = "vib_mode"
        private const val KEY_AUTO_STOP_SEC = "auto_stop_sec"
        private const val KEY_SNOOZE_MIN = "snooze_min"
        private const val KEY_SYS_TIMER_WAKE = "sys_timer_wake"
        private const val KEY_ALARMS_FRAME = "alarms_frame"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_SRC = "last_sync_src"
        private const val KEY_LOGS = "event_logs"
        private const val KEY_DISMISSED_TIMES = "dismissed_times"

        @Volatile
        private var instance: WatchSyncStore? = null

        fun getInstance(context: Context): WatchSyncStore {
            return instance ?: synchronized(this) {
                instance ?: WatchSyncStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
