package com.wakesync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmScheduleEngineTest {

    @Test
    fun earlyWakeShiftsNormalAlarmButNotSnooze() {
        val now = 1_798_300_000_000L
        val normal = SyncedAlarm("a1", now + 600_000L, "早起")
        val snooze = SyncedAlarm("a2", now + 300_000L, "贪睡", isSnooze = true)

        val tNormal = AlarmScheduleEngine.computeEffectiveTrigger(normal, earlyWakeMinutes = 2, nowMs = now)
        assertTrue(tNormal.isEarlyWake)
        assertEquals(now + 480_000L, tNormal.effectiveTriggerAtMs)

        val tSnooze = AlarmScheduleEngine.computeEffectiveTrigger(snooze, earlyWakeMinutes = 2, nowMs = now)
        assertFalse(tSnooze.isEarlyWake)
        assertEquals(now + 300_000L, tSnooze.effectiveTriggerAtMs)
    }

    @Test
    fun selectNextSkipsDismissedAndDeduplicatesCloseTimestamps() {
        val now = 1_798_300_000_000L
        val alarms = listOf(
            SyncedAlarm("a1", now + 300_000L, ""),
            SyncedAlarm("a1_dup", now + 302_000L, "早八"),
            SyncedAlarm("a2", now + 900_000L, "复查")
        )

        val first = AlarmScheduleEngine.selectNextWakeTarget(alarms, earlyWakeMinutes = 1, nowMs = now)
        assertNotNull(first)
        assertEquals("早八", first!!.alarm.label)
        assertEquals(now + 240_000L, first.effectiveTriggerAtMs)

        val second = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = alarms,
            earlyWakeMinutes = 1,
            nowMs = now,
            dismissedOriginalTimesMs = setOf(now + 300_000L)
        )
        assertNotNull(second)
        assertEquals("a2", second!!.alarm.id)
    }

    @Test
    fun skipEvaluationRespectsOffWristChargingAndTestOverride() {
        assertEquals(
            WatchSkipReason.CHARGING,
            AlarmScheduleEngine.evaluateWatchSkipReason(
                isSyncEnabled = true,
                isOffWrist = false,
                isCharging = true,
                skipWhenOffWrist = true,
                skipWhenCharging = true,
                alreadyDismissed = false,
                isTest = false
            )
        )
        assertEquals(
            WatchSkipReason.OFF_WRIST,
            AlarmScheduleEngine.evaluateWatchSkipReason(
                isSyncEnabled = true,
                isOffWrist = true,
                isCharging = false,
                skipWhenOffWrist = true,
                skipWhenCharging = true,
                alreadyDismissed = false,
                isTest = false
            )
        )
        assertNull(
            AlarmScheduleEngine.evaluateWatchSkipReason(
                isSyncEnabled = false,
                isOffWrist = true,
                isCharging = true,
                skipWhenOffWrist = true,
                skipWhenCharging = true,
                alreadyDismissed = true,
                isTest = true
            )
        )
    }

    @Test
    fun imminentRelayHandlesColdBootBeforeAndSlightlyAfterAlarm() {
        val alarmAt = 1_798_320_600_000L // 05:30:00
        // 05:29:41 (19s before alarm), screen-off BmPowerManager dropped setAlarmClock
        assertEquals(
            ImminentRelayAction.RELAY_COUNTDOWN,
            AlarmScheduleEngine.evaluateImminentRelay(
                effectiveTriggerAtMs = alarmAt,
                nowMs = alarmAt - 19_000L,
                registeredClockMatches = false,
                maxRelayWindowMs = AlarmScheduleEngine.BOOT_IMMINENT_RELAY_WINDOW_MS,
                pastGraceMs = AlarmScheduleEngine.BOOT_RECOVERY_GRACE_MS
            )
        )
        // If setAlarmClock actually registered, no relay WakeLock needed
        assertEquals(
            ImminentRelayAction.NONE,
            AlarmScheduleEngine.evaluateImminentRelay(
                effectiveTriggerAtMs = alarmAt,
                nowMs = alarmAt - 19_000L,
                registeredClockMatches = true
            )
        )
        // Cold boot finished 40s late -> still within boot recovery grace -> fire immediately
        val target = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = listOf(SyncedAlarm("a_0530", alarmAt, "早起")),
            earlyWakeMinutes = 0,
            nowMs = alarmAt + 40_000L,
            pastGraceMs = AlarmScheduleEngine.BOOT_RECOVERY_GRACE_MS
        )
        assertNotNull(target)
        assertEquals(
            ImminentRelayAction.FIRE_NOW,
            AlarmScheduleEngine.evaluateImminentRelay(
                effectiveTriggerAtMs = target!!.effectiveTriggerAtMs,
                nowMs = alarmAt + 40_000L,
                registeredClockMatches = false,
                pastGraceMs = AlarmScheduleEngine.BOOT_RECOVERY_GRACE_MS
            )
        )
        // Far-future alarm (7h away) while screen is off -> wait for screen-on, do not hold WakeLock
        assertEquals(
            ImminentRelayAction.NONE,
            AlarmScheduleEngine.evaluateImminentRelay(
                effectiveTriggerAtMs = alarmAt,
                nowMs = alarmAt - 7 * 3_600_000L,
                registeredClockMatches = false,
                maxRelayWindowMs = AlarmScheduleEngine.BOOT_IMMINENT_RELAY_WINDOW_MS
            )
        )
    }
}
