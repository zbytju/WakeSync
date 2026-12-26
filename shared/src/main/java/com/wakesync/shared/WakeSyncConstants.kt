package com.wakesync.shared

object WakeSyncConstants {
    const val PROTOCOL_VERSION = 1

    /** Classic Bluetooth RFCOMM service UUID hosted on Watch (Phone -> Watch). */
    const val WATCH_SPP_UUID = "7c6f1d40-9e2a-4b51-a1c0-88f10d2a5c12"
    const val WATCH_SPP_NAME = "WakeSyncWatch"

    /** Classic Bluetooth RFCOMM service UUID hosted on Phone (Watch -> Phone). */
    const val PHONE_SPP_UUID = "7c6f1d41-9e2a-4b51-a1c0-88f10d2a5c12"
    const val PHONE_SPP_NAME = "WakeSyncPhone"

    const val MAX_SYNCED_ALARMS = 16
    const val MAX_FRAME_BYTES = 16 * 1024
    const val DEFAULT_EARLY_WAKE_MIN = 0
    const val DEFAULT_AUTO_STOP_SEC = 90
    const val DEFAULT_SNOOZE_MIN = 5

    /** Default clock/alarm package keywords for automatic full-list alarm recognition. */
    val DEFAULT_ALARM_PACKAGE_HINTS = setOf(
        "deskclock",
        "clock",
        "alarm",
        "alarmy",
        "sleep",
        "timely",
        "amdroid",
        "challengesalarm"
    )

    /** Internal/system housekeeping tags that must never be treated as user wake-up alarms. */
    val IGNORED_ALARM_TAG_KEYWORDS = listOf(
        "DATE_CHANGED",
        "TIME_TICK",
        "TIMEZONE",
        "JOB.DEADLINE",
        "JOB.DELAY",
        "WATCHDOG",
        "NETWORK_STATS",
        "PROVISIONING",
        "DHCP",
        "HEARTBEAT",
        "WIDGET",
        "SYNC",
        "BACKUP",
        "UPDATE",
        "ANALYTICS",
        "LOGKIT",
        "MDPWR",
        "WIFI",
        "CLEANUP",
        "STATISTICS",
        "WORLDCLOCK",
        "REMINDER_NOTIFICATION",
        "SHOW_REMINDER",
        "UPDATE_ALARM_STATUS"
    )
}
