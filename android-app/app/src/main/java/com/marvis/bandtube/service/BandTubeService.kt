package com.marvis.bandtube.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.marvis.bandtube.MainActivity
import com.marvis.bandtube.R
import com.marvis.bandtube.backend.FeedItem
import com.marvis.bandtube.backend.HeadlessPlayer
import com.marvis.bandtube.backend.ResolvedVideo
import com.marvis.bandtube.backend.YouTubeBackend
import com.marvis.bandtube.interconnect.DualInterconnectBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object BandTubeState {
    @Volatile var statusText: String = "v4.0 | Starting headless server..."
    @Volatile var transport: String = "Offline"
    @Volatile var connected: Boolean = false
    @Volatile var muted: Boolean = true

    private val logs = ArrayDeque<String>()
    private val listeners = LinkedHashSet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > 80) logs.removeFirst()
        }
        notifyAllListeners()
    }

    fun snapshotLogs(): String = synchronized(logs) { logs.joinToString("\n") }

    fun updateStatus(conn: Boolean, tr: String, text: String) {
        connected = conn
        transport = tr
        statusText = text
        notifyAllListeners()
    }

    fun addListener(fn: () -> Unit) {
        synchronized(listeners) { listeners.add(fn) }
    }

    fun removeListener(fn: () -> Unit) {
        synchronized(listeners) { listeners.remove(fn) }
    }

    private fun notifyAllListeners() {
        main.post {
            val copy = synchronized(listeners) { listeners.toList() }
            copy.forEach { it() }
        }
    }
}

class BandTubeService : Service() {

    companion object {
        const val ACTION_START = "com.marvis.bandtube.START"
        const val ACTION_RECONNECT = "com.marvis.bandtube.RECONNECT"
        const val ACTION_TOGGLE_MUTE = "com.marvis.bandtube.TOGGLE_MUTE"
        const val ACTION_OPEN_BAND = "com.marvis.bandtube.OPEN_BAND"
        private const val CH_ID = "bandtube_headless"
        private const val NOTIF_ID = 4001
        private const val WINDOW = 2
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private val frameSeq = AtomicInteger(0)

    private lateinit var bridge: DualInterconnectBridge
    private lateinit var player: HeadlessPlayer

    @Volatile private var streamActive = false
    @Volatile private var streamMode = "video"
    @Volatile private var fullscreen = false
    @Volatile private var pipeFull = false
    private val inFlight = LinkedHashMap<String, Long>()
    private var lastJpeg: ByteArray? = null

    private var statAcks = 0
    private var statBytes = 0
    private var statRtt = 0L
    private var statLost = 0
    private var statSince = System.currentTimeMillis()

    private var currentVideo: ResolvedVideo? = null
    private var homeFeed: List<FeedItem> = emptyList()
    private var shortsQueue: List<FeedItem> = emptyList()
    private var shortsIndex = 0
    private var lastNowJson = ""
    private var lastShortJson = ""

    private val pendingThumbs = mutableListOf<Pair<Int, String>>()
    @Volatile private var sendingThumb = false
    private var thumbStartedAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (bridge.isConnected()) {
                val now = System.currentTimeMillis()
                if (sendingThumb && now - thumbStartedAt > 3500L) {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
                if (streamActive) {
                    expireFrames()
                    syncPlaybackState()
                    showStats()
                }
            }
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startAsForeground("BandTube v4.0 headless server active")

        player = HeadlessPlayer(
            context = this,
            canSendFrame = { streamActive && !pipeFull && bridge.isConnected() },
            onJpegFrame = { jpeg -> main.post { if (streamActive) sendFrame(jpeg) } },
            onLog = { msg -> BandTubeState.log(msg) }
        )
        player.init()

        bridge = DualInterconnectBridge(
            context = this,
            onStatus = { connected, tr, text ->
                BandTubeState.updateStatus(connected, tr, "v4.0 [$tr] | $text")
                BandTubeState.log("Transport [$tr]: $text")
                updateNotification("[$tr] $text")
                if (connected && homeFeed.isEmpty()) {
                    loadHomeFeed(force = true)
                }
            },
            onCommand = { cmd -> handleBandCommand(cmd) }
        )
        bridge.start()
        main.postDelayed(ticker, 1000L)
        BandTubeState.log("Headless service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT -> {
                BandTubeState.log("Reconnecting transports...")
                bridge.stop()
                bridge.start()
            }
            ACTION_TOGGLE_MUTE -> {
                val next = !BandTubeState.muted
                BandTubeState.muted = next
                player.setMutedState(next)
                BandTubeState.log(if (next) "Audio muted (phone apps uninterrupted)" else "Audio ON (earbuds/speaker)")
            }
            ACTION_OPEN_BAND -> {
                val ok = bridge.openBandApp()
                BandTubeState.log(if (ok) "Sent launch command to band" else "OpenMemeBand not bound yet")
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        streamActive = false
        player.release()
        bridge.stop()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun handleBandCommand(raw: String) {
        val o = if (raw.startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
        val cmd = o?.optString("c") ?: raw.substringBefore('|')
        val arg = o?.optString("a") ?: raw.substringAfter('|', "")

        if (cmd != "FA" && cmd != "TA") {
            BandTubeState.log("Band -> $cmd ${if (arg.isNotEmpty()) arg.take(24) else ""}")
        }

        when (cmd) {
            "HELLO", "GET_FEED" -> {
                streamActive = false
                player.streaming = false
                streamMode = "video"
                loadHomeFeed(force = true)
            }
            "MORE_FEED" -> {
                streamActive = false
                player.streaming = false
                loadSearchFeed("popular videos 2026")
            }
            "FILTER" -> {
                streamActive = false
                player.streaming = false
                if (arg.isEmpty() || arg == "All") loadHomeFeed(force = true) else loadSearchFeed(arg)
            }
            "OPEN" -> {
                if (arg.isNotEmpty()) {
                    openVideoById(arg, isShort = false)
                }
            }
            "OPEN_SHORTS" -> {
                openShortsFeed()
            }
            "SHORTS_NEXT" -> {
                if (shortsQueue.isNotEmpty()) {
                    shortsIndex = (shortsIndex + 1) % shortsQueue.size
                    openVideoById(shortsQueue[shortsIndex].id, isShort = true)
                } else {
                    openShortsFeed()
                }
            }
            "SHORTS_PREV" -> {
                if (shortsQueue.isNotEmpty()) {
                    shortsIndex = if (shortsIndex - 1 < 0) shortsQueue.size - 1 else shortsIndex - 1
                    openVideoById(shortsQueue[shortsIndex].id, isShort = true)
                }
            }
            "STREAM_ON" -> {
                streamActive = true
                player.streaming = true
                resetFramePipeline()
            }
            "STREAM_OFF", "STOP_STREAM" -> {
                streamActive = false
                player.streaming = false
                player.pause()
                bridge.clearPendingFrames()
                pumpNextThumbnail()
            }
            "FA" -> {
                inFlight[arg]?.let { statRtt += System.currentTimeMillis() - it; statAcks++ }
                if (inFlight.containsKey(arg)) {
                    val it = inFlight.keys.iterator()
                    while (it.hasNext()) {
                        val k = it.next()
                        it.remove()
                        if (k == arg) break
                    }
                }
                expireFrames()
            }
            "TA" -> {
                sendingThumb = false
                pumpNextThumbnail()
            }
            "FS", "FULLSCREEN" -> {
                fullscreen = arg == "1"
                updatePlayerMode()
                lastJpeg = null
            }
            "ROTATE_FS" -> {
                player.fsRotate270 = !player.fsRotate270
                lastJpeg = null
                BandTubeState.log("Fullscreen rotation: ${if (player.fsRotate270) "270°" else "90°"}")
            }
            "PLAY_PAUSE" -> {
                player.togglePlayPause()
            }
            "SEEK" -> player.seekBySeconds(arg.toIntOrNull() ?: 0)
            "SEEK_BACK" -> player.seekBySeconds(-10)
            "SEEK_FWD" -> player.seekBySeconds(10)
            "GET_DETAILS" -> pushCurrentDetails()
            "VOL_UP" -> adjustVol(AudioManager.ADJUST_RAISE)
            "VOL_DOWN" -> adjustVol(AudioManager.ADJUST_LOWER)
        }
    }

    private fun updatePlayerMode() {
        player.mode = when {
            streamMode == "shorts" -> HeadlessPlayer.FrameMode.SHORTS
            fullscreen -> HeadlessPlayer.FrameMode.FULLSCREEN
            else -> HeadlessPlayer.FrameMode.PORTRAIT
        }
    }

    private fun resetFramePipeline() {
        inFlight.clear()
        lastJpeg = null
        pipeFull = false
        sendingThumb = false
        bridge.clearPendingFrames()
    }

    private fun loadHomeFeed(force: Boolean) {
        io.execute {
            val items = YouTubeBackend.fetchHomeFeed(8)
            if (items.isNotEmpty()) {
                homeFeed = items
                main.post { sendFeedToBand(items) }
                BandTubeState.log("Loaded ${items.size} home videos")
            } else if (force) {
                BandTubeState.log("Home feed empty (check internet)")
            }
        }
    }

    private fun loadSearchFeed(query: String) {
        io.execute {
            val items = YouTubeBackend.searchVideos(query, 8)
            if (items.isNotEmpty()) {
                homeFeed = items
                main.post { sendFeedToBand(items) }
                BandTubeState.log("Search '$query': ${items.size} videos")
            }
        }
    }

    private fun openShortsFeed() {
        streamMode = "shorts"
        updatePlayerMode()
        io.execute {
            if (shortsQueue.isEmpty()) {
                shortsQueue = YouTubeBackend.fetchShortsFeed(12)
                shortsIndex = 0
                BandTubeState.log("Loaded ${shortsQueue.size} Shorts")
            }
            val first = shortsQueue.getOrNull(shortsIndex)
            if (first != null) {
                main.post { openVideoById(first.id, isShort = true) }
            }
        }
    }

    private fun openVideoById(videoId: String, isShort: Boolean) {
        streamMode = if (isShort) "shorts" else "video"
        streamActive = true
        player.streaming = true
        updatePlayerMode()
        resetFramePipeline()
        lastNowJson = ""
        lastShortJson = ""

        pushVideoThumbAsFirstFrame(videoId, isShort)
        BandTubeState.log("Resolving $videoId (${if (isShort) "Short" else "Video"})...")

        io.execute {
            runCatching {
                val resolved = YouTubeBackend.resolveVideo(videoId)
                currentVideo = resolved
                main.post {
                    if (isShort) {
                        val sJson = JSONObject().apply {
                            put("t", "short")
                            put("title", resolved.title)
                            put("ch", resolved.channel)
                            put("likes", resolved.likes)
                            put("liked", false)
                            put("subbed", false)
                            put("play", true)
                        }.toString()
                        lastShortJson = sJson
                        bridge.send(sJson, isFrameChunk = false)
                    } else {
                        val nJson = JSONObject().apply {
                            put("t", "now")
                            put("id", resolved.id)
                            put("title", resolved.title)
                            put("ch", resolved.channel)
                            put("play", true)
                            put("cur", 0)
                            put("dur", resolved.durationSec)
                        }.toString()
                        lastNowJson = nJson
                        bridge.send(nJson, isFrameChunk = false)
                        if (resolved.related.isNotEmpty()) {
                            sendFeedToBand(resolved.related, sendThumbs = false)
                        }
                    }
                    player.playStream(resolved.videoUrl, resolved.audioUrl, loop = isShort)
                    BandTubeState.log("Playing: ${resolved.title}")
                }
            }.onFailure { err ->
                BandTubeState.log("Resolve failed ($videoId): ${err.message}")
            }
        }
    }

    private fun pushCurrentDetails() {
        val v = currentVideo ?: return
        io.execute {
            val comments = YouTubeBackend.fetchComments(v.id, 4)
            val json = JSONObject().apply {
                put("t", "details")
                put("desc", v.description)
                put("views", v.views)
                put("likes", v.likes)
                put("comments", JSONArray(comments))
            }.toString()
            main.post { bridge.send(json, isFrameChunk = false) }
        }
    }

    private fun sendFeedToBand(items: List<FeedItem>, sendThumbs: Boolean = true) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("title", it.title)
                put("channel", it.channel)
                put("duration", it.duration)
                put("demo", false)
            })
        }
        val payload = JSONObject().apply {
            put("t", "feed")
            put("items", arr)
        }.toString()
        bridge.send(payload, isFrameChunk = false)

        if (sendThumbs) {
            pendingThumbs.clear()
            items.forEachIndexed { i, item -> pendingThumbs.add(i to item.id) }
            sendingThumb = false
            pumpNextThumbnail()
        }
    }

    private fun pumpNextThumbnail() {
        if (sendingThumb || pendingThumbs.isEmpty() || streamActive) return
        val (idx, vid) = pendingThumbs.removeAt(0)
        sendingThumb = true
        thumbStartedAt = System.currentTimeMillis()
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 196, 110, 32)
            main.post {
                if (jpeg != null && bridge.isConnected() && !streamActive) {
                    bridge.send("T|$idx|" + Base64.encodeToString(stripApp(jpeg), Base64.NO_WRAP), isFrameChunk = true)
                } else {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
            }
        }
    }

    private fun pushVideoThumbAsFirstFrame(vid: String, isShort: Boolean) {
        val w = 212
        val h = if (isShort) 376 else 120
        io.execute {
            val jpeg = downloadThumbJpeg(vid, w, h, 30)
            main.post {
                if (jpeg != null && bridge.isConnected() && streamActive) {
                    sendFrame(jpeg)
                }
            }
        }
    }

    private fun downloadThumbJpeg(vid: String, w: Int, h: Int, quality: Int): ByteArray? {
        return runCatching {
            val conn = URL("https://i.ytimg.com/vi/$vid/mqdefault.jpg").openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.inputStream.use { inp ->
                val bmp = BitmapFactory.decodeStream(inp) ?: return null
                val scale = maxOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                val cw = (w / scale).toInt().coerceIn(1, bmp.width)
                val ch = (h / scale).toInt().coerceIn(1, bmp.height)
                val crop = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch)
                val scaled = Bitmap.createScaledBitmap(crop, w, h, true)
                if (crop !== bmp && crop !== scaled) crop.recycle()
                bmp.recycle()
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                scaled.recycle()
                baos.toByteArray()
            }
        }.getOrNull()
    }

    private fun syncPlaybackState() {
        val v = currentVideo ?: return
        player.getPositionSnapshot { playing, curSec, durSec ->
            if (streamMode == "shorts") return@getPositionSnapshot
            val json = JSONObject().apply {
                put("t", "now")
                put("id", v.id)
                put("title", v.title)
                put("ch", v.channel)
                put("play", playing)
                put("cur", curSec)
                put("dur", if (durSec > 0) durSec else v.durationSec)
            }.toString()
            if (json != lastNowJson) {
                lastNowJson = json
                bridge.send(json, isFrameChunk = false)
            }
        }
    }

    private fun expireFrames() {
        val now = System.currentTimeMillis()
        val before = inFlight.size
        inFlight.values.removeAll { now - it > 1600L }
        if (inFlight.size < before) {
            statLost += before - inFlight.size
            lastJpeg = null
        }
        pipeFull = inFlight.size >= WINDOW
    }

    private fun sendFrame(jpeg: ByteArray) {
        expireFrames()
        if (pipeFull) return
        val small = stripApp(jpeg)
        if (small.contentEquals(lastJpeg)) return
        val fid = frameSeq.incrementAndGet().toString()
        val msg = "V|$fid|" + Base64.encodeToString(small, Base64.NO_WRAP)
        if (bridge.send(msg, isFrameChunk = true)) {
            inFlight[fid] = System.currentTimeMillis()
            lastJpeg = small
            statBytes += msg.length
            pipeFull = inFlight.size >= WINDOW
        }
    }

    private fun stripApp(j: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(j.size)
        out.write(j, 0, 2)
        var i = 2
        while (i + 4 <= j.size && j[i] == 0xFF.toByte()) {
            val m = j[i + 1].toInt() and 0xFF
            if (m == 0xDA) break
            val len = ((j[i + 2].toInt() and 0xFF) shl 8) or (j[i + 3].toInt() and 0xFF)
            if (i + 2 + len > j.size) break
            if (m !in 0xE1..0xEF) out.write(j, i, len + 2)
            i += len + 2
        }
        out.write(j, i, j.size - i)
        return out.toByteArray()
    }

    private fun showStats() {
        val now = System.currentTimeMillis()
        val secs = (now - statSince) / 1000.0
        if (secs < 2.0) return
        val ack = if (statAcks > 0) statRtt / statAcks else 0L
        val line = String.format(
            Locale.US,
            "v4.0 [%s] | %.1f fps | %.1f KB/s | ack %d ms | lost %d",
            bridge.activeTransport(),
            statAcks / secs,
            statBytes / 1024.0 / secs,
            ack,
            statLost
        )
        BandTubeState.updateStatus(bridge.isConnected(), bridge.activeTransport(), line)
        statAcks = 0
        statBytes = 0
        statRtt = 0L
        statSince = now
    }

    private fun adjustVol(dir: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CH_ID, "BandTube Headless Server", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("BandTube v4.0")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun startAsForeground(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
