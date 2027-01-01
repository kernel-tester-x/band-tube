package com.marvis.bandtube.interconnect

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

class OpenMemeBandClient(
    private val context: Context,
    private val onStatus: (connected: Boolean, text: String) -> Unit,
    private val onCommand: (cmd: String) -> Unit
) {
    companion object {
        private const val TAG = "BandTubeOMB"
        const val ACTION_BRIDGE = "club.touchtech.openmemeband.INTERCONNECT_BRIDGE"
        private const val MSG_REGISTER = 1
        private const val MSG_UNREGISTER = 2
        private const val MSG_SEND = 3
        private const val MSG_OPEN_APP = 4
        private const val MSG_STATE = 10
        private const val MSG_MESSAGE = 11
        private const val MSG_SEND_RESULT = 12
        private const val RETRY_MS = 4000L
        private const val SEND_WATCHDOG_MS = 700L
    }

    private data class QueuedMsg(
        val text: String,
        val isFrameChunk: Boolean,
        val onDone: (() -> Unit)?
    )

    private val main = Handler(Looper.getMainLooper())
    private val seqGen = AtomicInteger(1)
    private var serviceMessenger: Messenger? = null
    private var bound = false
    private var running = false
    private var bandConnected = false
    private var hostPackage: String? = null

    private val sendQueue = ArrayDeque<QueuedMsg>()
    private val ctrlQueue = ArrayDeque<QueuedMsg>()
    private var sendingInFlight = false
    private var inFlightSeq = -1
    private var inFlightDone: (() -> Unit)? = null
    private var sendWatchdog: Runnable? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val data = msg.data ?: Bundle.EMPTY
            when (msg.what) {
                MSG_STATE -> {
                    val conn = data.getBoolean("connected", false)
                    val installed = data.getBoolean("installed", false)
                    bandConnected = conn
                    val label = when {
                        conn && installed -> "OpenMemeBand: Band ready"
                        conn -> "OpenMemeBand: Connected (install BandTube .rpk)"
                        else -> "OpenMemeBand: Waiting for band..."
                    }
                    onStatus(conn, label)
                }
                MSG_MESSAGE -> {
                    val text = data.getString("text")
                        ?: data.getByteArray("payload")?.let { String(it, StandardCharsets.UTF_8) }
                    if (!text.isNullOrEmpty()) {
                        if (!bandConnected) {
                            bandConnected = true
                            onStatus(true, "OpenMemeBand: Band ready")
                        }
                        onCommand(text)
                    }
                }
                MSG_SEND_RESULT -> {
                    val seq = data.getInt("seq", -1)
                    if (sendingInFlight && (seq == inFlightSeq || seq == -1)) {
                        finishOne()
                    }
                }
            }
        }
    }

    private val clientMessenger = Messenger(incomingHandler)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceMessenger = Messenger(service)
            bound = true
            sendRegister()
            onStatus(false, "OpenMemeBand bound (${name?.packageName})")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            bound = false
            bandConnected = false
            clearInFlight()
            onStatus(false, "OpenMemeBand disconnected")
            scheduleReconnect()
        }
    }

    fun isInstalled(): Boolean = resolveBridgeIntent() != null

    fun isConnected(): Boolean = bound && bandConnected

    fun start() {
        running = true
        bindBridge()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        sendQueue.clear()
        ctrlQueue.clear()
        clearInFlight()
        if (bound) {
            runCatching {
                val msg = Message.obtain(null, MSG_UNREGISTER).apply {
                    data = Bundle().apply { putString("pkg", context.packageName) }
                }
                serviceMessenger?.send(msg)
            }
            runCatching { context.unbindService(conn) }
        }
        bound = false
        bandConnected = false
        serviceMessenger = null
    }

    fun openBandApp(): Boolean {
        val srv = serviceMessenger ?: return false
        return runCatching {
            val msg = Message.obtain(null, MSG_OPEN_APP).apply {
                replyTo = clientMessenger
                data = Bundle().apply { putString("pkg", context.packageName) }
            }
            srv.send(msg)
            true
        }.getOrDefault(false)
    }

    fun clearPendingFrames() {
        main.post {
            val it = sendQueue.iterator()
            while (it.hasNext()) {
                if (it.next().isFrameChunk) it.remove()
            }
        }
    }

    fun send(text: String, isFrameChunk: Boolean = false, onDone: (() -> Unit)? = null): Boolean {
        if (!bound || !bandConnected || serviceMessenger == null) return false
        main.post {
            if (sendQueue.size > 24) {
                val it = sendQueue.iterator()
                while (it.hasNext() && sendQueue.size > 12) {
                    if (it.next().isFrameChunk) it.remove()
                }
            }
            (if (isFrameChunk) sendQueue else ctrlQueue).addLast(QueuedMsg(text, isFrameChunk, onDone))
            pumpQueue()
        }
        return true
    }

    private fun resolveBridgeIntent(): Intent? {
        val probe = Intent(ACTION_BRIDGE)
        val matches = context.packageManager.queryIntentServices(probe, 0)
        val info = matches.firstOrNull()?.serviceInfo ?: return null
        hostPackage = info.packageName
        return Intent(ACTION_BRIDGE).apply {
            setClassName(info.packageName, info.name)
        }
    }

    private fun bindBridge() {
        if (!running || bound) return
        val intent = resolveBridgeIntent()
        if (intent == null) {
            onStatus(false, "OpenMemeBand bridge not installed")
            scheduleReconnect()
            return
        }
        val ok = runCatching {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrElse { e ->
            Log.w(TAG, "bindService failed: ${e.message}")
            false
        }
        if (!ok) {
            onStatus(false, "OpenMemeBand bind failed")
            scheduleReconnect()
        }
    }

    private fun sendRegister() {
        val srv = serviceMessenger ?: return
        runCatching {
            val msg = Message.obtain(null, MSG_REGISTER).apply {
                replyTo = clientMessenger
                data = Bundle().apply { putString("pkg", context.packageName) }
            }
            srv.send(msg)
        }.onFailure {
            Log.w(TAG, "register failed: ${it.message}")
        }
    }

    private fun pumpQueue() {
        if (sendingInFlight) return
        val next = ctrlQueue.pollFirst() ?: sendQueue.pollFirst() ?: return
        val srv = serviceMessenger ?: return
        val seq = seqGen.incrementAndGet()
        sendingInFlight = true
        inFlightSeq = seq
        inFlightDone = next.onDone

        val wd = Runnable {
            if (sendingInFlight && inFlightSeq == seq) {
                finishOne()
            }
        }
        sendWatchdog = wd
        main.postDelayed(wd, SEND_WATCHDOG_MS)

        val ok = runCatching {
            val msg = Message.obtain(null, MSG_SEND).apply {
                replyTo = clientMessenger
                data = Bundle().apply {
                    putString("pkg", context.packageName)
                    putString("text", next.text)
                    putInt("seq", seq)
                }
            }
            srv.send(msg)
            true
        }.getOrDefault(false)

        if (!ok) {
            finishOne()
        }
    }

    private fun finishOne() {
        sendWatchdog?.let { main.removeCallbacks(it) }
        sendWatchdog = null
        val done = inFlightDone
        inFlightDone = null
        sendingInFlight = false
        inFlightSeq = -1
        done?.invoke()
        pumpQueue()
    }

    private fun clearInFlight() {
        sendWatchdog?.let { main.removeCallbacks(it) }
        sendWatchdog = null
        inFlightDone = null
        sendingInFlight = false
        inFlightSeq = -1
    }

    private fun scheduleReconnect() {
        if (!running) return
        main.postDelayed({ bindBridge() }, RETRY_MS)
    }
}
