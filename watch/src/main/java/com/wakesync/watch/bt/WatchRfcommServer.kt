package com.wakesync.watch.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.WakeSyncConstants
import com.wakesync.shared.WakeSyncProtocol
import com.wakesync.shared.WireMessage
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchAlertService
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-polling, zero-WakeLock Classic Bluetooth RFCOMM listener hosted inside
 * WatchKeepAliveListenerService. Blocks on kernel accept() over the existing
 * phone<->watch BR/EDR ACL link and immediately closes each short-lived client
 * socket after replying with an ACK.
 */
class WatchRfcommServer(private val context: Context) {

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val store = WatchSyncStore.getInstance(appCtx)

        acceptThread = Thread({
            var backoffMs = 1500L
            while (running.get()) {
                if (!WatchBluetoothHelper.isBluetoothEnabled(appCtx) ||
                    !WatchBluetoothHelper.hasBluetoothPermission(appCtx)
                ) {
                    store.updateRuntime { it.copy(isRfcommListening = false) }
                    sleepQuietly(5000L)
                    continue
                }

                val sock = openServerSocket(appCtx)
                if (sock == null) {
                    store.updateRuntime { it.copy(isRfcommListening = false) }
                    sleepQuietly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                    continue
                }

                backoffMs = 1500L
                serverSocket = sock
                store.updateRuntime { it.copy(isRfcommListening = true) }

                try {
                    while (running.get()) {
                        val client = sock.accept() // Kernel-blocking; 0% CPU, 0 WakeLock
                        handleClient(appCtx, store, client)
                    }
                } catch (_: Throwable) {
                    // Socket closed due to BT toggle or service shutdown
                } finally {
                    closeQuietly(sock)
                    if (serverSocket === sock) serverSocket = null
                    store.updateRuntime { it.copy(isRfcommListening = false) }
                }
            }
        }, "WakeSync-WatchRfcomm").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        closeQuietly(serverSocket)
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        WatchSyncStore.getInstance(context).updateRuntime { it.copy(isRfcommListening = false) }
    }

    @SuppressLint("MissingPermission")
    private fun openServerSocket(context: Context): BluetoothServerSocket? {
        val adapter = WatchBluetoothHelper.getAdapter(context) ?: return null
        val uuid = UUID.fromString(WakeSyncConstants.WATCH_SPP_UUID)
        return runCatching {
            adapter.listenUsingInsecureRfcommWithServiceRecord(WakeSyncConstants.WATCH_SPP_NAME, uuid)
        }.getOrElse {
            runCatching {
                adapter.listenUsingRfcommWithServiceRecord(WakeSyncConstants.WATCH_SPP_NAME, uuid)
            }.getOrNull()
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleClient(context: Context, store: WatchSyncStore, socket: BluetoothSocket) {
        try {
            val remote = socket.remoteDevice
            val remoteAddr = remote?.address.orEmpty()
            val remoteName = runCatching { remote?.name }.getOrNull().orEmpty()
            if (remoteAddr.isNotBlank()) {
                store.updateConfig { cfg ->
                    if (cfg.phoneAddress.isBlank() || cfg.phoneAddress.equals(remoteAddr, true)) {
                        cfg.copy(phoneAddress = remoteAddr, phoneName = remoteName.ifBlank { cfg.phoneName })
                    } else cfg
                }
                store.updateRuntime { it.copy(isPhoneConnected = true) }
            }

            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))

            val line = reader.readLine() ?: return
            val msg = WakeSyncProtocol.decode(line)
            val ack = if (msg != null) {
                dispatchMessage(context, store, msg)
            } else {
                WireMessage.Ack(seq = 0L, ok = false, detail = "无效协议帧")
            }

            writer.write(WakeSyncProtocol.encode(ack))
            writer.write("\n")
            writer.flush()
        } catch (_: Throwable) {
            // Short-lived peer disconnected
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun dispatchMessage(
        context: Context,
        store: WatchSyncStore,
        msg: WireMessage
    ): WireMessage.Ack {
        val bat = WatchBluetoothHelper.getBatteryPercent(context)
        val slp = WatchBluetoothHelper.isSleepModeActive(context)

        return when (msg) {
            is WireMessage.SyncList -> {
                val saved = store.replaceAlarms(msg.alarms, msg.source, msg.prefs)
                WatchAlarmScheduler.rescheduleNext(context, store)
                val nextText = saved.firstOrNull()?.let { AlarmScheduleEngine.formatHm(it.triggerAtMs) } ?: "无"
                store.appendLog(
                    "收到手机闹钟同步（${saved.size} 条）",
                    "来源：${msg.source.label} · 下次：$nextText"
                )
                WireMessage.Ack(
                    seq = msg.seq,
                    ok = true,
                    detail = "已同步 ${saved.size} 条",
                    batteryPercent = bat,
                    sleepModeActive = slp,
                    watchAlarmCount = saved.size
                )
            }

            is WireMessage.RingNow -> {
                store.appendLog(
                    if (msg.isTest) "收到手机测试唤醒" else "收到手机实时响铃指令",
                    msg.label.ifBlank { AlarmScheduleEngine.formatHm(msg.originalAlarmAtMs) }
                )
                WatchAlertService.triggerAlarm(
                    context = context,
                    alarmId = msg.alarmId,
                    label = msg.label,
                    originalAlarmMs = msg.originalAlarmAtMs,
                    isEarlyWake = msg.isEarlyWake,
                    isTest = msg.isTest,
                    triggerSource = "手机蓝牙实时触发"
                )
                WireMessage.Ack(
                    seq = msg.seq,
                    ok = true,
                    detail = "手表已启动无声唤醒",
                    batteryPercent = bat,
                    sleepModeActive = slp,
                    watchAlarmCount = store.alarms.value.size
                )
            }

            is WireMessage.StopAlarm -> {
                store.appendLog("手机联动停止提醒", msg.reason.ifBlank { "手机端已关闭闹钟" })
                WatchAlertService.stopFromPhone(context, msg.alarmId, msg.reason)
                WireMessage.Ack(
                    seq = msg.seq,
                    ok = true,
                    detail = "手表已停止震动",
                    batteryPercent = bat,
                    sleepModeActive = slp,
                    watchAlarmCount = store.alarms.value.size
                )
            }

            is WireMessage.Ping -> {
                WireMessage.Ack(
                    seq = msg.seq,
                    ok = true,
                    detail = "在线待机（零轮询）",
                    batteryPercent = bat,
                    sleepModeActive = slp,
                    watchAlarmCount = store.alarms.value.size
                )
            }

            else -> WireMessage.Ack(
                seq = msg.seq,
                ok = true,
                detail = "已接收",
                batteryPercent = bat,
                sleepModeActive = slp,
                watchAlarmCount = store.alarms.value.size
            )
        }
    }

    private fun closeQuietly(sock: BluetoothServerSocket?) {
        runCatching { sock?.close() }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Wake on stop
        }
    }
}
