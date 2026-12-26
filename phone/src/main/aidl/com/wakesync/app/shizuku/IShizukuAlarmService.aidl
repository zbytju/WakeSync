package com.wakesync.app.shizuku;

interface IShizukuAlarmService {
    void destroy() = 16777114;
    String dumpFilteredAlarms() = 1;
    String silenceActiveAlarmKey() = 2;
}
