package com.wakesync.app.bt

import android.annotation.SuppressLint
import android.content.Context
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.shared.WakeSyncConstants
import com.wakesync.shared.WakeSyncProtocol
import com.wakesync.shared.WireMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID

data class RfcommSendResult(
    val ack: WireMessage.Ack?,
    val error: String = ""
)

/**
 * On-demand short-lived Phone -> Watch Classic Bluetooth RFCOMM sender.
 * Multiplexes over the already-connected phone<->watch BR/EDR ACL link, writes a single
 * protocol frame, reads the Watch ACK (including battery & sleep-mode status), and closes immediately.
 * Serialized with a Mutex so concurrent SyncList / RingNow / StopAlarm calls never collide on the
 * watch's single RFCOMM accept loop.
 */
object PhoneRfcommClient {

    private val sendMutex = Mutex()

    @SuppressLint("MissingPermission")
    suspend fun sendToWatch(
        context: Context,
        store: PhoneSyncStore,
        message: WireMessage,
        maxAttempts: Int = 2
    ): RfcommSendResult = sendMutex.withLock {
        withContext(Dispatchers.IO) {
        if (!PhoneBluetoothHelper.hasConnectPermission(context)) {
            return@withContext RfcommSendResult(null, "缺少蓝牙连接权限")
        }
        if (!PhoneBluetoothHelper.isBluetoothEnabled(context)) {
            return@withContext RfcommSendResult(null, "手机蓝牙未开启")
        }

        val target = PhoneBluetoothHelper.resolveTargetWatch(context, store)
            ?: return@withContext RfcommSendResult(null, "未选择或未找到已配对的手表")

        val adapter = PhoneBluetoothHelper.getAdapter(context)
            ?: return@withContext RfcommSendResult(null, "蓝牙适配器不可用")
        val device = runCatching { adapter.getRemoteDevice(target.address) }.getOrNull()
            ?: return@withContext RfcommSendResult(null, "无法定位目标手表")
        val uuid = UUID.fromString(WakeSyncConstants.WATCH_SPP_UUID)

        var lastError = "手表蓝牙监听未就绪"
        repeat(maxAttempts.coerceIn(1, 3)) { attempt ->
            val socket = runCatching {
                device.createInsecureRfcommSocketToServiceRecord(uuid)
            }.getOrElse {
                runCatching { device.createRfcommSocketToServiceRecord(uuid) }.getOrNull()
            }

            if (socket == null) {
                lastError = "创建 RFCOMM 通道失败"
            } else {
                try {
                    socket.connect()
                    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
                    val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                    writer.write(WakeSyncProtocol.encode(message))
                    writer.write("\n")
                    writer.flush()

                    val ackLine = reader.readLine()
                    val ack = ackLine?.let { WakeSyncProtocol.decode(it) as? WireMessage.Ack }
                    if (ack != null) {
                        store.updateRuntime {
                            it.copy(
                                watchBatteryPercent = if (ack.batteryPercent >= 0) ack.batteryPercent else it.watchBatteryPercent,
                                watchSleepModeActive = ack.sleepModeActive,
                                watchReportedAlarmCount = ack.watchAlarmCount
                            )
                        }
                        return@withContext RfcommSendResult(ack)
                    }
                    lastError = "手表未返回确认"
                } catch (e: Throwable) {
                    lastError = e.message ?: "蓝牙连接超时（请确认手表端已授权防强杀监听）"
                } finally {
                    runCatching { socket.close() }
                }
            }
            if (attempt < maxAttempts - 1) {
                delay(700L)
            }
        }

        RfcommSendResult(null, lastError)
        }
    }
}
