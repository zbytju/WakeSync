package com.wakesync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DumpsysAlarmParserTest {

    @Test
    fun parsesMultipleClockAlarmsAndFiltersHousekeeping() {
        val nowRtc = 1_798_287_000_000L
        val dump = """
            Current Alarm Manager state:
              nowRTC=$nowRtc=2026-12-26 20:10:00.000 nowELAPSED=50000000
              Next alarm clock information:
                user:0 pendingSend:false time:1798326000000 = 2026-12-27 07:00:00.000
                  AlarmClockInfo{triggerTime=1798326000000, showIntent=PendingIntent{abc: PendingIntentRecord{123 com.android.deskclock startActivity}}}

              Pending alarm batches: 4
            Batch{b1 num=1 start=89000000 end=89000000 flgs=0x3}:
                RTC_WAKEUP #0: Alarm{a1 type 0 origWhen 1798326000000 whenElapsed 89000000 com.android.deskclock}
                  tag=*walarm*:com.android.deskclock.ALARM_ALERT
                  flags=0x3
                  alarmClock=AlarmClockInfo{triggerTime=1798326000000}
            Batch{b2 num=1 start=92600000 end=92600000 flgs=0x3}:
                RTC_WAKEUP #0: Alarm{a2 type 0 when 1798329600000 com.android.deskclock}
                  tag=*walarm*:com.android.deskclock.SNOOZE_ALARM
                  flags=0x3
            Batch{b3 num=2 start=95000000 end=95000000 flgs=0x8}:
                RTC_WAKEUP #0: Alarm{a3 type 0 when 1798332000000 android}
                  tag=*walarm*:android.intent.action.DATE_CHANGED
                  flags=0x0
                RTC_WAKEUP #1: Alarm{a4 type 0 when 1798332000000 com.android.deskclock}
                  tag=*walarm*:com.android.deskclock.WIDGET_UPDATE
                  flags=0x0
            Batch{b4 num=1 start=96000000 end=96000000 flgs=0x3}:
                ELAPSED_WAKEUP #0: Alarm{a5 type 2 when 96000000 com.example.alarmclock}
                  tag=*walarm*:ALARM_RING
                  flags=0x3
        """.trimIndent()

        val parsed = DumpsysAlarmParser.parse(dump, fallbackNowMs = nowRtc)
        assertEquals(3, parsed.size)
        assertEquals(1_798_326_000_000L, parsed[0].triggerAtMs)
        assertEquals("com.android.deskclock", parsed[0].sourcePackage)

        assertEquals(1_798_329_600_000L, parsed[1].triggerAtMs)
        assertTrue(parsed[1].isSnooze)

        // ELAPSED_WAKEUP: nowRtc + (96000000 - 50000000) = nowRtc + 46_000_000
        assertEquals(nowRtc + 46_000_000L, parsed[2].triggerAtMs)
        assertEquals("com.example.alarmclock", parsed[2].sourcePackage)
    }

    @Test
    fun parsesModernAndroidPendingAlarmHeaderWithProcNameAndAlarmClockBlock() {
        val nowRtc = 1_798_291_329_106L
        val dump = """
            Current Alarm Manager state:
              nowRTC=$nowRtc=2026-12-26 21:22:09.106 nowELAPSED=607027257
              Next alarm clock information:
                user:0 pendingSend:false time:1798329300000 = 2026-12-27 07:55:00.000 = +10h32m16s420ms

              166 pending alarms:
                RTC #102: Alarm{710a2aa type 1 origWhen 1798327500000 whenElapsed 643198152 PendingIntent{c4cdb15: PendingIntentRecord{eb7de2a com.oem.deskclock broadcastIntent}} com.oem.deskclock procName com.oem.deskclock}
                  tag=*alarm*:show_reminder_notification
                  type=RTC origWhen=2026-12-27 07:25:00.000 window=0 flags=0x9
                  operation=PendingIntent{c4cdb15: PendingIntentRecord{eb7de2a com.oem.deskclock broadcastIntent}}
                RTC_WAKEUP #104: Alarm{f1d1238 type 0 origWhen 1798329300000 whenElapsed 644998151 PendingIntent{ec65d5d: PendingIntentRecord{3581cd7 com.oem.deskclock broadcastIntent}} com.oem.deskclock procName com.oem.deskclock}
                  tag=*walarm*:com.android.deskclock.ALARM_ALERT
                  type=RTC_WAKEUP origWhen=2026-12-27 07:55:00.000 window=0 exactAllowReason=policy_permission repeatInterval=0 count=0 flags=0x3
                  Alarm clock:
                    triggerTime=2026-12-27 07:55:00.000
                    showIntent=null
                  operation=PendingIntent{ec65d5d: PendingIntentRecord{3581cd7 com.oem.deskclock broadcastIntent}}
                RTC #105: Alarm{a3e0211 type 1 origWhen 1798329600000 whenElapsed 645298151 PendingIntent{3684269: PendingIntentRecord{dd674ee com.oem.systemmanager broadcastIntent}} com.oem.systemmanager procName system}
                  tag=*alarm*:com.oem.systemmanager.stat.daily
                  flags=0x8
        """.trimIndent()

        val parsed = DumpsysAlarmParser.parse(dump, fallbackNowMs = nowRtc)
        assertEquals(1, parsed.size)
        assertEquals(1_798_329_300_000L, parsed[0].triggerAtMs)
        assertEquals("com.oem.deskclock", parsed[0].sourcePackage)
    }
}
