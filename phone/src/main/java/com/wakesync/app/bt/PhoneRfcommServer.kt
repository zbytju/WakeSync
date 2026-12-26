package com.wakesync.app.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.wakesync.shared.WakeSyncConstants
import com.wakesync.shared.WakeSyncProtocol
import com.wakesync.shared.WireMessage
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand Classic BT RFCOMM listener on Phone.
 * Opened strictly during the active alarm wake window (or while phone UI is open)
 * to receive Watch -> Phone REMOTE_DISMISS / REMOTE_SNOOZE / SYNC_REQ without overnight drain.
 */
class PhoneRfcommServer(
    private val context: Context,
    private val onMessage: (WireMessage) -> WireMessage.Ack
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        acceptThread = Thread({
            while (running.get()) {
                if (!PhoneBluetoothHelper.hasConnectPermission(appCtx) ||
                    !PhoneBluetoothHelper.isBluetoothEnabled(appCtx)
                ) {
                    sleepQuietly(3000L)
                    continue
                }
                val sock = openServerSocket(appCtx)
                if (sock == null) {
                    sleepQuietly(3000L)
                    continue
                }
                serverSocket = sock
                try {
                    while (running.get()) {
                        val client = sock.accept()
                        handleClient(client)
                    }
                } catch (_: Throwable) {
                    // Closed on stop
                } finally {
                    runCatching { sock.close() }
                    if (serverSocket === sock) serverSocket = null
                }
            }
        }, "WakeSync-PhoneRfcomm").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    @SuppressLint("MissingPermission")
    private fun openServerSocket(context: Context): BluetoothServerSocket? {
        val adapter = PhoneBluetoothHelper.getAdapter(context) ?: return null
        val uuid = UUID.fromString(WakeSyncConstants.PHONE_SPP_UUID)
        return runCatching {
            adapter.listenUsingInsecureRfcommWithServiceRecord(WakeSyncConstants.PHONE_SPP_NAME, uuid)
        }.getOrElse {
            runCatching {
                adapter.listenUsingRfcommWithServiceRecord(WakeSyncConstants.PHONE_SPP_NAME, uuid)
            }.getOrNull()
        }
    }

    private fun handleClient(socket: BluetoothSocket) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            val line = reader.readLine() ?: return
            val msg = WakeSyncProtocol.decode(line)
            val ack = if (msg != null) {
                onMessage(msg)
            } else {
                WireMessage.Ack(0L, false, "无效帧")
            }
            writer.write(WakeSyncProtocol.encode(ack))
            writer.write("\n")
            writer.flush()
        } catch (_: Throwable) {
            // Peer closed
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // Woken on stop
        }
    }
}
