package com.wakesync.app.core

import android.app.AlarmManager
import android.content.Context
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.shizuku.ShizukuAlarmManager
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.DumpsysAlarmParser
import com.wakesync.shared.SyncSource
import com.wakesync.shared.SyncedAlarm

data class AlarmScanResult(
    val alarms: List<SyncedAlarm>,
    val source: SyncSource
)

/**
 * Dual-path phone alarm scanner:
 * 1) Primary (when Shizuku is ready): parses full upcoming alarm list via `dumpsys alarm`.
 * 2) Automatic zero-permission fallback: reads `AlarmManager.getNextAlarmClock()` so next alarm
 *    never misses even after reboot before Shizuku is re-activated.
 */
object PhoneAlarmScanner {

    suspend fun scanAlarms(
        context: Context,
        store: PhoneSyncStore,
        shizukuManager: ShizukuAlarmManager?
    ): AlarmScanResult {
        val now = System.currentTimeMillis()
        val nextClock = readNextAlarmClockFallback(context, store)
        val combined = ArrayList<SyncedAlarm>()
        if (nextClock != null) {
            combined.add(nextClock)
        }

        val cfg = store.config.value
        if (cfg.preferShizukuFullScan && shizukuManager != null) {
            val dump = shizukuManager.dumpFilteredAlarms()
            if (!dump.isNullOrBlank()) {
                val parsed = DumpsysAlarmParser.parse(dump, fallbackNowMs = now)
                if (parsed.isNotEmpty()) {
                    combined.addAll(parsed)
                    val normalized = AlarmScheduleEngine.normalizeAlarms(combined, now)
                    return AlarmScanResult(normalized, SyncSource.SHIZUKU_FULL)
                }
            }
        }

        val normalized = AlarmScheduleEngine.normalizeAlarms(combined, now)
        return AlarmScanResult(normalized, SyncSource.NEXT_ALARM_FALLBACK)
    }

    fun readNextAlarmClockFallback(context: Context, store: PhoneSyncStore): SyncedAlarm? {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return null
        val info = runCatching { am.nextAlarmClock }.getOrNull() ?: return null
        val triggerMs = info.triggerTime
        if (triggerMs <= System.currentTimeMillis() - 60_000L) return null
        val pkg = runCatching { info.showIntent?.creatorPackage }.getOrNull().orEmpty()
        // Never pick up our own scheduled helper alarm if any
        if (pkg == context.packageName) return null
        val capturedLabel = store.lastCapturedAlarmLabel
        return SyncedAlarm(
            id = "next_${pkg}_$triggerMs",
            triggerAtMs = triggerMs,
            label = capturedLabel,
            sourcePackage = pkg
        )
    }
}
