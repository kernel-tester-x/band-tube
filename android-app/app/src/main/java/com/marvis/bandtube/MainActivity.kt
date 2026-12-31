package com.marvis.bandtube

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private lateinit var btnHaptic: Button
    private lateinit var bridge: InterconnectBridge
    private val main = Handler(Looper.getMainLooper())
    private val frameSeq = AtomicInteger(0)

    @Volatile private var streamActive = false
    @Volatile private var awaitingAck = false
    @Volatile private var beatSyncEnabled = false
    private var lastAckTimeout = 0L
    private var lastFrameLuma = 0

    // State sync + watchdog ticker (real frame rate is ACK-driven for max BLE FPS!)
    private val syncTicker = object : Runnable {
        override fun run() {
            if (bridge.isConnected()) {
                syncPlaybackState()
                if (streamActive) {
                    val now = System.currentTimeMillis()
                    if (!awaitingAck || now - lastAckTimeout > 1800L) {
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
                main.postDelayed({ syncFeedToBand() }, 1200L)
            }
        }
        webView.loadUrl("https://m.youtube.com")

        bridge = InterconnectBridge(
            context = this,
            onStatus = { connected, text ->
                tvStatus.text = text
                if (connected) {
                    main.postDelayed({ syncFeedToBand() }, 500L)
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
        super.onDestroy()
    }

    private fun handleBandCommand(raw: String) {
        val parts = raw.split("|", limit = 2)
        val cmd = parts[0]
        val arg = parts.getOrNull(1) ?: ""

        when (cmd) {
            "HELLO", "GET_FEED" -> {
                syncFeedToBand()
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
                // ACK-driven pipelining: fire next frame immediately for maximum BLE FPS!
                awaitingAck = false
                if (streamActive && bridge.isConnected()) {
                    main.postDelayed({ captureAndStreamFrame() }, 40L)
                }
            }
            "OPEN" -> {
                if (arg.isNotEmpty()) {
                    webView.loadUrl("https://m.youtube.com/watch?v=$arg")
                    streamActive = true
                    awaitingAck = false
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
              var titleEl = document.querySelector('h2.slim-video-information-title, .slim-video-metadata-header h2, title');
              var chEl = document.querySelector('.slim-owner-channel-name, ytm-channel-name');
              var m = location.href.match(/[?&]v=([^&]+)/);
              return JSON.stringify({
                t: 'now',
                id: m ? m[1] : '',
                title: (titleEl ? titleEl.innerText : document.title).replace(' - YouTube','').slice(0, 48),
                ch: chEl ? chEl.innerText.slice(0, 28) : 'YouTube',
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

    private fun syncFeedToBand() {
        val js = """
            (function(){
              var links = document.querySelectorAll('a[href*="/watch?v="]');
              var seen = {}, items = [];
              for (var i = 0; i < links.length && items.length < 6; i++) {
                var a = links[i];
                var m = a.href.match(/[?&]v=([^&]+)/);
                if (!m || seen[m[1]]) continue;
                var txt = (a.innerText || a.getAttribute('aria-label') || '').trim();
                if (txt.length < 4) continue;
                seen[m[1]] = true;
                items.push({ id: m[1], title: txt.replace(/\\s+/g,' ').slice(0, 44), channel: 'YouTube', duration: 'YT', demo: false });
              }
              return JSON.stringify({ t: 'feed', items: items });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { res ->
            val unquoted = unquoteJs(res)
            if (unquoted != null && unquoted.startsWith("{")) {
                bridge.send(unquoted)
            }
        }
    }

    private fun captureAndStreamFrame() {
        if (webView.width <= 0 || webView.height <= 0 || awaitingAck) return
        val loc = IntArray(2)
        webView.getLocationInWindow(loc)
        val w = webView.width
        val h = (w * 9 / 16).coerceAtMost(webView.height)
        val rect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
        val rawBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(window, rect, rawBmp, { code ->
                if (code == PixelCopy.SUCCESS) {
                    // Ultra-fast 128x72 Q32 (~1.4-2.0 KB) for maximum BLE Interconnect FPS
                    val small = Bitmap.createScaledBitmap(rawBmp, 128, 72, true)
                    rawBmp.recycle()

                    if (beatSyncEnabled) {
                        val center = small.getPixel(64, 36)
                        val luma = (((center shr 16) and 0xff) + ((center shr 8) and 0xff) + (center and 0xff)) / 3
                        if (kotlin.math.abs(luma - lastFrameLuma) > 48) {
                            bridge.send("HAPTIC")
                        }
                        lastFrameLuma = luma
                    }

                    val baos = ByteArrayOutputStream()
                    small.compress(Bitmap.CompressFormat.JPEG, 32, baos)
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
