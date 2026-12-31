package com.marvis.bandtube

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.marvis.bandtube.interconnect.InterconnectBridge
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private lateinit var btnHaptic: Button
    private lateinit var bridge: InterconnectBridge
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val frameSeq = AtomicInteger(0)

    @Volatile private var streamActive = false
    @Volatile private var awaitingAck = false
    @Volatile private var beatSyncEnabled = false
    private var lastAckTimeout = 0L
    private var lastFrameLuma = 0
    private var lastSentFeedIds = ""
    private var pendingThumbs = mutableListOf<Pair<Int, String>>()
    @Volatile private var sendingThumb = false

    private val syncTicker = object : Runnable {
        override fun run() {
            if (bridge.isConnected()) {
                syncPlaybackState()
                if (streamActive) {
                    val now = System.currentTimeMillis()
                    if (!awaitingAck || now - lastAckTimeout > 2000L) {
                        captureAndStreamFrame()
                    }
                }
            }
            main.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_status)
        btnHaptic = findViewById(R.id.btn_haptic)
        webView = findViewById(R.id.webview)

        btnHaptic.setOnClickListener {
            beatSyncEnabled = !beatSyncEnabled
            btnHaptic.text = if (beatSyncEnabled) "Beat: ON" else "Beat: OFF"
        }

        findViewById<Button>(R.id.btn_reconnect).setOnClickListener {
            bridge.stop()
            bridge.start()
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                main.postDelayed({ syncFeedToBand(force = false) }, 1400L)
            }
        }
        webView.loadUrl("https://m.youtube.com")

        bridge = InterconnectBridge(
            context = this,
            onStatus = { connected, text ->
                tvStatus.text = text
                if (connected) {
                    main.postDelayed({ syncFeedToBand(force = true) }, 500L)
                }
            },
            onCommand = { cmd -> handleBandCommand(cmd) }
        )

        requestBtIfNeeded()
        bridge.start()
        main.postDelayed(syncTicker, 1200L)
    }

    private fun requestBtIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val perms = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
                .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), 101)
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        bridge.stop()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun handleBandCommand(raw: String) {
        val parts = raw.split("|", limit = 2)
        val cmd = parts[0]
        val arg = parts.getOrNull(1) ?: ""

        when (cmd) {
            "HELLO", "GET_FEED" -> {
                syncFeedToBand(force = true)
                syncPlaybackState()
            }
            "STREAM_ON" -> {
                streamActive = true
                awaitingAck = false
                captureAndStreamFrame()
            }
            "STREAM_OFF" -> {
                streamActive = false
            }
            "FA" -> {
                awaitingAck = false
                if (streamActive && bridge.isConnected()) {
                    main.postDelayed({ captureAndStreamFrame() }, 50L)
                }
            }
            "TA" -> {
                sendingThumb = false
                pumpNextThumbnail()
            }
            "OPEN" -> {
                if (arg.isNotEmpty()) {
                    streamActive = true
                    awaitingAck = false
                    webView.loadUrl("https://m.youtube.com/watch?v=$arg")
                    pushVideoThumbAsFirstFrame(arg)
                    main.postDelayed({
                        runJs("var v=document.querySelector('video');if(v&&v.paused){v.play().catch(function(){});}")
                        syncPlaybackState()
                    }, 1800L)
                }
            }
            "PLAY_PAUSE" -> runJs("var v=document.querySelector('video');if(v){v.paused?v.play():v.pause();}")
            "SEEK_BACK" -> runJs("var v=document.querySelector('video');if(v){v.currentTime=Math.max(0,v.currentTime-10);}")
            "SEEK_FWD" -> runJs("var v=document.querySelector('video');if(v){v.currentTime=Math.min(v.duration||9999,v.currentTime+10);}")
            "NEXT" -> runJs("var b=document.querySelector('.ytp-next-button,a[href*=\"/watch?v=\"]');if(b)b.click();")
            "VOL_UP" -> adjustVol(AudioManager.ADJUST_RAISE)
            "VOL_DOWN" -> adjustVol(AudioManager.ADJUST_LOWER)
        }
    }

    private fun adjustVol(dir: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun runJs(js: String) {
        webView.evaluateJavascript(js, null)
    }

    private fun syncPlaybackState() {
        val js = """
            (function(){
              var v = document.querySelector('video');
              var titleEl = document.querySelector('h2.slim-video-information-title, .slim-video-metadata-header h2, h1.ytm-video-title');
              var chEl = document.querySelector('.slim-owner-channel-name, ytm-channel-name');
              var m = location.href.match(/[?&]v=([^&]+)/);
              var title = titleEl ? titleEl.innerText.trim() : document.title.replace(' - YouTube','').trim();
              return JSON.stringify({
                t: 'now',
                id: m ? m[1] : '',
                title: title.slice(0, 52),
                ch: chEl ? chEl.innerText.trim().slice(0, 28) : 'YouTube',
                play: v ? !v.paused : false,
                cur: v ? Math.floor(v.currentTime || 0) : 0,
                dur: v && isFinite(v.duration) ? Math.floor(v.duration) : 0
              });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { res ->
            val unquoted = unquoteJs(res)
            if (unquoted != null && unquoted.startsWith("{")) {
                bridge.send(unquoted)
            }
        }
    }

    // Properly scrapes m.youtube.com video cards (real title, channel, duration — never just "8:27"!)
    private fun syncFeedToBand(force: Boolean) {
        val js = """
            (function(){
              var cards = document.querySelectorAll('ytm-rich-item-renderer, ytm-video-with-context-renderer, ytm-compact-video-renderer');
              var seen = {}, items = [];
              for (var i = 0; i < cards.length && items.length < 5; i++) {
                var c = cards[i];
                var a = c.querySelector('a[href*="/watch?v="]');
                if (!a) continue;
                var m = a.href.match(/[?&]v=([^&]+)/);
                if (!m || seen[m[1]]) continue;
                var h = c.querySelector('h3, h4, .media-item-headline, .compact-media-item-headline');
                var title = h ? h.innerText.trim() : '';
                if (title.length < 3 || /^\d+:\d+$/.test(title)) continue;
                var chEl = c.querySelector('.ytm-badge-and-byline-item-byline, .subhead');
                var durEl = c.querySelector('ytm-thumbnail-overlay-time-status-renderer, .time-status');
                seen[m[1]] = true;
                items.push({
                  id: m[1],
                  title: title.replace(/\s+/g,' ').slice(0, 48),
                  channel: chEl ? chEl.innerText.trim().split('\n')[0].slice(0, 26) : 'YouTube',
                  duration: durEl ? durEl.innerText.trim().slice(0, 8) : '',
                  demo: false
                });
              }
              return JSON.stringify({ t: 'feed', items: items });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { res ->
            val unquoted = unquoteJs(res) ?: return@evaluateJavascript
            if (!unquoted.startsWith("{")) return@evaluateJavascript
            try {
                val obj = JSONObject(unquoted)
                val arr = obj.optJSONArray("items") ?: return@evaluateJavascript
                if (arr.length() == 0) return@evaluateJavascript
                val ids = (0 until arr.length()).joinToString(",") { arr.getJSONObject(it).optString("id") }
                if (!force && ids == lastSentFeedIds) return@evaluateJavascript
                lastSentFeedIds = ids
                bridge.send(unquoted)

                // Queue real YouTube thumbnails for all 5 home cards!
                pendingThumbs.clear()
                for (i in 0 until arr.length()) {
                    val vid = arr.getJSONObject(i).optString("id")
                    if (vid.isNotEmpty()) pendingThumbs.add(i to vid)
                }
                sendingThumb = false
                pumpNextThumbnail()
            } catch (_: Exception) {}
        }
    }

    private fun pumpNextThumbnail() {
        if (sendingThumb || pendingThumbs.isEmpty() || streamActive) return
        val (idx, vid) = pendingThumbs.removeAt(0)
        sendingThumb = true
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 160, 90, 38)
            main.post {
                if (jpeg != null && bridge.isConnected()) {
                    sendThumbChunks(idx, jpeg)
                } else {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
            }
        }
    }

    private fun pushVideoThumbAsFirstFrame(vid: String) {
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 160, 90, 42)
            main.post {
                if (jpeg != null && bridge.isConnected()) {
                    sendFrameChunks(jpeg)
                }
            }
        }
    }

    private fun downloadThumbJpeg(vid: String, w: Int, h: Int, quality: Int): ByteArray? {
        return try {
            val conn = URL("https://i.ytimg.com/vi/$vid/mqdefault.jpg").openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.inputStream.use { inp ->
                val bmp = BitmapFactory.decodeStream(inp) ?: return null
                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                bmp.recycle()
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                scaled.recycle()
                baos.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun captureAndStreamFrame() {
        if (webView.width <= 0 || webView.height <= 0 || awaitingAck) return
        // Query exact <video> bounding box inside WebView so we capture ONLY the real YouTube video!
        val rectJs = "(function(){var v=document.querySelector('video');if(!v)return 'null';var r=v.getBoundingClientRect();return JSON.stringify({x:r.left,y:r.top,w:r.width,h:r.height,vw:window.innerWidth});})();"
        webView.evaluateJavascript(rectJs) { raw ->
            val unq = unquoteJs(raw)
            val loc = IntArray(2)
            webView.getLocationInWindow(loc)
            var rx = loc[0]
            var ry = loc[1]
            var rw = webView.width
            var rh = (rw * 9 / 16).coerceAtMost(webView.height)
            if (unq != null && unq.startsWith("{")) {
                try {
                    val o = JSONObject(unq)
                    val vw = o.optDouble("vw", 0.0)
                    val w = o.optDouble("w", 0.0)
                    val h = o.optDouble("h", 0.0)
                    if (vw > 0 && w > 40 && h > 40) {
                        val scale = webView.width / vw
                        rx = loc[0] + (o.optDouble("x", 0.0) * scale).toInt().coerceAtLeast(0)
                        ry = loc[1] + (o.optDouble("y", 0.0) * scale).toInt().coerceAtLeast(0)
                        rw = (w * scale).toInt().coerceIn(64, webView.width)
                        rh = (h * scale).toInt().coerceIn(64, webView.height)
                    }
                } catch (_: Exception) {}
            }
            val rect = Rect(rx, ry, rx + rw, ry + rh)
            val rawBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(window, rect, rawBmp, { code ->
                    if (code == PixelCopy.SUCCESS) {
                        val small = Bitmap.createScaledBitmap(rawBmp, 128, 72, true)
                        rawBmp.recycle()
                        if (beatSyncEnabled) {
                            val c = small.getPixel(64, 36)
                            val luma = (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)) / 3
                            if (kotlin.math.abs(luma - lastFrameLuma) > 48) bridge.send("HAPTIC")
                            lastFrameLuma = luma
                        }
                        val baos = ByteArrayOutputStream()
                        small.compress(Bitmap.CompressFormat.JPEG, 34, baos)
                        small.recycle()
                        sendFrameChunks(baos.toByteArray())
                    } else {
                        rawBmp.recycle()
                    }
                }, main)
            } catch (_: Exception) {
                rawBmp.recycle()
            }
        }
    }

    private fun sendThumbChunks(idx: Int, jpeg: ByteArray) {
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val chunkSize = 1150
        val total = (b64.length + chunkSize - 1) / chunkSize
        bridge.send("TS|$idx|$total")
        for (i in 0 until total) {
            val start = i * chunkSize
            val end = (start + chunkSize).coerceAtMost(b64.length)
            val chunk = b64.substring(start, end)
            main.postDelayed({ bridge.send("TD|$idx|$i|$chunk") }, (i + 1) * 32L)
        }
        main.postDelayed({ bridge.send("TE|$idx") }, (total + 2) * 32L)
    }

    private fun sendFrameChunks(jpeg: ByteArray) {
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val chunkSize = 1150
        val total = (b64.length + chunkSize - 1) / chunkSize
        val fid = frameSeq.incrementAndGet().toString()
        awaitingAck = true
        lastAckTimeout = System.currentTimeMillis()
        bridge.send("FS|$fid|$total")
        for (i in 0 until total) {
            val start = i * chunkSize
            val end = (start + chunkSize).coerceAtMost(b64.length)
            val chunk = b64.substring(start, end)
            main.postDelayed({ bridge.send("FD|$fid|$i|$chunk") }, (i + 1) * 28L)
        }
        main.postDelayed({ bridge.send("FE|$fid") }, (total + 2) * 28L)
    }

    private fun unquoteJs(raw: String?): String? {
        if (raw == null || raw == "null") return null
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return raw.substring(1, raw.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        return raw
    }
}
