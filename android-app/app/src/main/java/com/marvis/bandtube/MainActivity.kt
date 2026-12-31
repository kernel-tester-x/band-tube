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
import android.view.WindowManager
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
    @Volatile private var streamMode = "video" // "video" (16:9) or "shorts" (9:16)
    @Volatile private var mutedPlayback = true // Default muted for instant reliable autoplay on Band 10
    @Volatile private var fullscreen = false
    @Volatile private var canvasTainted = false
    private val inFlight = LinkedHashMap<String, Long>() // fid -> sentAt; main thread only
    @Volatile private var pipeFull = false
    private var lastJpeg: ByteArray? = null
    private var statAcks = 0
    private var statBytes = 0
    private var statRtt = 0L
    private var statLost = 0
    private var statSince = System.currentTimeMillis()
    private var lastSentFeedIds = ""
    private var lastNowJson = ""
    private var lastShortJson = ""
    private var pendingThumbs = mutableListOf<Pair<Int, String>>()
    @Volatile private var sendingThumb = false
    private var thumbStartedAt = 0L

    private val syncTicker = object : Runnable {
        override fun run() {
            if (bridge.isConnected()) {
                val now = System.currentTimeMillis()
                if (sendingThumb && now - thumbStartedAt > 3500L) {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
                if (streamActive) {
                    ensureVideoPlaying()
                    if (streamMode == "shorts") {
                        syncShortsState()
                    } else {
                        syncPlaybackState()
                    }
                    expireFrames()
                    showStats()
                    if (canvasTainted) {
                        capturePixelCopyFallback()
                    } else {
                        runJs(CAPTURE_JS)
                    }
                }
            }
            main.postDelayed(this, 1100L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_status)
        btnHaptic = findViewById(R.id.btn_haptic)
        webView = findViewById(R.id.webview)

        tvStatus.setOnClickListener {
            canvasTainted = !canvasTainted
            lastJpeg = null
            tvStatus.text = if (canvasTainted) "v3.4 capture: PixelCopy" else "v3.4 capture: canvas"
            if (streamActive) { if (canvasTainted) capturePixelCopyFallback() else runJs(CAPTURE_JS) }
        }
        btnHaptic.text = "Muted"
        btnHaptic.setOnClickListener {
            mutedPlayback = !mutedPlayback
            btnHaptic.text = if (mutedPlayback) "Muted" else "Sound"
            val m = if (mutedPlayback) "true" else "false"
            runJs("document.querySelectorAll('video').forEach(function(v){v.muted=$m;});")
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
        webView.addJavascriptInterface(FrameSink(), "BT")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val u = url ?: ""
                if (u.contains("/watch") || u.contains("/shorts")) {
                    main.postDelayed({ ensureVideoPlaying() }, 700L)
                    main.postDelayed({ ensureVideoPlaying() }, 1800L)
                } else {
                    main.postDelayed({ syncFeedToBand(force = false) }, 1400L)
                }
            }
        }
        webView.loadUrl("https://m.youtube.com")

        bridge = InterconnectBridge(
            context = this,
            onStatus = { connected, text ->
                tvStatus.text = "v3.4 | $text"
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
        val o = if (raw.startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
        val cmd = o?.optString("c") ?: raw.substringBefore('|')
        val arg = o?.optString("a") ?: raw.substringAfter('|', "")

        if (cmd != "FA" && cmd != "TA") tvStatus.text = "v3.4 | rx: $cmd"
        when (cmd) {
            "HELLO", "GET_FEED" -> {
                streamActive = false
                streamMode = "video"
                val curUrl = webView.url ?: ""
                if (curUrl.contains("/watch") || curUrl.contains("/shorts")) {
                    webView.loadUrl("https://m.youtube.com")
                    main.postDelayed({ syncFeedToBand(force = true) }, 1800L)
                } else {
                    syncFeedToBand(force = true)
                }
            }
            "MORE_FEED" -> {
                streamActive = false
                runJs("window.scrollBy(0, 1200);")
                main.postDelayed({ syncFeedToBand(force = true) }, 1200L)
            }
            "FILTER" -> {
                streamActive = false
                if (arg.isEmpty() || arg == "All") {
                    webView.loadUrl("https://m.youtube.com")
                } else {
                    val safe = arg.replace("'", "")
                    runJs("""
                        (function(){
                          var chips = document.querySelectorAll('ytm-chip-cloud-chip-renderer, button, a');
                          for (var i=0;i<chips.length;i++){
                            var t=(chips[i].innerText||'').trim();
                            if (t.toLowerCase()==='${safe.lowercase()}') { chips[i].click(); return; }
                          }
                          location.href='https://m.youtube.com/results?search_query='+encodeURIComponent('$safe');
                        })();
                    """.trimIndent())
                }
                main.postDelayed({ syncFeedToBand(force = true) }, 1800L)
            }
            "STREAM_ON" -> {
                streamActive = true
                inFlight.clear()
                lastJpeg = null
                pipeFull = false
                sendingThumb = false
                if (canvasTainted) capturePixelCopyFallback() else runJs(CAPTURE_JS)
            }
            "STREAM_OFF", "STOP_STREAM" -> {
                streamActive = false
                bridge.clearPendingFrames()
                pumpNextThumbnail()
            }
            "FA" -> {
                inFlight[arg]?.let { statRtt += System.currentTimeMillis() - it; statAcks++ }
                if (inFlight.containsKey(arg)) {
                    val it = inFlight.keys.iterator()
                    while (it.hasNext()) { val k = it.next(); it.remove(); if (k == arg) break }
                }
                expireFrames()
                if (canvasTainted && streamActive && !pipeFull) {
                    main.postDelayed({ capturePixelCopyFallback() }, 20L)
                }
            }
            "FS", "FULLSCREEN" -> fullscreen = arg == "1"
            "TA" -> {
                sendingThumb = false
                pumpNextThumbnail()
            }
            "OPEN" -> {
                if (arg.isNotEmpty()) {
                    streamMode = "video"
                    streamActive = true
                    inFlight.clear()
                lastJpeg = null
                    pipeFull = false
                    sendingThumb = false
                    bridge.clearPendingFrames()
                    lastNowJson = ""
                    webView.loadUrl("https://m.youtube.com/watch?v=$arg")
                    pushVideoThumbAsFirstFrame(arg)
                    main.postDelayed({ ensureVideoPlaying(); syncPlaybackState(); scrapeWatchDetails() }, 1500L)
                    main.postDelayed({ ensureVideoPlaying(); syncPlaybackState(); scrapeWatchDetails() }, 3000L)
                }
            }
            "GET_DETAILS" -> scrapeWatchDetails()
            "LIKE" -> {
                runJs("(function(){var b=document.querySelector('like-button-view-model button,[aria-label*=\"like this video\" i]');if(b)b.click();})();")
            }
            "DISLIKE", "SHORTS_DISLIKE" -> {
                runJs("(function(){var b=document.querySelector('dislike-button-view-model button,[aria-label*=\"Dislike\" i]');if(b)b.click();})();")
            }
            "SUB" -> {
                runJs("(function(){var b=document.querySelector('ytm-subscribe-button-renderer button,[aria-label*=\"Subscribe\" i]');if(b)b.click();})();")
            }
            "OPEN_SHORTS" -> {
                streamMode = "shorts"
                streamActive = true
                inFlight.clear()
                lastJpeg = null
                pipeFull = false
                sendingThumb = false
                bridge.clearPendingFrames()
                lastShortJson = ""
                webView.loadUrl("https://m.youtube.com/shorts")
                main.postDelayed({ ensureVideoPlaying(); syncShortsState(); if (canvasTainted) capturePixelCopyFallback() else runJs(CAPTURE_JS) }, 1600L)
                main.postDelayed({ ensureVideoPlaying(); syncShortsState() }, 3000L)
            }
            "SHORTS_NEXT" -> {
                streamMode = "shorts"
                streamActive = true
                inFlight.clear()
                lastJpeg = null
                pipeFull = false
                bridge.clearPendingFrames()
                lastShortJson = ""
                runJs("""
                    (function(){
                      var btn = document.querySelector('[aria-label*="Next video" i], [aria-label*="Next" i], .navigation-button-down button');
                      if (btn) { btn.click(); return; }
                      var sc = document.querySelector('ytm-shorts, #shorts-container, .reel-video-in-sequence-new') || document.scrollingElement;
                      if (sc) sc.scrollBy({ top: window.innerHeight, behavior: 'smooth' });
                      window.scrollBy(0, window.innerHeight);
                      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', keyCode: 40, bubbles: true }));
                    })();
                """.trimIndent())
                main.postDelayed({ ensureVideoPlaying(); syncShortsState(); if (canvasTainted) capturePixelCopyFallback() else runJs(CAPTURE_JS) }, 700L)
            }
            "SHORTS_PREV" -> {
                streamMode = "shorts"
                streamActive = true
                inFlight.clear()
                lastJpeg = null
                pipeFull = false
                bridge.clearPendingFrames()
                lastShortJson = ""
                runJs("""
                    (function(){
                      var btn = document.querySelector('[aria-label*="Previous video" i], [aria-label*="Previous" i], .navigation-button-up button');
                      if (btn) { btn.click(); return; }
                      var sc = document.querySelector('ytm-shorts, #shorts-container, .reel-video-in-sequence-new') || document.scrollingElement;
                      if (sc) sc.scrollBy({ top: -window.innerHeight, behavior: 'smooth' });
                      window.scrollBy(0, -window.innerHeight);
                      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', keyCode: 38, bubbles: true }));
                    })();
                """.trimIndent())
                main.postDelayed({ ensureVideoPlaying(); syncShortsState(); if (canvasTainted) capturePixelCopyFallback() else runJs(CAPTURE_JS) }, 700L)
            }
            "SHORTS_LIKE" -> {
                runJs("""
                    (function(){
                      var b = document.querySelector('like-button-view-model button, [aria-label*="like this video" i], [aria-label*="Like" i]');
                      if (b) b.click();
                    })();
                """.trimIndent())
                main.postDelayed({ syncShortsState() }, 450L)
            }
            "SHORTS_SUB" -> {
                runJs("""
                    (function(){
                      var b = document.querySelector('ytm-subscribe-button-renderer button, [aria-label*="Subscribe" i]');
                      if (b) b.click();
                    })();
                """.trimIndent())
                main.postDelayed({ syncShortsState() }, 450L)
            }
            "PLAY_PAUSE" -> runJs("""
                (function(){
                  var vs = document.querySelectorAll('video');
                  var best = null, bestVis = -1;
                  for (var i=0;i<vs.length;i++){
                    var r = vs[i].getBoundingClientRect();
                    var vis = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
                    if (vis > bestVis) { bestVis = vis; best = vs[i]; }
                  }
                  if (best) { if (best.paused) best.play().catch(function(){}); else best.pause(); }
                })();
            """.trimIndent())
            "SEEK" -> { val d = arg.toIntOrNull() ?: 0; runJs("var v=document.querySelector('video');if(v){v.currentTime=Math.max(0,Math.min(v.duration||9999,v.currentTime+($d)));}") }
            "SEEK_BACK" -> runJs("var v=document.querySelector('video');if(v){v.currentTime=Math.max(0,v.currentTime-10);}")
            "SEEK_FWD" -> runJs("var v=document.querySelector('video');if(v){v.currentTime=Math.min(v.duration||9999,v.currentTime+10);}")
            "NEXT" -> {
                bridge.clearPendingFrames()
                runJs("var b=document.querySelector('.ytp-next-button, a.compact-media-item-image[href*=\"/watch?v=\"], a[href*=\"/watch?v=\"]');if(b)b.click();")
                main.postDelayed({ ensureVideoPlaying(); syncPlaybackState() }, 1500L)
            }
            "VOL_UP" -> adjustVol(AudioManager.ADJUST_RAISE)
            "VOL_DOWN" -> adjustVol(AudioManager.ADJUST_LOWER)
        }
    }

    private fun ensureVideoPlaying() {
        val mutedFlag = if (mutedPlayback) "true" else "false"
        runJs("""
            (function(){
              var vs = document.querySelectorAll('video');
              var best = null, bestVis = -1;
              for (var i=0;i<vs.length;i++){
                var r = vs[i].getBoundingClientRect();
                var vis = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
                if (vis > bestVis && r.width > 40) { bestVis = vis; best = vs[i]; }
              }
              if (best) {
                best.muted = $mutedFlag;
                best.playsInline = true;
                if (best.paused && best.readyState >= 1) {
                  best.play().catch(function(){ best.muted = true; best.play().catch(function(){}); });
                }
              }
              var skip = document.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button');
              if (skip) skip.click();
            })();
        """.trimIndent())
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
              if (!m && !v) return 'null';
              return JSON.stringify({
                t: 'now',
                id: m ? m[1] : '',
                title: (title || 'YouTube Video').slice(0, 52),
                ch: chEl ? chEl.innerText.trim().slice(0, 28) : 'YouTube',
                play: v ? !v.paused : false,
                cur: v ? Math.floor(v.currentTime || 0) : 0,
                dur: v && isFinite(v.duration) ? Math.floor(v.duration) : 0
              });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { res ->
            val unquoted = unquoteJs(res)
            if (unquoted != null && unquoted.startsWith("{") && unquoted != lastNowJson) {
                lastNowJson = unquoted
                bridge.send(unquoted, isFrameChunk = false)
            }
        }
    }

    private fun syncShortsState() {
        val js = """
            (function(){
              var vs = document.querySelectorAll('video');
              var best = null, bestVis = -1;
              for (var i=0;i<vs.length;i++){
                var r = vs[i].getBoundingClientRect();
                var vis = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
                if (vis > bestVis && r.width > 40) { bestVis = vis; best = vs[i]; }
              }
              var root = best ? (best.closest('ytm-reel-video-renderer, reel-video-in-sequence-new, ytm-shorts-player-controls') || document) : document;
              var titleEl = root.querySelector('h2, .reel-player-header-title, yt-shorts-video-title-view-model, .ytShortsVideoTitleViewModelShortsVideoTitle');
              var chEl = root.querySelector('.ytReelChannelBarViewModelChannelName, a[href*="/@"], ytm-channel-name');
              var likeBtn = root.querySelector('like-button-view-model button, [aria-label*="like" i]');
              var likeTxt = root.querySelector('like-button-view-model .yt-spec-button-shape-with-label__label, like-button-view-model span');
              var subBtn = root.querySelector('ytm-subscribe-button-renderer button, [aria-label*="Subscribe" i]');
              var title = titleEl ? titleEl.innerText.trim() : document.title.replace(' - YouTube','').trim();
              var ch = chEl ? chEl.innerText.trim().split('\n')[0] : '@Shorts';
              var likes = likeTxt ? likeTxt.innerText.trim().slice(0, 10) : 'Like';
              var liked = likeBtn ? (likeBtn.getAttribute('aria-pressed') === 'true') : false;
              var subbed = subBtn ? /subscribed/i.test(subBtn.innerText || subBtn.getAttribute('aria-label') || '') : false;
              return JSON.stringify({
                t: 'short',
                title: (title || 'YouTube Shorts').replace(/\s+/g,' ').slice(0, 48),
                ch: ch.slice(0, 24),
                likes: likes || 'Like',
                liked: liked,
                subbed: subbed,
                play: best ? !best.paused : true
              });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { res ->
            val unquoted = unquoteJs(res)
            if (unquoted != null && unquoted.startsWith("{") && unquoted != lastShortJson) {
                lastShortJson = unquoted
                bridge.send(unquoted, isFrameChunk = false)
            }
        }
    }

    private fun syncFeedToBand(force: Boolean) {
        val js = """
            (function(){
              var cards = document.querySelectorAll('ytm-rich-item-renderer, ytm-video-with-context-renderer, ytm-compact-video-renderer');
              var seen = {}, items = [];
              for (var i = 0; i < cards.length && items.length < 8; i++) {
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
                  channel: chEl ? chEl.innerText.trim().split('\n')[0].slice(0, 24) : 'YouTube',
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
                bridge.send(unquoted, isFrameChunk = false)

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
        thumbStartedAt = System.currentTimeMillis()
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 144, 81, 34)
            main.post {
                if (jpeg != null && bridge.isConnected() && !streamActive) {
                    sendThumb(idx, jpeg)
                } else {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
            }
        }
    }

    private fun pushVideoThumbAsFirstFrame(vid: String) {
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 144, 81, 38)
            main.post {
                if (jpeg != null && bridge.isConnected() && streamActive && streamMode == "video") {
                    sendFrame(jpeg)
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

    /** Called from page JS on a WebView background thread. */
    inner class FrameSink {
        @android.webkit.JavascriptInterface
        fun spec(): String = when {
            !streamActive || pipeFull || canvasTainted -> ""
            streamMode == "shorts" -> "72,176,0"
            fullscreen -> "72,128,1"
            else -> "128,72,0"
        }

        @android.webkit.JavascriptInterface
        fun frame(b64: String) {
            main.post { if (streamActive) sendFrame(Base64.decode(b64, Base64.DEFAULT)) }
        }

        @android.webkit.JavascriptInterface
        fun tainted() {
            if (!canvasTainted) {
                canvasTainted = true
                android.util.Log.w("BandTubeFrame", "Canvas tainted by CORS; switching to PixelCopy fallback")
                main.post { if (streamActive) capturePixelCopyFallback() }
            }
        }
    }

    private fun capturePixelCopyFallback() {
        expireFrames()
        if (webView.width <= 0 || webView.height <= 0 || pipeFull || !streamActive) return
        val rectJs = """
            (function(){
              var vs = document.querySelectorAll('video'), best = null, bestVis = -1;
              for (var i=0;i<vs.length;i++){
                var r = vs[i].getBoundingClientRect();
                var vis = Math.max(0, Math.min(r.bottom, window.innerHeight) - Math.max(r.top, 0));
                if (vis > bestVis && r.width > 40 && r.height > 40) { bestVis = vis; best = vs[i]; }
              }
              if (!best) return 'null';
              var r = best.getBoundingClientRect();
              return JSON.stringify({x:r.left,y:r.top,w:r.width,h:r.height,vw:window.innerWidth,ready:best.readyState,vwPx:best.videoWidth});
            })();
        """.trimIndent()
        webView.evaluateJavascript(rectJs) { raw ->
            if (!streamActive || pipeFull) return@evaluateJavascript
            val unq = unquoteJs(raw)
            if (unq == null || !unq.startsWith("{")) return@evaluateJavascript
            try {
                val o = JSONObject(unq)
                if (o.optInt("ready", 0) < 2 || o.optInt("vwPx", 0) <= 0) return@evaluateJavascript
                val loc = IntArray(2)
                webView.getLocationInWindow(loc)
                val vw = o.optDouble("vw", 0.0)
                val w = o.optDouble("w", 0.0)
                val h = o.optDouble("h", 0.0)
                if (vw <= 0 || w < 40 || h < 40) return@evaluateJavascript
                val scale = webView.width / vw
                val rx = (loc[0] + (o.optDouble("x", 0.0) * scale).toInt()).coerceIn(loc[0], loc[0] + webView.width - 32)
                val ry = (loc[1] + (o.optDouble("y", 0.0) * scale).toInt()).coerceIn(loc[1], loc[1] + webView.height - 32)
                val rw = (w * scale).toInt().coerceIn(32, (loc[0] + webView.width) - rx)
                val rh = (h * scale).toInt().coerceIn(32, (loc[1] + webView.height) - ry)
                if (rw < 32 || rh < 32) return@evaluateJavascript
                val targetW = if (streamMode == "shorts") 72 else if (fullscreen) 72 else 128
                val targetH = if (streamMode == "shorts") 176 else if (fullscreen) 128 else 72
                val rawBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
                PixelCopy.request(window, Rect(rx, ry, rx + rw, ry + rh), rawBmp, { code ->
                    if (code == PixelCopy.SUCCESS && streamActive) {
                        val turn = fullscreen && streamMode != "shorts"
                        val ow = if (turn) targetH else targetW
                        val oh = if (turn) targetW else targetH
                        val k = maxOf(ow.toFloat() / rawBmp.width, oh.toFloat() / rawBmp.height)
                        val cw = (ow / k).toInt().coerceIn(1, rawBmp.width)
                        val ch = (oh / k).toInt().coerceIn(1, rawBmp.height)
                        val crop = Bitmap.createBitmap(rawBmp, (rawBmp.width - cw) / 2, (rawBmp.height - ch) / 2, cw, ch)
                        var scaled = Bitmap.createScaledBitmap(crop, ow, oh, true)
                        if (crop !== rawBmp && crop !== scaled) crop.recycle()
                        if (rawBmp !== scaled) rawBmp.recycle()
                        if (fullscreen && streamMode != "shorts") {
                            val m = android.graphics.Matrix().apply { postRotate(90f) }
                            val rot = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, m, true)
                            scaled.recycle()
                            scaled = rot
                        }
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 34, baos)
                        scaled.recycle()
                        sendFrame(baos.toByteArray())
                    } else {
                        rawBmp.recycle()
                    }
                }, main)
            } catch (_: Exception) {}
        }
    }

    private fun scrapeWatchDetails() {
        val js = """
            (function(){
              var dEl = document.querySelector('ytm-expandable-video-description-body-renderer, .slim-video-metadata-section-modern, [id*="description"]');
              var desc = dEl ? (dEl.innerText || '').trim().slice(0, 260) : '';
              var vEl = document.querySelector('.slim-video-information-subtitle, [aria-label*="views" i]');
              var views = vEl ? (vEl.innerText || '').trim().slice(0, 32) : '';
              var lEl = document.querySelector('like-button-view-model button, [aria-label*="like this video" i]');
              var likes = lEl ? ((lEl.innerText || '').trim().slice(0, 14) || 'Like') : 'Like';
              var cEls = document.querySelectorAll('ytm-comment-renderer, .comment-text');
              var comms = [];
              for (var i=0; i<cEls.length && comms.length<4; i++) {
                var txt = (cEls[i].innerText || '').replace(/\s+/g, ' ').trim();
                if (txt.length > 4) comms.push(txt.slice(0, 90));
              }
              return JSON.stringify({t:'details', desc:desc, views:views, likes:likes, comments:comms});
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            val unq = unquoteJs(raw)
            if (unq != null && unq.startsWith("{")) {
                bridge.send(unq)
            }
        }
    }

    private fun expireFrames() {
        val now = System.currentTimeMillis()
        val before = inFlight.size
        inFlight.values.removeAll { now - it > 1500L }
        if (inFlight.size < before) { statLost += before - inFlight.size; lastJpeg = null }
        pipeFull = inFlight.size >= WINDOW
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

    private fun sendFrame(jpeg: ByteArray) {
        expireFrames()
        if (pipeFull) return
        val small = stripApp(jpeg)
        if (small.contentEquals(lastJpeg)) return // paused or static: keep the link free for taps
        val fid = frameSeq.incrementAndGet().toString()
        val msg = "V|$fid|" + Base64.encodeToString(small, Base64.NO_WRAP)
        if (bridge.send(msg, isFrameChunk = true)) {
            inFlight[fid] = System.currentTimeMillis()
            lastJpeg = small
            statBytes += msg.length
            pipeFull = inFlight.size >= WINDOW
            android.util.Log.d("BandTubeFrame", "fid=$fid jpeg=${jpeg.size} sent=${msg.length}")
        }
    }

    private fun showStats() {
        val now = System.currentTimeMillis()
        val secs = (now - statSince) / 1000.0
        if (secs < 2.0) return
        val method = if (canvasTainted) "PixelCopy" else "canvas"
        val ack = if (statAcks > 0) statRtt / statAcks else 0L
        tvStatus.text = String.format(java.util.Locale.US, "v3.4 %s | %.1f fps | %.1f KB/s | ack %d ms | lost %d",
            method, statAcks / secs, statBytes / 1024.0 / secs, ack, statLost)
        statAcks = 0; statBytes = 0; statRtt = 0L; statSince = now
    }

    private fun sendThumb(idx: Int, jpeg: ByteArray) {
        bridge.send("T|$idx|" + Base64.encodeToString(stripApp(jpeg), Base64.NO_WRAP), isFrameChunk = true)
    }

    companion object {
        private const val WINDOW = 2

        private val CAPTURE_JS = """
            (function(){
              if (window.__bt) return;
              var c = document.createElement('canvas'), x = c.getContext('2d');
              window.__bt = setInterval(function(){
                var s = BT.spec(); if (!s) return;
                var vs = document.querySelectorAll('video'), v = null, most = 0;
                for (var i = 0; i < vs.length; i++) {
                  var r = vs[i].getBoundingClientRect();
                  var vis = Math.min(r.bottom, innerHeight) - Math.max(r.top, 0);
                  if (vis > most && r.width > 40) { most = vis; v = vs[i]; }
                }
                if (!v || v.readyState < 2 || !v.videoWidth) return;
                var p = s.split(','), w = +p[0], h = +p[1], rot = p[2] === '1';
                var dw = rot ? h : w, dh = rot ? w : h;
                var k = Math.max(dw / v.videoWidth, dh / v.videoHeight);
                var sw = dw / k, sh = dh / k;
                c.width = w; c.height = h;
                if (rot) { x.translate(w, 0); x.rotate(Math.PI / 2); }
                x.drawImage(v, (v.videoWidth - sw) / 2, (v.videoHeight - sh) / 2, sw, sh, 0, 0, dw, dh);
                try {
                  var data = c.toDataURL('image/jpeg', 0.35).split(',')[1];
                  if (data) BT.frame(data);
                } catch (err) {
                  clearInterval(window.__bt);
                  window.__bt = null;
                  BT.tainted();
                }
              }, 100);
            })();
        """.trimIndent()
    }

    private fun unquoteJs(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw
    }
}
