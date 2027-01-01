package com.marvis.bandtube.interconnect

import android.content.Context

class DualInterconnectBridge(
    context: Context,
    private val onStatus: (connected: Boolean, transport: String, text: String) -> Unit,
    private val onCommand: (cmd: String) -> Unit
) {
    private var ombConnected = false
    private var xmsConnected = false
    private var lastOmbText = "Searching..."
    private var lastXmsText = "Searching..."

    private val omb = OpenMemeBandClient(
        context = context.applicationContext,
        onStatus = { conn, text ->
            ombConnected = conn
            lastOmbText = text
            emitStatus()
        },
        onCommand = { cmd ->
            onCommand(cmd)
        }
    )

    private val xms = InterconnectBridge(
        context = context.applicationContext,
        onStatus = { conn, text ->
            xmsConnected = conn
            lastXmsText = text
            emitStatus()
        },
        onCommand = { cmd ->
            if (!ombConnected) onCommand(cmd)
        }
    )

    fun start() {
        omb.start()
        xms.start()
    }

    fun stop() {
        omb.stop()
        xms.stop()
    }

    fun isConnected(): Boolean = ombConnected || xmsConnected

    fun activeTransport(): String = when {
        ombConnected -> "OpenMemeBand"
        xmsConnected -> "MiFitness"
        else -> "Offline"
    }

    fun openBandApp(): Boolean = omb.openBandApp()

    fun clearPendingFrames() {
        omb.clearPendingFrames()
        xms.clearPendingFrames()
    }

    fun send(text: String, isFrameChunk: Boolean = false, onDone: (() -> Unit)? = null): Boolean {
        if (ombConnected) return omb.send(text, isFrameChunk, onDone)
        if (xmsConnected) return xms.send(text, isFrameChunk, onDone)
        return false
    }

    private fun emitStatus() {
        when {
            ombConnected -> onStatus(true, "OpenMemeBand", lastOmbText)
            xmsConnected -> onStatus(true, "MiFitness", lastXmsText)
            omb.isInstalled() -> onStatus(false, "Offline", lastOmbText)
            else -> onStatus(false, "Offline", lastXmsText)
        }
    }
}
