package com.wakesync.shared

/**
 * Parses Android `dumpsys alarm` text (collected via Shizuku UID 2000) into a normalized list
 * of upcoming user alarms across stock system Clock apps and third-party alarm apps.
 */
object DumpsysAlarmParser {

    private val nowRtcRegex = Regex("""nowRTC=(\d+)""")
    private val nowElapsedRegex = Regex("""nowELAPSED=(\d+)""")

    // Matches both legacy Android 10-13 and modern Android 14-17 Alarm{...} headers:
    //   RTC_WAKEUP #0: Alarm{abc type 0 when 1798300800000 com.android.deskclock}
    //   RTC_WAKEUP #0: Alarm{abc type 0 origWhen 1798300800000 whenElapsed 54128911 com.oem.deskclock}
    //   RTC_WAKEUP #104: Alarm{abc type 0 origWhen 1798329300000 whenElapsed 644998151 PendingIntent{...} com.oem.deskclock procName com.oem.deskclock}
    private val alarmHeaderRegex = Regex(
        """^\s*(RTC_WAKEUP|ELAPSED_WAKEUP|RTC|ELAPSED)\s+#\d+:\s+Alarm\{[^\s]+\s+type\s+(\d+)\s+(?:origWhen|when)\s+(\d+)(?:\s+whenElapsed\s+(\d+))?\s+(.*)\}\s*$"""
    )

    private val procNameSuffixRegex = Regex("""\s+procName\s+\S+$""")
    private val nextAlarmTimeRegex = Regex("""\buser:0\b.*\btime:(\d{12,15})\b""")
    private val tagRegex = Regex("""tag=\*?w?alarm\*?:(.+)$""")
    private val flagsRegex = Regex("""flags=0x([0-9a-fA-F]+)""")
    private val alarmClockTriggerRegex = Regex("""triggerTime=(\d{12,15})\b""")
    private val alarmClockCreatorRegex = Regex("""PendingIntentRecord\{[^\s]+\s+([a-zA-Z0-9_.-]+)\s+""")

    // Android AlarmManagerService FLAG_WAKE_FROM_IDLE = 0x2 (setAlarmClock always sets flag 0x3 = STANDALONE | WAKE_FROM_IDLE)
    private const val FLAG_WAKE_FROM_IDLE = 0x2

    data class ParseConfig(
        val allowedPackages: Set<String> = emptySet(),
        val blockedPackages: Set<String> = emptySet(),
        val includeNonClockPackagesWithAlarmClockFlag: Boolean = true
    )

    fun parse(
        dumpText: String,
        fallbackNowMs: Long = System.currentTimeMillis(),
        config: ParseConfig = ParseConfig()
    ): List<SyncedAlarm> {
        if (dumpText.isBlank()) return emptyList()

        val nowRtc = nowRtcRegex.find(dumpText)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: fallbackNowMs
        val nowElapsed = nowElapsedRegex.find(dumpText)?.groupValues?.getOrNull(1)?.toLongOrNull()

        val results = ArrayList<SyncedAlarm>()
        val lines = dumpText.lines()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]

            // 1. Capture explicit Next alarm clock info blocks if present
            val nextClockEpoch = nextAlarmTimeRegex.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (nextClockEpoch != null && nextClockEpoch > nowRtc - 60_000L) {
                val nextLinePkg = lines.getOrNull(i + 1)
                    ?.let { alarmClockCreatorRegex.find(it)?.groupValues?.getOrNull(1) }
                    .orEmpty()
                if (nextLinePkg.isEmpty() || !config.blockedPackages.contains(nextLinePkg)) {
                    results.add(
                        SyncedAlarm(
                            id = "ac_${nextLinePkg}_$nextClockEpoch",
                            triggerAtMs = nextClockEpoch,
                            label = "",
                            sourcePackage = nextLinePkg
                        )
                    )
                }
            }
            if (line.contains("AlarmClockInfo", ignoreCase = true) || line.contains("triggerTime=")) {
                val trigger = alarmClockTriggerRegex.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
                if (trigger != null && trigger > nowRtc - 60_000L) {
                    val pkg = alarmClockCreatorRegex.find(line)?.groupValues?.getOrNull(1)
                        ?: lines.getOrNull(i + 1)?.let { alarmClockCreatorRegex.find(it)?.groupValues?.getOrNull(1) }
                        ?: ""
                    if (pkg.isEmpty() || !config.blockedPackages.contains(pkg)) {
                        results.add(
                            SyncedAlarm(
                                id = "ac_${pkg}_$trigger",
                                triggerAtMs = trigger,
                                label = "",
                                sourcePackage = pkg
                            )
                        )
                    }
                }
            }

            // 2. Capture individual scheduled alarms inside Pending alarm lists / batches
            val header = alarmHeaderRegex.find(line)
            if (header != null) {
                val headerIndent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                val kind = header.groupValues[1]
                val type = header.groupValues[2].toIntOrNull() ?: -1
                val rawWhen = header.groupValues[3].toLongOrNull() ?: 0L
                val whenElapsedInline = header.groupValues[4].toLongOrNull()
                var pkg = extractPackageFromHeaderTail(header.groupValues[5])

                // Scan following indented detail lines belonging to this Alarm{...}
                var tag = ""
                var flags = 0
                var hasAlarmClockObject = false
                var explicitAlarmClockTrigger: Long? = null

                var j = i + 1
                while (j < lines.size) {
                    val sub = lines[j]
                    val subTrimmed = sub.trimStart()
                    val subIndent = sub.length - subTrimmed.length
                    if (subTrimmed.isEmpty() ||
                        subIndent <= headerIndent ||
                        alarmHeaderRegex.containsMatchIn(sub) ||
                        subTrimmed.startsWith("Batch{")
                    ) {
                        break
                    }
                    tagRegex.find(sub)?.groupValues?.getOrNull(1)?.trim()?.let { tag = it }
                    flagsRegex.find(sub)?.groupValues?.getOrNull(1)?.toIntOrNull(16)?.let { flags = it }
                    if (sub.contains("alarmClock=AlarmClockInfo", ignoreCase = true) ||
                        subTrimmed.startsWith("Alarm clock:")
                    ) {
                        hasAlarmClockObject = true
                        alarmClockTriggerRegex.find(sub)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let {
                            explicitAlarmClockTrigger = it
                        }
                    } else if (hasAlarmClockObject && subTrimmed.startsWith("triggerTime=")) {
                        alarmClockTriggerRegex.find(sub)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let {
                            explicitAlarmClockTrigger = it
                        }
                    }
                    if (pkg.isBlank() && subTrimmed.startsWith("operation=")) {
                        alarmClockCreatorRegex.find(sub)?.groupValues?.getOrNull(1)?.let { pkg = it }
                    }
                    j++
                }

                val triggerMs = explicitAlarmClockTrigger ?: computeWallTimeMs(
                    kind = kind,
                    type = type,
                    rawWhen = rawWhen,
                    whenElapsedInline = whenElapsedInline,
                    nowRtc = nowRtc,
                    nowElapsed = nowElapsed
                )

                if (triggerMs != null &&
                    triggerMs >= nowRtc - 60_000L &&
                    triggerMs <= nowRtc + 31L * 86_400_000L &&
                    shouldAcceptAlarm(pkg, tag, flags, hasAlarmClockObject, config)
                ) {
                    val isSnooze = tag.contains("SNOOZE", ignoreCase = true)
                    results.add(
                        SyncedAlarm(
                            id = "ds_${pkg}_$triggerMs",
                            triggerAtMs = triggerMs,
                            label = if (isSnooze) "贪睡闹钟" else "",
                            sourcePackage = pkg,
                            isSnooze = isSnooze
                        )
                    )
                }

                i = j
                continue
            }

            i++
        }

        return AlarmScheduleEngine.normalizeAlarms(results, nowRtc)
    }

    private fun computeWallTimeMs(
        kind: String,
        type: Int,
        rawWhen: Long,
        whenElapsedInline: Long?,
        nowRtc: Long,
        nowElapsed: Long?
    ): Long? {
        return when {
            kind.startsWith("RTC") || type == 0 || type == 1 -> {
                if (rawWhen > 1_500_000_000_000L) rawWhen else null
            }
            kind.startsWith("ELAPSED") || type == 2 || type == 3 -> {
                val baseElapsed = nowElapsed ?: return null
                val targetElapsed = whenElapsedInline ?: rawWhen
                val delta = targetElapsed - baseElapsed
                nowRtc + delta
            }
            else -> null
        }
    }

    private fun shouldAcceptAlarm(
        pkg: String,
        tag: String,
        flags: Int,
        hasAlarmClockObject: Boolean,
        config: ParseConfig
    ): Boolean {
        if (pkg.isBlank() || pkg == "android" || pkg == "com.wakesync.app") return false
        if (config.blockedPackages.contains(pkg)) return false

        val upperTag = tag.uppercase()
        if (WakeSyncConstants.IGNORED_ALARM_TAG_KEYWORDS.any { upperTag.contains(it) }) {
            return false
        }

        val isClockPkg = isKnownClockPackage(pkg, config.allowedPackages)
        val isAlarmClockFlagged = hasAlarmClockObject || (flags and FLAG_WAKE_FROM_IDLE) != 0

        if (config.allowedPackages.isNotEmpty()) {
            if (config.allowedPackages.contains(pkg)) {
                return isAlarmClockFlagged || isLikelyUserAlarmTag(tag)
            }
            return config.includeNonClockPackagesWithAlarmClockFlag && hasAlarmClockObject
        }

        if (hasAlarmClockObject) {
            return config.includeNonClockPackagesWithAlarmClockFlag || isClockPkg
        }

        if (isClockPkg) {
            return isAlarmClockFlagged || isLikelyUserAlarmTag(tag)
        }

        return false
    }

    fun extractPackageFromAlarmHeader(line: String): String {
        val match = alarmHeaderRegex.find(line) ?: return ""
        return extractPackageFromHeaderTail(match.groupValues[5])
    }

    private fun extractPackageFromHeaderTail(tail: String): String {
        val cleaned = tail.trim().replace(procNameSuffixRegex, "").trim()
        val lastToken = cleaned.substringAfterLast(' ').trim()
        if (lastToken.isNotEmpty() && lastToken.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) {
            return lastToken
        }
        return alarmClockCreatorRegex.find(cleaned)?.groupValues?.getOrNull(1).orEmpty()
    }

    fun isKnownClockPackage(pkg: String, customAllowed: Set<String> = emptySet()): Boolean {
        if (customAllowed.contains(pkg)) return true
        val lower = pkg.lowercase()
        // Exclude smartwatch companion / system power / calendar apps that happen to contain "sleep"
        if (lower.contains("health") || lower.contains("powermanager") || lower.contains("systemui")) {
            return false
        }
        return WakeSyncConstants.DEFAULT_ALARM_PACKAGE_HINTS.any { hint ->
            lower.contains(hint)
        }
    }

    private fun isLikelyUserAlarmTag(tag: String): Boolean {
        if (tag.isBlank()) return false
        val upper = tag.uppercase()
        return upper.contains("ALARM_ALERT") ||
            upper.contains("CHANGE_STATE") ||
            upper.contains("ALARM") ||
            upper.contains("WAKE") ||
            upper.contains("RING") ||
            upper.contains("SNOOZE")
    }
}
