package com.wakesync.shared

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ImminentRelayAction {
    NONE,
    FIRE_NOW,
    RELAY_COUNTDOWN
}

/**
 * Pure, deterministic scheduling & decision logic shared by both Phone and Watch.
 */
object AlarmScheduleEngine {

    const val RECENT_TRIGGER_GRACE_MS = 25_000L
    const val BOOT_RECOVERY_GRACE_MS = 120_000L
    const val DEFAULT_IMMINENT_RELAY_WINDOW_MS = 15 * 60_000L
    const val BOOT_IMMINENT_RELAY_WINDOW_MS = 45 * 60_000L
    private const val DEDUPE_WINDOW_MS = 5_000L

    /**
     * Cleans expired entries, merges near-duplicate timestamps (preferring entries with richer labels),
     * sorts chronologically, and caps the synced list size.
     */
    fun normalizeAlarms(
        raw: List<SyncedAlarm>,
        nowMs: Long,
        maxCount: Int = WakeSyncConstants.MAX_SYNCED_ALARMS,
        pastGraceMs: Long = 60_000L
    ): List<SyncedAlarm> {
        val sorted = raw
            .filter { it.triggerAtMs >= nowMs - pastGraceMs }
            .sortedBy { it.triggerAtMs }

        val merged = ArrayList<SyncedAlarm>()
        for (candidate in sorted) {
            val existingIdx = merged.indexOfFirst {
                kotlin.math.abs(it.triggerAtMs - candidate.triggerAtMs) <= DEDUPE_WINDOW_MS
            }
            if (existingIdx < 0) {
                merged.add(candidate)
            } else {
                val existing = merged[existingIdx]
                val betterLabel = existing.label.ifBlank { candidate.label }
                val betterPkg = existing.sourcePackage.ifBlank { candidate.sourcePackage }
                merged[existingIdx] = existing.copy(
                    label = betterLabel,
                    sourcePackage = betterPkg,
                    isSnooze = existing.isSnooze || candidate.isSnooze
                )
            }
        }
        return merged.take(maxCount.coerceAtLeast(1))
    }

    /**
     * Computes when the watch should vibrate for a given phone alarm, applying optional
     * early wake offset (1..5 min) for regular alarms (snoozes stay exact).
     */
    fun computeEffectiveTrigger(
        alarm: SyncedAlarm,
        earlyWakeMinutes: Int,
        nowMs: Long
    ): ScheduledWakeTarget {
        val safeEarlyMin = if (alarm.isSnooze) 0 else earlyWakeMinutes.coerceIn(0, 15)
        val earlyMs = safeEarlyMin * 60_000L
        val shifted = alarm.triggerAtMs - earlyMs
        // If early offset already passed slightly, fall back to exact original alarm time (or immediate if due)
        val effective = if (safeEarlyMin > 0 && shifted >= nowMs - RECENT_TRIGGER_GRACE_MS) {
            shifted
        } else {
            alarm.triggerAtMs
        }
        val isEarly = safeEarlyMin > 0 && effective < alarm.triggerAtMs
        return ScheduledWakeTarget(
            alarm = alarm,
            effectiveTriggerAtMs = effective,
            isEarlyWake = isEarly
        )
    }

    /**
     * Picks the next alarm that should be armed on Watch (or scheduled for real-time trigger on Phone),
     * skipping alarms that were already dismissed or fired recently.
     */
    fun selectNextWakeTarget(
        alarms: List<SyncedAlarm>,
        earlyWakeMinutes: Int,
        nowMs: Long,
        dismissedOriginalTimesMs: Set<Long> = emptySet(),
        dismissedIds: Set<String> = emptySet(),
        pastGraceMs: Long = RECENT_TRIGGER_GRACE_MS
    ): ScheduledWakeTarget? {
        val normalized = normalizeAlarms(alarms, nowMs, pastGraceMs = maxOf(60_000L, pastGraceMs))
        return normalized
            .filterNot { alarm ->
                dismissedIds.contains(alarm.id) ||
                    dismissedOriginalTimesMs.any { kotlin.math.abs(it - alarm.triggerAtMs) <= DEDUPE_WINDOW_MS }
            }
            .map { computeEffectiveTrigger(it, earlyWakeMinutes, nowMs) }
            .filter { it.effectiveTriggerAtMs >= nowMs - pastGraceMs }
            .minByOrNull { it.effectiveTriggerAtMs }
    }

    /**
     * Decides whether the Watch needs an in-process imminent relay fallback when the watch OEM
     * power manager silently drops `setAlarmClock()` while screen is OFF (e.g., exiting deep sleep
     * seconds or minutes before the alarm while the user is still asleep).
     */
    fun evaluateImminentRelay(
        effectiveTriggerAtMs: Long,
        nowMs: Long,
        registeredClockMatches: Boolean,
        maxRelayWindowMs: Long = DEFAULT_IMMINENT_RELAY_WINDOW_MS,
        pastGraceMs: Long = RECENT_TRIGGER_GRACE_MS
    ): ImminentRelayAction {
        val remainingMs = effectiveTriggerAtMs - nowMs
        if (remainingMs <= 0L) {
            return if (remainingMs >= -pastGraceMs) ImminentRelayAction.FIRE_NOW else ImminentRelayAction.NONE
        }
        if (registeredClockMatches) return ImminentRelayAction.NONE
        return if (remainingMs <= maxRelayWindowMs) {
            ImminentRelayAction.RELAY_COUNTDOWN
        } else {
            ImminentRelayAction.NONE
        }
    }

    /**
     * Evaluates whether the watch should skip vibrating for an incoming or local wake trigger.
     */
    fun evaluateWatchSkipReason(
        isSyncEnabled: Boolean,
        isOffWrist: Boolean?,
        isCharging: Boolean,
        skipWhenOffWrist: Boolean,
        skipWhenCharging: Boolean,
        alreadyDismissed: Boolean,
        isTest: Boolean
    ): WatchSkipReason? {
        if (isTest) return null
        if (!isSyncEnabled) return WatchSkipReason.SYNC_DISABLED
        if (alreadyDismissed) return WatchSkipReason.ALREADY_DISMISSED
        if (skipWhenCharging && isCharging) return WatchSkipReason.CHARGING
        if (skipWhenOffWrist && isOffWrist == true) return WatchSkipReason.OFF_WRIST
        return null
    }

    fun formatHm(epochMs: Long): String {
        if (epochMs <= 0L) return "--:--"
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    fun formatShortDateTime(epochMs: Long, nowMs: Long): String {
        if (epochMs <= 0L) return "暂无闹钟"
        val diffMs = epochMs - nowMs
        val hm = formatHm(epochMs)
        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
        val today = dayFmt.format(Date(nowMs))
        val targetDay = dayFmt.format(Date(epochMs))
        val tomorrow = dayFmt.format(Date(nowMs + 86_400_000L))
        return when {
            targetDay == today -> "今天 $hm"
            targetDay == tomorrow -> "明天 $hm"
            diffMs > 0L -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
            else -> hm
        }
    }

    fun formatCountdown(targetMs: Long, nowMs: Long): String {
        val diff = targetMs - nowMs
        if (diff <= 0L) return "即将响铃"
        val totalMin = ((diff + 30_000L) / 60_000L).coerceAtLeast(1L)
        val hours = totalMin / 60L
        val mins = totalMin % 60L
        return when {
            hours >= 24L -> "${hours / 24L}天${hours % 24L}小时后"
            hours > 0L && mins > 0L -> "${hours}小时${mins}分后"
            hours > 0L -> "${hours}小时后"
            else -> "${mins}分钟后"
        }
    }
}
