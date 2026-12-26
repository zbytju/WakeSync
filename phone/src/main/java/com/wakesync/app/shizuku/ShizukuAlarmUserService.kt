package com.wakesync.app.shizuku

import androidx.annotation.Keep
import com.wakesync.shared.DumpsysAlarmParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell process (UID 2000).
 * Streams `dumpsys alarm` to EOF and filters in-process so we never exceed Binder's 1MB transaction limit
 * while keeping `nowRTC`/`nowELAPSED`, `Next alarm clock information`, and all clock/alarm entries intact.
 */
@Keep
class ShizukuAlarmUserService : IShizukuAlarmService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun dumpFilteredAlarms(): String {
        return runCatching {
            val process = ProcessBuilder("dumpsys", "alarm")
                .redirectErrorStream(true)
                .start()

            val out = StringBuilder(8192)
            var inNextAlarmClockSection = false
            var keepCurrentAlarmBlock = false
            var currentHeaderIndent = 0
            var stoppedAtStats = false

            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (!stoppedAtStats && out.length < 48_000) {
                        val trimmed = line.trim()
                        val indent = line.length - line.trimStart().length
                        when {
                            line.contains("nowRTC=") -> {
                                out.append(line).append('\n')
                            }
                            line.contains("Next alarm clock information:") -> {
                                inNextAlarmClockSection = true
                                out.append(line).append('\n')
                            }
                            inNextAlarmClockSection -> {
                                if (trimmed.isEmpty() ||
                                    line.contains("Pending alarm batches:") ||
                                    trimmed.endsWith("pending alarms:")
                                ) {
                                    inNextAlarmClockSection = false
                                    out.append(line).append('\n')
                                } else {
                                    out.append(line).append('\n')
                                }
                            }
                            trimmed.startsWith("Temporary Quota Reserves:") ||
                                trimmed.startsWith("Next wake from idle:") ||
                                trimmed.startsWith("Past-due") ||
                                trimmed.startsWith("Broadcast ref count:") ||
                                trimmed.startsWith("Alarm Stats:") -> {
                                stoppedAtStats = true
                            }
                            isAlarmHeaderLine(line) -> {
                                currentHeaderIndent = indent
                                keepCurrentAlarmBlock = looksInterestingAlarmHeader(line)
                                if (keepCurrentAlarmBlock) {
                                    out.append(line).append('\n')
                                }
                            }
                            trimmed.startsWith("Batch{") -> {
                                keepCurrentAlarmBlock = false
                            }
                            keepCurrentAlarmBlock -> {
                                if (trimmed.isNotEmpty() && indent > currentHeaderIndent) {
                                    if (line.contains("tag=") ||
                                        line.contains("flags=") ||
                                        line.contains("alarmClock=") ||
                                        trimmed.startsWith("Alarm clock:") ||
                                        trimmed.startsWith("triggerTime=") ||
                                        line.contains("operation=")
                                    ) {
                                        out.append(line).append('\n')
                                    }
                                } else {
                                    keepCurrentAlarmBlock = false
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }

            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
            out.toString()
        }.getOrElse { err ->
            "ERR:${err.message ?: "dumpsys_failed"}"
        }
    }

    override fun silenceActiveAlarmKey(): String {
        return runCatching {
            val process = ProcessBuilder("input", "keyevent", "KEYCODE_VOLUME_DOWN")
                .redirectErrorStream(true)
                .start()
            val ok = process.waitFor(3, TimeUnit.SECONDS)
            if (!ok) {
                process.destroyForcibly()
                "ERR:timeout"
            } else {
                "OK:keyevent_vol_down"
            }
        }.getOrElse { err ->
            "ERR:${err.message ?: "keyevent_error"}"
        }
    }

    private fun isAlarmHeaderLine(line: String): Boolean {
        val t = line.trimStart()
        return t.startsWith("RTC_WAKEUP #") ||
            t.startsWith("ELAPSED_WAKEUP #") ||
            t.startsWith("RTC #") ||
            t.startsWith("ELAPSED #")
    }

    private fun looksInterestingAlarmHeader(line: String): Boolean {
        val pkg = DumpsysAlarmParser.extractPackageFromAlarmHeader(line)
        if (pkg == "android" || pkg == "com.wakesync.app") return false
        if (pkg.isNotEmpty() && DumpsysAlarmParser.isKnownClockPackage(pkg)) return true
        // Keep wakeup alarms so `Alarm clock:` / `alarmClock=` sub-lines from 3rd-party alarm apps aren't dropped
        return line.contains("RTC_WAKEUP #") || line.contains("ELAPSED_WAKEUP #")
    }
}
