package com.wakesync.app.data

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

enum class ShizukuStatus(val label: String) {
    NOT_INSTALLED("未安装 Shizuku"),
    NOT_RUNNING("Shizuku 未启动"),
    UNAUTHORIZED("待授权 Shizuku"),
    AUTHORIZED("Shizuku 已授权（待绑定）"),
    BOUND("Shizuku 已就绪")
}

data class PhoneEventLog(
    val timeText: String,
    val title: String,
    val detail: String = ""
)

data class PhoneConfigState(
    val syncEnabled: Boolean = true,
    val targetWatchAddress: String = "",
    val targetWatchName: String = "",
    val watchPrefs: WatchSyncPrefs = WatchSyncPrefs(),
    val autoSilencePhoneOnWatchDismiss: Boolean = true,
    val preferShizukuFullScan: Boolean = true,
    val keepAliveResidentGuard: Boolean = true
)

data class PhoneRuntimeState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val lastSyncSource: SyncSource = SyncSource.NEXT_ALARM_FALLBACK,
    val lastSyncAtMs: Long = 0L,
    val lastSyncOk: Boolean = false,
    val lastSyncMessage: String = "尚未同步",
    val watchBatteryPercent: Int = -1,
    val watchSleepModeActive: Boolean = false,
    val watchReportedAlarmCount: Int = 0,
    val nextScheduledPushMs: Long = 0L,
    val isPhoneAlertWindowActive: Boolean = false,
    val isWatchAlertingActive: Boolean = false,
    val activeWatchTriggerOriginalMs: Long = 0L,
    val activeWatchTriggerIsTest: Boolean = false
)

class PhoneSyncStore private constructor(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<PhoneConfigState> = _config.asStateFlow()

    private val _alarms = MutableStateFlow(loadAlarms())
    val alarms: StateFlow<List<SyncedAlarm>> = _alarms.asStateFlow()

    private val _runtime = MutableStateFlow(loadInitialRuntime())
    val runtime: StateFlow<PhoneRuntimeState> = _runtime.asStateFlow()

    private val _logs = MutableStateFlow(loadLogs())
    val logs: StateFlow<List<PhoneEventLog>> = _logs.asStateFlow()

    @Volatile
    var lastCapturedAlarmLabel: String = ""

    @Synchronized
    fun updateConfig(transform: (PhoneConfigState) -> PhoneConfigState): PhoneConfigState {
        val next = transform(_config.value)
        _config.value = next
        saveConfig(next)
        return next
    }

    @Synchronized
    fun updateAlarms(list: List<SyncedAlarm>, source: SyncSource): List<SyncedAlarm> {
        val normalized = AlarmScheduleEngine.normalizeAlarms(list, System.currentTimeMillis())
        _alarms.value = normalized
        saveAlarms(normalized)
        updateRuntime { it.copy(lastSyncSource = source) }
        return normalized
    }

    @Synchronized
    fun updateRuntime(transform: (PhoneRuntimeState) -> PhoneRuntimeState): PhoneRuntimeState {
        val next = transform(_runtime.value)
        _runtime.value = next
        return next
    }

    @Synchronized
    fun appendLog(title: String, detail: String = "") {
        val timeText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val updated = (listOf(PhoneEventLog(timeText, title, detail)) + _logs.value).take(40)
        _logs.value = updated
        saveLogs(updated)
    }

    private fun loadConfig(): PhoneConfigState {
        val prefs = WatchSyncPrefs(
            earlyWakeMinutes = sp.getInt(KEY_EARLY_MIN, WakeSyncConstants.DEFAULT_EARLY_WAKE_MIN).coerceIn(0, 15),
            skipWhenOffWrist = sp.getBoolean(KEY_SKIP_OFF_WRIST, true),
            skipWhenCharging = sp.getBoolean(KEY_SKIP_CHARGING, true),
            vibrationMode = VibrationMode.fromName(sp.getString(KEY_VIB_MODE, null)),
            autoStopSec = sp.getInt(KEY_AUTO_STOP_SEC, WakeSyncConstants.DEFAULT_AUTO_STOP_SEC).coerceIn(15, 300),
            snoozeMinutes = sp.getInt(KEY_SNOOZE_MIN, WakeSyncConstants.DEFAULT_SNOOZE_MIN).coerceIn(1, 30)
        )
        return PhoneConfigState(
            syncEnabled = sp.getBoolean(KEY_SYNC_ENABLED, true),
            targetWatchAddress = sp.getString(KEY_WATCH_ADDR, "").orEmpty(),
            targetWatchName = sp.getString(KEY_WATCH_NAME, "").orEmpty(),
            watchPrefs = prefs,
            autoSilencePhoneOnWatchDismiss = sp.getBoolean(KEY_AUTO_SILENCE_PHONE, true),
            preferShizukuFullScan = sp.getBoolean(KEY_PREFER_SHIZUKU, true),
            keepAliveResidentGuard = sp.getBoolean(KEY_KEEP_ALIVE_GUARD, true)
        )
    }

    private fun saveConfig(cfg: PhoneConfigState) {
        sp.edit()
            .putBoolean(KEY_SYNC_ENABLED, cfg.syncEnabled)
            .putString(KEY_WATCH_ADDR, cfg.targetWatchAddress)
            .putString(KEY_WATCH_NAME, cfg.targetWatchName)
            .putInt(KEY_EARLY_MIN, cfg.watchPrefs.earlyWakeMinutes)
            .putBoolean(KEY_SKIP_OFF_WRIST, cfg.watchPrefs.skipWhenOffWrist)
            .putBoolean(KEY_SKIP_CHARGING, cfg.watchPrefs.skipWhenCharging)
            .putString(KEY_VIB_MODE, cfg.watchPrefs.vibrationMode.name)
            .putInt(KEY_AUTO_STOP_SEC, cfg.watchPrefs.autoStopSec)
            .putInt(KEY_SNOOZE_MIN, cfg.watchPrefs.snoozeMinutes)
            .putBoolean(KEY_AUTO_SILENCE_PHONE, cfg.autoSilencePhoneOnWatchDismiss)
            .putBoolean(KEY_PREFER_SHIZUKU, cfg.preferShizukuFullScan)
            .putBoolean(KEY_KEEP_ALIVE_GUARD, cfg.keepAliveResidentGuard)
            .apply()
    }

    private fun loadInitialRuntime(): PhoneRuntimeState {
        return PhoneRuntimeState(
            lastSyncAtMs = sp.getLong(KEY_LAST_SYNC_AT, 0L),
            lastSyncMessage = sp.getString(KEY_LAST_SYNC_MSG, "尚未同步").orEmpty()
        )
    }

    fun persistSyncOutcome(ok: Boolean, message: String, nowMs: Long) {
        sp.edit()
            .putLong(KEY_LAST_SYNC_AT, nowMs)
            .putString(KEY_LAST_SYNC_MSG, message)
            .apply()
        updateRuntime {
            it.copy(lastSyncAtMs = nowMs, lastSyncOk = ok, lastSyncMessage = message)
        }
    }

    private fun loadAlarms(): List<SyncedAlarm> {
        val raw = sp.getString(KEY_ALARMS_FRAME, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val msg = WakeSyncProtocol.decode(raw) as? WireMessage.SyncList ?: return emptyList()
        return AlarmScheduleEngine.normalizeAlarms(msg.alarms, System.currentTimeMillis())
    }

    private fun saveAlarms(list: List<SyncedAlarm>) {
        val frame = WakeSyncProtocol.encode(
            WireMessage.SyncList(0L, System.currentTimeMillis(), SyncSource.NEXT_ALARM_FALLBACK, list, null)
        )
        sp.edit().putString(KEY_ALARMS_FRAME, frame).apply()
    }

    private fun loadLogs(): List<PhoneEventLog> {
        val raw = sp.getString(KEY_LOGS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            val parts = line.split("\t")
            if (parts.size < 2) return@mapNotNull null
            PhoneEventLog(parts[0], parts[1], parts.getOrNull(2).orEmpty())
        }.take(40)
    }

    private fun saveLogs(logs: List<PhoneEventLog>) {
        val encoded = logs.joinToString("\n") {
            "${it.timeText}\t${it.title.replace("\t", " ")}\t${it.detail.replace("\t", " ")}"
        }
        sp.edit().putString(KEY_LOGS, encoded).apply()
    }

    companion object {
        private const val PREFS_NAME = "wakesync_phone_prefs"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_WATCH_ADDR = "watch_addr"
        private const val KEY_WATCH_NAME = "watch_name"
        private const val KEY_EARLY_MIN = "early_min"
        private const val KEY_SKIP_OFF_WRIST = "skip_off_wrist"
        private const val KEY_SKIP_CHARGING = "skip_charging"
        private const val KEY_VIB_MODE = "vib_mode"
        private const val KEY_AUTO_STOP_SEC = "auto_stop_sec"
        private const val KEY_SNOOZE_MIN = "snooze_min"
        private const val KEY_AUTO_SILENCE_PHONE = "auto_silence_phone"
        private const val KEY_PREFER_SHIZUKU = "prefer_shizuku"
        private const val KEY_KEEP_ALIVE_GUARD = "keep_alive_guard"
        private const val KEY_ALARMS_FRAME = "alarms_frame"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_MSG = "last_sync_msg"
        private const val KEY_LOGS = "event_logs"

        @Volatile
        private var instance: PhoneSyncStore? = null

        fun getInstance(context: Context): PhoneSyncStore {
            return instance ?: synchronized(this) {
                instance ?: PhoneSyncStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
