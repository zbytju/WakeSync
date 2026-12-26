package com.wakesync.shared

/**
 * Zero-dependency, line-delimited JSON wire codec for Bluetooth RFCOMM transport.
 * Designed to avoid external serialization dependencies in both :phone and :watch modules
 * while cleanly handling Unicode Chinese labels, quotes, and forward-compatible fields.
 */
object WakeSyncProtocol {

    fun encode(msg: WireMessage): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"v\":").append(WakeSyncConstants.PROTOCOL_VERSION)
        sb.append(",\"seq\":").append(msg.seq)
        when (msg) {
            is WireMessage.SyncList -> {
                sb.append(",\"type\":\"SYNC_LIST\"")
                sb.append(",\"sentAt\":").append(msg.sentAtMs)
                sb.append(",\"src\":\"").append(msg.source.name).append('"')
                sb.append(",\"alarms\":[")
                msg.alarms.forEachIndexed { idx, alarm ->
                    if (idx > 0) sb.append(',')
                    sb.append('{')
                    sb.append("\"id\":\"").append(escape(alarm.id)).append('"')
                    sb.append(",\"at\":").append(alarm.triggerAtMs)
                    sb.append(",\"lb\":\"").append(escape(alarm.label)).append('"')
                    sb.append(",\"pkg\":\"").append(escape(alarm.sourcePackage)).append('"')
                    sb.append(",\"snz\":").append(alarm.isSnooze)
                    sb.append('}')
                }
                sb.append(']')
                msg.prefs?.let { p ->
                    sb.append(",\"prefs\":{")
                    sb.append("\"early\":").append(p.earlyWakeMinutes)
                    sb.append(",\"off\":").append(p.skipWhenOffWrist)
                    sb.append(",\"chg\":").append(p.skipWhenCharging)
                    sb.append(",\"vib\":\"").append(p.vibrationMode.name).append('"')
                    sb.append(",\"stop\":").append(p.autoStopSec)
                    sb.append(",\"snzM\":").append(p.snoozeMinutes)
                    sb.append('}')
                }
            }

            is WireMessage.RingNow -> {
                sb.append(",\"type\":\"RING_NOW\"")
                sb.append(",\"aid\":\"").append(escape(msg.alarmId)).append('"')
                sb.append(",\"at\":").append(msg.triggerAtMs)
                sb.append(",\"lb\":\"").append(escape(msg.label)).append('"')
                sb.append(",\"early\":").append(msg.isEarlyWake)
                sb.append(",\"origAt\":").append(msg.originalAlarmAtMs)
                sb.append(",\"test\":").append(msg.isTest)
            }

            is WireMessage.StopAlarm -> {
                sb.append(",\"type\":\"STOP_ALARM\"")
                sb.append(",\"aid\":\"").append(escape(msg.alarmId)).append('"')
                sb.append(",\"rsn\":\"").append(escape(msg.reason)).append('"')
            }

            is WireMessage.RemoteDismiss -> {
                sb.append(",\"type\":\"REMOTE_DISMISS\"")
                sb.append(",\"aid\":\"").append(escape(msg.alarmId)).append('"')
                sb.append(",\"origAt\":").append(msg.originalAlarmAtMs)
                sb.append(",\"sil\":").append(msg.silencePhone)
            }

            is WireMessage.RemoteSnooze -> {
                sb.append(",\"type\":\"REMOTE_SNOOZE\"")
                sb.append(",\"aid\":\"").append(escape(msg.alarmId)).append('"')
                sb.append(",\"snzM\":").append(msg.snoozeMinutes)
                sb.append(",\"until\":").append(msg.snoozeUntilMs)
            }

            is WireMessage.SyncRequest -> {
                sb.append(",\"type\":\"SYNC_REQ\"")
            }

            is WireMessage.Ping -> {
                sb.append(",\"type\":\"PING\"")
                sb.append(",\"sentAt\":").append(msg.sentAtMs)
            }

            is WireMessage.Ack -> {
                sb.append(",\"type\":\"ACK\"")
                sb.append(",\"ok\":").append(msg.ok)
                sb.append(",\"dtl\":\"").append(escape(msg.detail)).append('"')
                sb.append(",\"bat\":").append(msg.batteryPercent)
                sb.append(",\"slp\":").append(msg.sleepModeActive)
                sb.append(",\"cnt\":").append(msg.watchAlarmCount)
            }
        }
        sb.append('}')
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun decode(rawLine: String): WireMessage? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.length > WakeSyncConstants.MAX_FRAME_BYTES) return null
        val root = runCatching { MiniJsonParser(trimmed).parseValue() as? Map<String, Any?> }.getOrNull()
            ?: return null
        val type = root["type"] as? String ?: return null
        val seq = root.longVal("seq", 0L)

        return when (type) {
            "SYNC_LIST" -> {
                val sentAt = root.longVal("sentAt", 0L)
                val src = SyncSource.fromName(root["src"] as? String)
                val rawAlarms = root["alarms"] as? List<*> ?: emptyList<Any>()
                val alarms = rawAlarms.mapNotNull { item ->
                    val map = item as? Map<String, Any?> ?: return@mapNotNull null
                    val at = map.longVal("at", 0L)
                    if (at <= 0L) return@mapNotNull null
                    SyncedAlarm(
                        id = (map["id"] as? String).orEmpty().ifBlank { "a_$at" },
                        triggerAtMs = at,
                        label = (map["lb"] as? String).orEmpty(),
                        sourcePackage = (map["pkg"] as? String).orEmpty(),
                        isSnooze = map.boolVal("snz", false)
                    )
                }
                val prefsMap = root["prefs"] as? Map<String, Any?>
                val prefs = prefsMap?.let { p ->
                    WatchSyncPrefs(
                        earlyWakeMinutes = p.intVal("early", 0).coerceIn(0, 15),
                        skipWhenOffWrist = p.boolVal("off", true),
                        skipWhenCharging = p.boolVal("chg", true),
                        vibrationMode = VibrationMode.fromName(p["vib"] as? String),
                        autoStopSec = p.intVal("stop", WakeSyncConstants.DEFAULT_AUTO_STOP_SEC).coerceIn(15, 300),
                        snoozeMinutes = p.intVal("snzM", WakeSyncConstants.DEFAULT_SNOOZE_MIN).coerceIn(1, 30)
                    )
                }
                WireMessage.SyncList(seq, sentAt, src, alarms, prefs)
            }

            "RING_NOW" -> WireMessage.RingNow(
                seq = seq,
                alarmId = (root["aid"] as? String).orEmpty(),
                triggerAtMs = root.longVal("at", 0L),
                label = (root["lb"] as? String).orEmpty(),
                isEarlyWake = root.boolVal("early", false),
                originalAlarmAtMs = root.longVal("origAt", 0L),
                isTest = root.boolVal("test", false)
            )

            "STOP_ALARM" -> WireMessage.StopAlarm(
                seq = seq,
                alarmId = (root["aid"] as? String).orEmpty(),
                reason = (root["rsn"] as? String).orEmpty()
            )

            "REMOTE_DISMISS" -> WireMessage.RemoteDismiss(
                seq = seq,
                alarmId = (root["aid"] as? String).orEmpty(),
                originalAlarmAtMs = root.longVal("origAt", 0L),
                silencePhone = root.boolVal("sil", true)
            )

            "REMOTE_SNOOZE" -> WireMessage.RemoteSnooze(
                seq = seq,
                alarmId = (root["aid"] as? String).orEmpty(),
                snoozeMinutes = root.intVal("snzM", WakeSyncConstants.DEFAULT_SNOOZE_MIN).coerceIn(1, 30),
                snoozeUntilMs = root.longVal("until", 0L)
            )

            "SYNC_REQ" -> WireMessage.SyncRequest(seq)

            "PING" -> WireMessage.Ping(seq, root.longVal("sentAt", 0L))

            "ACK" -> WireMessage.Ack(
                seq = seq,
                ok = root.boolVal("ok", false),
                detail = (root["dtl"] as? String).orEmpty(),
                batteryPercent = root.intVal("bat", -1),
                sleepModeActive = root.boolVal("slp", false),
                watchAlarmCount = root.intVal("cnt", 0)
            )

            else -> null
        }
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun Map<String, Any?>.longVal(key: String, default: Long): Long {
        val v = this[key] ?: return default
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }
    }

    private fun Map<String, Any?>.intVal(key: String, default: Int): Int {
        return longVal(key, default.toLong()).toInt()
    }

    private fun Map<String, Any?>.boolVal(key: String, default: Boolean): Boolean {
        val v = this[key] ?: return default
        return when (v) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> default
        }
    }

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) return null
            return when (val c = src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                else -> {
                    if (c == '-' || c in '0'..'9') parseNumber()
                    else throw IllegalArgumentException("Unexpected char '$c' at $pos")
                }
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWs()
                val key = parseString()
                skipWs()
                requireChar(':')
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else {
                    break
                }
            }
            requireChar('}')
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list.add(parseValue())
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else {
                    break
                }
            }
            requireChar(']')
            return list
        }

        private fun parseString(): String {
            requireChar('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < src.length) {
                    when (val esc = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (pos + 4 <= src.length) {
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseBoolean(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4
                true
            } else if (src.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                throw IllegalArgumentException("Invalid boolean at $pos")
            }
        }

        private fun parseNull(): Any? {
            if (src.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid null at $pos")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun requireChar(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos++
        }
    }
}
