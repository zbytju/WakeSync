package com.wakesync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeSyncProtocolTest {

    @Test
    fun roundTripSyncListWithChineseLabelsAndPrefs() {
        val msg = WireMessage.SyncList(
            seq = 42L,
            sentAtMs = 1_798_280_000_000L,
            source = SyncSource.SHIZUKU_FULL,
            alarms = listOf(
                SyncedAlarm("a1", 1_798_326_000_000L, "早八 \"物理\" 实验", "com.android.deskclock", false),
                SyncedAlarm("a2", 1_798_329_600_000L, "贪睡\n二次提醒", "com.android.deskclock", true)
            ),
            prefs = WatchSyncPrefs(
                earlyWakeMinutes = 2,
                skipWhenOffWrist = true,
                skipWhenCharging = false,
                vibrationMode = VibrationMode.STRONG,
                autoStopSec = 120,
                snoozeMinutes = 5
            )
        )

        val encoded = WakeSyncProtocol.encode(msg)
        val decoded = WakeSyncProtocol.decode(encoded) as? WireMessage.SyncList
        assertNotNull(decoded)
        assertEquals(42L, decoded!!.seq)
        assertEquals(SyncSource.SHIZUKU_FULL, decoded.source)
        assertEquals(2, decoded.alarms.size)
        assertEquals("早八 \"物理\" 实验", decoded.alarms[0].label)
        assertEquals("贪睡\n二次提醒", decoded.alarms[1].label)
        assertTrue(decoded.alarms[1].isSnooze)
        assertEquals(2, decoded.prefs?.earlyWakeMinutes)
        assertEquals(false, decoded.prefs?.skipWhenCharging)
        assertEquals(VibrationMode.STRONG, decoded.prefs?.vibrationMode)
    }

    @Test
    fun roundTripRingStopDismissSnoozeAck() {
        val messages = listOf(
            WireMessage.RingNow(1, "id1", 1_798_326_000_000L, "起床", true, 1_798_326_120_000L, false),
            WireMessage.StopAlarm(2, "id1", "手机已关闭"),
            WireMessage.RemoteDismiss(3, "id1", 1_798_326_120_000L, silencePhone = true),
            WireMessage.RemoteSnooze(4, "id1", 5, 1_798_326_420_000L),
            WireMessage.SyncRequest(5),
            WireMessage.Ping(6, 1_798_280_000_000L),
            WireMessage.Ack(7, true, "已同步 3 条", batteryPercent = 78, sleepModeActive = true, watchAlarmCount = 3)
        )

        for (m in messages) {
            val decoded = WakeSyncProtocol.decode(WakeSyncProtocol.encode(m))
            assertEquals(m, decoded)
        }
    }

    @Test
    fun malformedInputReturnsNullSafely() {
        assertNull(WakeSyncProtocol.decode(""))
        assertNull(WakeSyncProtocol.decode("{bad json"))
        assertNull(WakeSyncProtocol.decode("{\"type\":\"UNKNOWN\"}"))
    }
}
