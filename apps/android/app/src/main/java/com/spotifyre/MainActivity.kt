package com.spotifyre

// Spotifyre Android — branch 2.
//
// The real Spotify web player runs in a hidden WebView (its Widevine CDM decodes
// free audio). Our Jetpack Compose UI drives it through the SAME control.js /
// netlog.js bridges used on macOS, via a tiny `window.webkit` shim that maps
// their postMessage calls onto an Android JavascriptInterface. Ad-skip is the
// §9 media-element tail-seek. See docs/decisions.md.

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.Message
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.compose.BackHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

// Spotify's real mobile palette.
private val Accent = Color(0xFF1DB954)      // Spotify green
private val Surface = Color(0xFF121212)     // app background
private val CardBg = Color(0xFF1A1A1A)
private val Elevated = Color(0xFF242424)

// The real Spotify "Circular" typeface, lifted from the app's res/font.
val Circular = FontFamily(
    Font(R.font.circular_sp_book, FontWeight.Normal),
    Font(R.font.circular_sp_bold, FontWeight.SemiBold),
    Font(R.font.circular_sp_bold, FontWeight.Bold),
    Font(R.font.circular_sp_title_bold, FontWeight.Black),
)

// Real Spotify (encore) vector icons, tinted.
@Composable
fun SpIcon(resId: Int, modifier: Modifier = Modifier, tint: Color = Color.White, label: String? = null) {
    Icon(painterResource(resId), contentDescription = label, modifier = modifier, tint = tint)
}

data class Pl(val uri: String, val name: String, val image: String)
data class Q(val title: String, val artist: String)

// A screen pushed above the current tab (back-stack), like the real app.
sealed interface NavScreen
data class Detail(val card: Card) : NavScreen
object QueueNav : NavScreen

class PlayerState {
    var title by mutableStateOf("Not playing")
    var artist by mutableStateOf("")
    var artwork by mutableStateOf("")
    var isAd by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var positionMs by mutableStateOf(0)
    var durationMs by mutableStateOf(0)
    var engaged by mutableStateOf(false)
    var adFlash by mutableStateOf(false)
    var showWeb by mutableStateOf(false) // show the web player (login only)
    var playlists by mutableStateOf<List<Pl>>(emptyList())
    var queue by mutableStateOf<List<Q>>(emptyList())
    var tab by mutableStateOf(0) // 0 = Home, 1 = Search, 2 = Library
    var showNowPlaying by mutableStateOf(false) // full-screen now-playing overlay
    // Search
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var results by mutableStateOf<SearchResults?>(null)
    var restored by mutableStateOf(false) // session token restored from disk → UI is live instantly
    // Navigation back-stack (screens above the current tab) + modal overlays.
    val nav = mutableStateListOf<NavScreen>()
    var showQueue by mutableStateOf(false)
    var queueFull by mutableStateOf<List<Q>>(emptyList()) // whole context for the Queue screen
    var queueBase by mutableStateOf(0)                     // index currently playing within queueFull
    var userQueue by mutableStateOf<List<Q>>(emptyList())  // explicit "Add to queue" items
    var shuffleOn by mutableStateOf(false)
    var repeatMode by mutableStateOf(0)                    // 0 off, 1 context, 2 one
    var detailTracks by mutableStateOf<List<Card>>(emptyList())
    var detailLoadingUri by mutableStateOf("")
    var lastMediaAt = 0L
    val loggedIn get() = restored || engaged || playlists.isNotEmpty()
    val hasTrack get() = title.isNotEmpty() && title != "Not playing"
}

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val state = PlayerState()
    // Repeating runnables kept so onDestroy can cancel them (they re-post forever).
    private var pollRunnable: Runnable? = null
    private var tokenTick: Runnable? = null
    // A MediaController connected to PlaybackService. Connecting one is what makes
    // media3's MediaSessionService actually POST the media notification + lockscreen
    // controls and run in the foreground — without a connected controller it never
    // engages its notification manager (startForegroundCount stays 0). We hold it
    // only for that effect; playback itself is driven through NativeAudio.
    private var mediaController: androidx.media3.session.MediaController? = null
    private var mediaControllerFuture:
        com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController>? = null

    // Maps window.webkit.messageHandlers.{control,spotifyre}.postMessage onto this.
    inner class Bridge {
        @JavascriptInterface
        fun post(name: String, json: String) {
            // Capture the web session's bearer + client-token from netlog entries so
            // the native audio engine can replicate the free-tier Widevine flow.
            if (name == "spotifyre") {
                runCatching {
                    val o = JSONObject(json)
                    val h = o.optJSONObject("req_headers")
                    val bearer = h?.optString("authorization") ?: ""
                    val ctok = h?.optString("client-token") ?: ""
                    if (bearer.startsWith("Bearer ") && ctok.isNotEmpty()) {
                        val prev = NativeAudio.auth
                        NativeAudio.auth = SpotifyAuth(bearer, ctok)
                        runCatching { java.io.File(filesDir, "tok.txt").writeText("$bearer\n$ctok\n") }
                        if (prev == null) {
                            android.util.Log.d("spfyre-native", "auth captured; dealer up")
                            runOnUiThread { initNative() }
                            NativeAudio.ensureDealer {}
                        }
                    }
                }
                return
            }
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return
            if (name != "control") return
            runOnUiThread {
                when (o.optString("type")) {
                    "state" -> {
                        if (NativeAudio.active) return@runOnUiThread // native engine owns playback state
                        val hasMedia = o.optBoolean("hasMedia", false)
                        val isTop = o.optBoolean("isTop", false)
                        val t = o.optString("title", "")
                        val ad = o.optBoolean("isAd", false)
                        val playing = o.optBoolean("playing", false)
                        val dur = o.optInt("durationMs", 0)
                        val pos = o.optInt("positionMs", 0)
                        if (t.isNotEmpty() || ad) {
                            state.title = t
                            state.artist = o.optString("artist", "")
                            val a = o.optString("artwork", "")
                            if (a.isNotEmpty()) state.artwork = a
                            state.isAd = ad
                        }
                        // Playing + position: the media-owning frame is truth (its
                        // currentTime freezes on a stall); the top frame is fallback.
                        val mediaFresh = System.currentTimeMillis() - state.lastMediaAt < 1500
                        if (hasMedia) {
                            state.lastMediaAt = System.currentTimeMillis()
                            state.playing = playing
                            if (dur > 0) { state.durationMs = dur; state.positionMs = pos }
                            if (!state.engaged) {
                                state.engaged = true
                                state.showWeb = false // switch to native UI on first playback
                                state.tab = 0         // jump to Now Playing
                            }
                        } else if (!mediaFresh) {
                            state.playing = playing
                            if (dur > 0) { state.durationMs = dur; state.positionMs = pos }
                        }
                    }
                    "ad_skipped" -> {
                        state.adFlash = true
                        web.postDelayed({ state.adFlash = false }, 1200)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ needs runtime permission to show the media notification
        // (the foreground-service controls). Harmless if already granted/denied.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runCatching {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        // Ask to be exempt from battery optimization. realme/ColorOS (and most
        // OEMs) aggressively kill backgrounded apps after a few minutes even with
        // a foreground service; this exemption is what lets playback run until the
        // user quits. Shown once — harmless if already granted.
        runCatching {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                @android.annotation.SuppressLint("BatteryLife")
                val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName"))
                startActivity(i)
            }
        }

        web = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false // autoplay (Android analog)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                // DESKTOP user-agent so open.spotify.com serves the full web player
                // (a Mobile UA gets the stripped "Open App" site). We use a desktop
                // CHROME UA — not Safari — because the engine here IS Chromium, and
                // accounts.spotify.com's login renders BLANK when a Safari UA is
                // paired with a Chromium engine (feature-detection mismatch).
                userAgentString =
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                // Normal (device-width) layout; pinch-zoom allowed. We avoid the
                // wide-viewport/overview path — combined with the login page's
                // height:100% chain it collapsed the body to 0 height (blank).
                useWideViewPort = false
                loadWithOverviewMode = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                // Login/OAuth opens auxiliary windows — allow them (see onCreateWindow).
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
            }
            // Spotify login sets cookies across open.spotify.com <-> accounts.spotify.com;
            // without third-party cookies the login page loads blank / can't complete.
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            // Suppress the "X-Requested-With: <package>" header. Sites (incl. the
            // Spotify login's reCAPTCHA/React) use it to detect embedded WebViews
            // and refuse to render the login form. An empty allow-list means no
            // origin receives the header, so we look like a normal browser.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
            }

            addJavascriptInterface(Bridge(), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val u = r.url?.toString() ?: ""
                    android.util.Log.d("spotifyre-nav", "override? $u")
                    // Keep http(s) in the WebView; only a non-web scheme should be
                    // handled externally (and we just swallow it to avoid a blank).
                    return !(u.startsWith("http://") || u.startsWith("https://"))
                }
                override fun onPageStarted(v: WebView, url: String?, f: android.graphics.Bitmap?) {
                    android.util.Log.d("spotifyre-nav", "started $url")
                }
                override fun onPageFinished(v: WebView, url: String?) {
                    android.util.Log.d("spotifyre-nav", "finished $url")
                    if (url != null && (url.contains("/playlist/") || url.contains("/track/"))) {
                        listOf(2000L, 4000L, 7000L).forEach { d ->
                            postDelayed({
                                evaluateJavascript(
                                    "window.__spotifyre_autostart && window.__spotifyre_autostart()", null
                                )
                            }, d)
                        }
                    }
                }
                override fun onReceivedError(v: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                    if (req.isForMainFrame) android.util.Log.e("spotifyre-nav", "ERROR ${err.errorCode} ${err.description} @ ${req.url}")
                }
                override fun onReceivedHttpError(v: WebView, req: WebResourceRequest, resp: android.webkit.WebResourceResponse) {
                    if (req.isForMainFrame) android.util.Log.e("spotifyre-nav", "HTTP ${resp.statusCode} @ ${req.url}")
                }
                // A blank page is often the render process being killed — recover.
                override fun onRenderProcessGone(v: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    android.util.Log.e("spotifyre-nav", "RENDER GONE crashed=${detail.didCrash()} — reloading")
                    v.reload()
                    return true
                }
            }
            // Handle popup windows (login, "Continue with Google/Apple/Facebook").
            // Route the popup's first navigation back into THIS WebView so the whole
            // auth flow happens in one view and its cookies land on our session.
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
                ): Boolean {
                    val tmp = WebView(view.context)
                    tmp.settings.javaScriptEnabled = true
                    tmp.settings.userAgentString = view.settings.userAgentString
                    tmp.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                            view.loadUrl(r.url.toString())
                            // We've captured the popup's target into the main view; the
                            // temporary WebView has served its purpose — destroy it so it
                            // doesn't leak (it's never attached to the view hierarchy).
                            v.post { v.destroy() }
                            return true
                        }
                    }
                    (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                    resultMsg.sendToTarget()
                    return true
                }
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    android.util.Log.d("spotifyre-web", "${m.message()} @${m.sourceId()}:${m.lineNumber()}")
                    return true
                }
            }
        }

        // Document-start injection (the WKUserScript equivalent): shim first so the
        // JS bridges' window.webkit.messageHandlers.*.postMessage reach Android.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val shim = """
                window.webkit = window.webkit || { messageHandlers: {
                  control:   { postMessage: function(o){ AndroidBridge.post('control', JSON.stringify(o)); } },
                  spotifyre: { postMessage: function(o){ AndroidBridge.post('spotifyre', JSON.stringify(o)); } }
                }};
            """.trimIndent()
            WebViewCompat.addDocumentStartJavaScript(web, shim, setOf("*"))
            // The login form IS rendered into #__next but its height:100% chain is
            // anchored to a 0-height body, so the whole thing collapses invisibly.
            // Force the chain with 100vh (viewport-relative) and make the <main>
            // container visible. Scoped to the login host; player untouched.
            val loginVisibleFix = """
                (function(){
                  if(!/accounts\.(spotify\.com|scdn\.co)/.test(location.hostname)) return;
                  // Use EXPLICIT PIXELS (window.innerHeight), not vh — this WebView
                  // computes 100vh as ~0, which collapses the login layout.
                  function fix(){
                    var h=(window.innerHeight||document.documentElement.clientHeight||700);
                    var px=h+'px';
                    document.documentElement.style.setProperty('height','auto','important');
                    if(document.body){
                      document.body.style.setProperty('min-height',px,'important');
                      document.body.style.setProperty('height','auto','important');
                      document.body.style.setProperty('overflow','visible','important');
                    }
                    var nx=document.getElementById('__next');
                    if(nx){
                      nx.style.setProperty('min-height',px,'important');
                      nx.style.setProperty('height','auto','important');
                      for(var i=0;i<nx.children.length;i++){
                        nx.children[i].style.setProperty('min-height',px,'important');
                        nx.children[i].style.setProperty('height','auto','important');
                      }
                    }
                    var m=document.querySelector('#__next main');
                    if(m){ m.style.setProperty('min-height',px,'important'); m.style.setProperty('height','auto','important'); }
                  }
                  fix();
                  document.addEventListener('DOMContentLoaded',fix);
                  window.addEventListener('resize',fix);
                  var n=0,iv=setInterval(function(){fix();if(++n>40)clearInterval(iv);},400);
                })();
            """.trimIndent()
            WebViewCompat.addDocumentStartJavaScript(web, loginVisibleFix, setOf("*"))
            // IMPORTANT: inject control.js ONLY on the player origin. On the login
            // host (accounts.spotify.com) our prototype/network hooks interfered
            // with reCAPTCHA + React so the form never rendered (blank login).
            // netlog.js is a dev-only HAR hook and is NOT injected here at all.
            // RE capture: EME shim (so the player resolves the Widevine stream) +
            // netlog (captures storage-resolve CDN url, license, tokens).
            WebViewCompat.addDocumentStartJavaScript(web, asset("emeshim.js"), setOf("https://open.spotify.com"))
            WebViewCompat.addDocumentStartJavaScript(web, asset("netlog.js"), setOf("https://open.spotify.com"))
            WebViewCompat.addDocumentStartJavaScript(
                web, asset("control.js"), setOf("https://open.spotify.com")
            )
        }

        // INSTANT STARTUP: restore the saved session so the native UI + playback are
        // live immediately, without waiting on the WebView to log in again. The
        // WebView still loads hidden in the background to refresh the token and
        // scrape the library; the UI never blocks on it.
        restoreSession()

        web.loadUrl("https://open.spotify.com")

        startLibraryPolling()
        startTokenRefresh()
        setContent {
            // Dark Material scheme so stock components don't fall back to light.
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Accent, onPrimary = Color.Black, background = Surface, surface = Surface
            )) {
                // Apply the real Spotify font to every Text by default. Based on
                // TextStyle.Default so MaterialTheme's bodyLarge metrics don't leak in.
                CompositionLocalProvider(
                    LocalTextStyle provides TextStyle.Default.copy(fontFamily = Circular)
                ) { SpotifyreScreen(state, web) }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onDestroy() {
        // Tear everything down so nothing outlives the Activity: cancel the
        // self-rescheduling polling/token loops, release the native ExoPlayer +
        // MediaDrm (and clear the singleton's callbacks that retain this Activity),
        // and destroy the WebView. (configChanges keeps this from firing on
        // rotation, so this only runs on a real finish.)
        pollRunnable?.let { web.removeCallbacks(it) }
        tokenTick?.let { web.removeCallbacks(it) }
        // Release the MediaController (frees its connection to the service).
        runCatching { mediaController?.release() }
        mediaControllerFuture?.let { runCatching { androidx.media3.session.MediaController.releaseFuture(it) } }
        mediaController = null; mediaControllerFuture = null
        runCatching { stopService(Intent(this, PlaybackService::class.java)) }
        NativeAudio.release()
        if (::web.isInitialized) {
            web.stopLoading()
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.removeAllViews()
            web.destroy()
        }
        super.onDestroy()
    }

    // Returning to the app after it sat idle is the common case where the ~1h web
    // token has expired (and the device registration lapsed) — search and playback
    // would both be dead until a 401 or the 25-min timer. Proactively re-mint the
    // token on foreground (debounced to >10 min since the last refresh) so the app
    // is ready the instant the user taps, instead of failing the first action.
    override fun onStart() {
        super.onStart()
        if (::web.isInitialized && NativeAudio.hasAuth() &&
            System.currentTimeMillis() - lastRefresh > 10 * 60_000L) refreshToken()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun restoreSession() {
        runCatching {
            val f = java.io.File(filesDir, "tok.txt")
            if (!f.exists()) return
            val lines = f.readLines()
            val bearer = lines.getOrNull(0)?.trim() ?: return
            val ctok = lines.getOrNull(1)?.trim() ?: return
            if (!bearer.startsWith("Bearer ") || ctok.isEmpty()) return
            NativeAudio.auth = SpotifyAuth(bearer, ctok)
            state.restored = true          // native UI shows now, no WebView wait
            initNative()
            NativeAudio.ensureDealer {}
            android.util.Log.d("spfyre-native", "session restored from disk")
        }
    }

    // Web access tokens live ~1h. The hidden WebView re-mints one whenever it makes
    // an authed request, so we (a) reload it periodically well before expiry and
    // (b) reload immediately when the engine sees a 401. Without this, playback and
    // search silently die an hour into a session until the app is relaunched.
    @Volatile private var lastRefresh = 0L
    private fun refreshToken() {
        runOnUiThread {
            // Never reload out from under a visible login / web player view.
            if (state.showWeb || !state.loggedIn) return@runOnUiThread
            val now = System.currentTimeMillis()
            if (now - lastRefresh < 60_000) return@runOnUiThread   // debounce (e.g. a burst of 401s)
            lastRefresh = now
            android.util.Log.d("spfyre-native", "refreshing web token")
            runCatching { web.loadUrl("https://open.spotify.com/") }
        }
    }
    private fun startTokenRefresh() {
        NativeAudio.onAuthFail = { refreshToken() }
        val tick = object : Runnable {
            override fun run() { refreshToken(); web.postDelayed(this, 25 * 60_000L) }
        }
        tokenTick = tick
        web.postDelayed(tick, 25 * 60_000L)   // every 25 min, ahead of ~1h expiry
    }

    // Scrape the player's library + up-next queue from its rendered DOM (via
    // control.js) so the NATIVE UI can show them — no API rate limits.
    private fun startLibraryPolling() {
        val poll = object : Runnable {
            override fun run() {
                web.evaluateJavascript(
                    "window.__spotifyre_dom_library ? window.__spotifyre_dom_library() : '[]'"
                ) { r -> parseLibrary(r)?.let { if (it.isNotEmpty()) runOnUiThread { state.playlists = it; enrichPlaylistImages() } } }
                // Only use the DOM queue when the native engine isn't driving playback
                // (native publishes its own queue via NativeAudio.onQueue).
                if (!NativeAudio.active) web.evaluateJavascript(
                    "window.__spotifyre_dom_queue ? window.__spotifyre_dom_queue() : '[]'"
                ) { r -> parseQueue(r)?.let { runOnUiThread { state.queue = it } } }
                web.postDelayed(this, 4000)
            }
        }
        pollRunnable = poll
        web.postDelayed(poll, 4000)
    }

    // evaluateJavascript returns the JS value JSON-encoded; our functions return
    // a JSON string, so unwrap the outer string, then parse the inner JSON array.
    private fun inner(r: String?): String? =
        runCatching { JSONTokener(r).nextValue() as? String }.getOrNull()

    private fun parseLibrary(r: String?): List<Pl>? {
        val s = inner(r) ?: return null
        return runCatching {
            val a = JSONArray(s); (0 until a.length()).map {
                val o = a.getJSONObject(it)
                Pl(o.optString("uri"), o.optString("name"), o.optString("image"))
            }
        }.getOrNull()
    }

    // Covers resolved from Pathfinder (id -> url) + per-id attempt counts, so a
    // transient miss retries on later polls instead of being cached blank forever.
    private val libImgCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val libImgTries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    // Fill in covers the DOM scrape left blank (user-playlist mosaics the 1dp
    // WebView never renders) from Pathfinder, then patch state. Retries a blank a
    // few times across polls before settling on the placeholder.
    private fun enrichPlaylistImages() {
        state.playlists.forEach { pl ->
            if (pl.image.isNotBlank()) return@forEach
            val parts = pl.uri.split(":")
            if (parts.size < 3) return@forEach
            val kind = parts[1]; val id = parts[2]
            val key = pl.uri
            val resolved = libImgCache[key]
            if (resolved != null) { if (resolved.isNotEmpty()) patchPlaylistImage(pl.uri, resolved); return@forEach }
            val tries = libImgTries[key] ?: 0
            if (tries >= 3) return@forEach            // give up after a few misses
            // Only spend a retry once auth is actually ready, so early session-restore
            // polls don't burn the budget before Pathfinder can answer.
            if (!SpotifyApi.ready()) return@forEach
            libImgTries[key] = tries + 1
            android.util.Log.d("spfyre-api", "enrich blank: kind=$kind name='${pl.name}' uri=${pl.uri}")
            val onImg: (String) -> Unit = { img ->
                libImgCache[key] = img
                if (img.isNotEmpty()) runOnUiThread { patchPlaylistImage(pl.uri, img) }
            }
            when (kind) {
                "playlist" -> SpotifyApi.playlistImage(id, onImg)
                "album", "artist" -> SpotifyApi.oembedImage(pl.uri, onImg)
                else -> {}
            }
        }
    }
    private fun patchPlaylistImage(uri: String, img: String) {
        state.playlists = state.playlists.map {
            if (it.uri == uri && it.image.isBlank()) it.copy(image = img) else it
        }
    }

    private fun parseQueue(r: String?): List<Q>? {
        val s = inner(r) ?: return null
        return runCatching {
            val a = JSONArray(s); (0 until a.length()).map {
                val o = a.getJSONObject(it)
                Q(o.optString("title"), o.optString("artist"))
            }
        }.getOrNull()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun initNative() {
        NativeAudio.init(this)
        // Start the foreground media service so playback survives backgrounding
        // (and shows lockscreen/notification controls). Safe to call repeatedly;
        // media3 promotes it to foreground once audio actually plays.
        runCatching { startService(Intent(this, PlaybackService::class.java)) }
        // Connect a MediaController to the service. media3 only posts the media
        // notification (and foregrounds the service) once a controller is connected;
        // the app drives the raw player directly, so without this NO lockscreen /
        // notification-bar controls ever appear. We don't issue commands through it.
        if (mediaController == null && mediaControllerFuture == null) runCatching {
            val token = androidx.media3.session.SessionToken(
                this, android.content.ComponentName(this, PlaybackService::class.java))
            val fut = androidx.media3.session.MediaController.Builder(this, token).buildAsync()
            mediaControllerFuture = fut
            fut.addListener({ runCatching { mediaController = fut.get() } },
                androidx.core.content.ContextCompat.getMainExecutor(this))
        }
        NativeAudio.onState = { playing, pos, dur, title, artist ->
            runOnUiThread {
                if (title.isNotEmpty()) { state.title = title; state.artist = artist; state.isAd = false }
                state.playing = playing
                if (dur > 0) { state.durationMs = dur; state.positionMs = pos }
                if (playing && !state.engaged) { state.engaged = true; state.showWeb = false }
            }
        }
        NativeAudio.onTrackResolved = { title, artist, image ->
            runOnUiThread {
                state.title = title; state.artist = artist; state.isAd = false
                if (image.isNotBlank()) state.artwork = image
            }
        }
        NativeAudio.onQueue = { q, cur ->
            runOnUiThread {
                val full = q.map { Q(it.first, it.second) }
                state.queueFull = full
                state.queueBase = cur
                state.queue = full.drop(cur + 1)   // "Up next" after the current track
            }
        }
        NativeAudio.onUserQueue = { items ->
            runOnUiThread { state.userQueue = items.map { Q(it.first, it.second) } }
        }
    }

    private fun asset(name: String): String =
        assets.open(name).bufferedReader().use { it.readText() }
}

// Play a library item. First try IN-PAGE (SPA) navigation + play, which keeps
// the session alive and — once playback has started at least once — needs no new
// tap. If audio hasn't engaged shortly after (e.g. the very first play, where DRM
// needs one genuine gesture), fall back to a full navigation and show the web
// player so the user can tap ▶ once.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun playItem(web: WebView, state: PlayerState, uri: String, image: String = "",
             title: String = "", artist: String = "") {
    // Native path: resolve + play on the device's own Widevine via ExoPlayer.
    if (NativeAudio.hasAuth()) {
        state.title = title.ifBlank { "Loading…" }; state.artist = artist; state.isAd = false
        if (image.isNotBlank()) state.artwork = image   // show cover instantly
        // A lone TRACK must be played as a one-item context (playSingleTrack) so
        // it doesn't seed autoplay radio. Artist/album/playlist URIs are real
        // multi-track contexts and keep the context path.
        if (uri.contains(":track:"))
            NativeAudio.playSingleTrack(web.context, uri, title, artist, image)
        else
            NativeAudio.playContext(web.context, uri)
        return
    }
    // Fallback (no token yet): the old web-player one-tap flow.
    val parts = uri.split(":")
    if (parts.size == 3) web.loadUrl("https://open.spotify.com/${parts[1]}/${parts[2]}")
    state.showWeb = true
}
// Play a FULL context (playlist/album) the detail screen already fetched, starting
// at startIndex. Passes the whole ordered track list so the engine resolves the
// exact tapped song by URI and shows the complete queue.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun playCards(web: WebView, state: PlayerState, contextUri: String, cards: List<Card>, startIndex: Int) {
    val start = startIndex.coerceIn(0, (cards.size - 1).coerceAtLeast(0))
    android.util.Log.d("spfyre-native", "playCards ctx=$contextUri start=$start n=${cards.size} startUid='${cards.getOrNull(start)?.uid}' startTitle='${cards.getOrNull(start)?.title}'")
    state.title = "Loading…"; state.artist = ""; state.isAd = false
    cards.getOrNull(start)?.image?.takeIf { it.isNotBlank() }?.let { state.artwork = it }
    NativeAudio.shuffle = state.shuffleOn
    if (cards.isEmpty()) { NativeAudio.playContext(web.context, contextUri, start); return }
    NativeAudio.playContext(web.context, contextUri,
        cards.map { it.uri }, cards.map { it.title to it.subtitle },
        cards.mapIndexed { i, c -> if (c.ctxIndex >= 0) c.ctxIndex else i },
        cards.map { it.uid }, cards.map { it.playable }, cards.map { it.image }, start)
}
// Native search via the Pathfinder API (not the web DOM). Debounced ~300ms;
// responses for a superseded query are dropped.
private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
private var pendingSearch: Runnable? = null
fun runSearch(state: PlayerState, q: String) {
    pendingSearch?.let { mainHandler.removeCallbacks(it) }
    pendingSearch = null
    val term = q.trim()
    if (term.isEmpty()) { state.results = null; state.searching = false; return }
    if (!SpotifyApi.ready()) return
    state.searching = true
    val run = Runnable {
        SpotifyApi.search(term) { r ->
            mainHandler.post {
                if (state.query.trim() == term) { state.results = r; state.searching = false }
            }
        }
    }
    pendingSearch = run
    mainHandler.postDelayed(run, 300L)
}

fun cmd(web: WebView, c: String, arg: Int = 0) {
    web.evaluateJavascript("window.__spotifyre_cmd && window.__spotifyre_cmd('$c', $arg)", null)
}

// ±seconds relative seek, expressed as a fraction (control.js has no seekrel).
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun seekFrac(web: WebView, state: PlayerState, f: Float) {
    if (NativeAudio.hasAuth()) { if (state.durationMs > 0) NativeAudio.seekTo((f * state.durationMs).toInt()); return }
    cmd(web, "seekfrac", (f * 1000).toInt())
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun seekBy(web: WebView, state: PlayerState, deltaMs: Int) {
    if (state.durationMs <= 0) return
    val target = (state.positionMs + deltaMs).coerceIn(0, state.durationMs)
    if (NativeAudio.hasAuth()) { NativeAudio.seekTo(target); return }
    cmd(web, "seekfrac", (target.toFloat() / state.durationMs * 1000).toInt())
}


// ============================ Spotify-mobile UI ============================

@Composable
fun SpotifyreScreen(state: PlayerState, web: WebView) {
    val loggedIn = state.loggedIn
    // WebView is shown ONLY for login. After that it is 1dp (kept mounted so the
    // session/token stays live) and our native UI is the whole app.
    val webVisible = !loggedIn || state.showWeb
    Box(Modifier.fillMaxSize().background(Surface)) {
        if (loggedIn && !state.showWeb) NativeApp(state, web)

        // Web layer (login). Inset from the system bars only while it's visible.
        Column(Modifier.fillMaxSize().then(
            if (webVisible) Modifier.statusBarsPadding().navigationBarsPadding() else Modifier
        )) {
            if (!loggedIn) {
                Text(
                    "Log in to Spotify — Potify takes over after login",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp, modifier = Modifier.padding(10.dp)
                )
            } else if (state.showWeb) {
                Row(
                    Modifier.fillMaxWidth().background(Surface).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { state.showWeb = false }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Accent)
                        Spacer(Modifier.width(6.dp))
                        Text("Back to Potify", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
            AndroidView(
                factory = { web },
                modifier = if (webVisible) Modifier.fillMaxSize() else Modifier.size(1.dp)
            )
        }

        // Full-screen overlays.
        if (loggedIn && !state.showWeb && state.showNowPlaying) NowPlaying(state, web)
        if (loggedIn && !state.showWeb && state.showQueue) QueueScreen(state, web)

        if (state.adFlash) {
            Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.TopEnd) {
                Surface(shape = RoundedCornerShape(12.dp), color = Color(0xE6141418)) {
                    Text("Ad skipped", color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        }
    }
}

@Composable
fun NativeApp(state: PlayerState, web: WebView) {
    // Hardware back: close overlays, then pop the nav stack (like the real app).
    BackHandler(enabled = state.showNowPlaying || state.showQueue || state.nav.isNotEmpty()) {
        when {
            state.showQueue -> state.showQueue = false
            state.showNowPlaying -> state.showNowPlaying = false
            state.nav.isNotEmpty() -> state.nav.removeAt(state.nav.lastIndex)
        }
    }
    Scaffold(
        containerColor = Surface,
        bottomBar = {
            Column {
                if (state.hasTrack) MiniPlayer(state, web)
                NavigationBar(containerColor = Color(0xFF0A0A0A)) {
                    navItem(state, 0, "Home", R.drawable.ic_home_24, R.drawable.ic_home_active_24)
                    navItem(state, 1, "Search", R.drawable.ic_search_24, R.drawable.ic_search_active_24)
                    navItem(state, 2, "Your Library", R.drawable.ic_playlist_24, R.drawable.ic_playlist_24)
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (val top = state.nav.lastOrNull()) {
                is Detail -> DetailScreen(state, web, top.card)
                else -> when (state.tab) {
                    0 -> HomeScreen(state, web)
                    1 -> SearchScreen(state, web)
                    else -> LibraryScreen(state, web)
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.navItem(
    state: PlayerState, idx: Int, label: String, icon: Int, iconActive: Int
) {
    val selected = state.tab == idx && state.nav.isEmpty()
    NavigationBarItem(
        selected = selected,
        onClick = { state.nav.clear(); state.tab = idx },
        icon = { SpIcon(if (selected) iconActive else icon, Modifier.size(24.dp),
            if (selected) Color.White else Color.White.copy(0.6f)) },
        label = { Text(label, fontSize = 10.sp) },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = Color.White, selectedTextColor = Color.White,
            unselectedIconColor = Color.White.copy(0.6f), unselectedTextColor = Color.White.copy(0.6f),
            indicatorColor = Color.Transparent
        )
    )
}

// Open a playlist/album as a detail screen (fetches its tracks); artists just play.
fun openDetail(state: PlayerState, web: WebView, card: Card) {
    if (card.kind == "artist") { playItem(web, state, card.uri, card.image); return }
    state.nav.add(Detail(card))
    state.detailTracks = emptyList(); state.detailLoadingUri = card.uri
    val id = card.uri.substringAfterLast(":")
    android.util.Log.d("spfyre-native", "openDetail kind=${card.kind} uri=${card.uri}")
    val done: (List<Card>) -> Unit = { tracks ->
        android.util.Log.d("spfyre-native", "detail loaded n=${tracks.size} uid0='${tracks.firstOrNull()?.uid}' t0='${tracks.firstOrNull()?.title}'")
        mainHandler.post { if (state.detailLoadingUri == card.uri) { state.detailTracks = tracks; state.detailLoadingUri = "" } }
    }
    when (card.kind) {
        "album" -> SpotifyApi.albumTracks(id, card.image, done)
        else -> SpotifyApi.playlistTracks(id, done)
    }
}

// ---------------- Mini player (above the nav bar) ----------------
@Composable
fun MiniPlayer(state: PlayerState, web: WebView) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(8.dp)).background(Elevated)
            .clickable { state.showNowPlaying = true }
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Artwork(state.artwork, 42.dp, 4.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(state.title, color = Color.White, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (state.isAd) "Advertisement" else state.artist,
                color = Color.White.copy(0.6f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SpIcon(R.drawable.ic_queue_24, Modifier.size(22.dp).clickable { state.showQueue = true }, Color.White.copy(0.85f), "Queue")
        Spacer(Modifier.width(14.dp))
        IconButton(onClick = { if (NativeAudio.hasAuth()) NativeAudio.playPause() else cmd(web, "playpause") }) {
            SpIcon(if (state.playing) R.drawable.ic_pause_24 else R.drawable.ic_play_24,
                Modifier.size(26.dp), Color.White, if (state.playing) "Pause" else "Play")
        }
    }
}

// ---------------- Home ----------------
private fun greeting(): String =
    when (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) {
        in 5..11 -> "Good morning"
        in 12..17 -> "Good afternoon"
        else -> "Good evening"
    }

private fun libraryLabel(uri: String): String = when {
    uri.contains(":album:") -> "Album"
    uri.contains(":artist:") -> "Artist"
    uri.contains(":show:") -> "Podcast"
    else -> "Playlist"
}

@Composable
fun HomeScreen(state: PlayerState, web: WebView) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(greeting(), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { state.showWeb = true }) {
                    Icon(Icons.Filled.AccountCircle, "Account", tint = Color.White.copy(0.8f))
                }
            }
        }
        // Quick-pick 2-col grid of the user's playlists (the Spotify home top grid).
        val quick = state.playlists.take(6)
        items(quick.chunked(2)) { pair ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                pair.forEach { pl ->
                    Row(
                        Modifier.weight(1f).padding(4.dp).clip(RoundedCornerShape(6.dp))
                            .background(Elevated).clickable { openDetail(state, web, Card(pl.uri, pl.name, libraryLabel(pl.uri), pl.image, if (pl.uri.contains(":album:")) "album" else "playlist")) },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Artwork(pl.image, 52.dp, 0.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(pl.name, color = Color.White, fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        if (state.playlists.size > 6) {
            item { ShelfTitle("Your playlists") }
            item { CardRow(state.playlists.drop(6).map { Card(it.uri, it.name, libraryLabel(it.uri), it.image, "playlist") }, state, web) }
        }
        if (state.playlists.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Loading your music…", color = Color.White.copy(0.5f), fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
fun ShelfTitle(t: String) {
    Text(t, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 8.dp))
}

@Composable
fun CardRow(cards: List<Card>, state: PlayerState, web: WebView) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
        items(cards) { c -> GridCard(c, state, web) }
    }
}

@Composable
fun GridCard(c: Card, state: PlayerState, web: WebView) {
    val round = if (c.kind == "artist") CircleShape else RoundedCornerShape(6.dp)
    Column(
        Modifier.width(140.dp).padding(4.dp).clip(RoundedCornerShape(6.dp))
            .clickable { if (c.kind == "track") playItem(web, state, c.uri, c.image, c.title, c.subtitle) else openDetail(state, web, c) }
            .padding(4.dp)
    ) {
        if (c.image.isBlank()) {
            Box(Modifier.size(132.dp).clip(round).background(CardBg))
        } else {
            coil.compose.AsyncImage(model = c.image, contentDescription = null,
                modifier = Modifier.size(132.dp).clip(round).background(CardBg),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        }
        Spacer(Modifier.height(6.dp))
        Text(c.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(c.subtitle, color = Color.White.copy(0.55f), fontSize = 11.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

// ---------------- Search ----------------
@Composable
fun SearchScreen(state: PlayerState, web: WebView) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text("Search", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp))
        }
        item {
            androidx.compose.material3.TextField(
                value = state.query,
                onValueChange = { state.query = it; runSearch(state, it) },
                placeholder = { Text("What do you want to listen to?") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                trailingIcon = if (state.query.isEmpty()) null else { {
                    IconButton(onClick = { state.query = ""; runSearch(state, "") }) {
                        Icon(Icons.Filled.Close, "Clear search")
                    }
                } },
                singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.White, unfocusedContainerColor = Color.White,
                    focusedTextColor = Color.Black, unfocusedTextColor = Color.Black,
                    focusedPlaceholderColor = Color.Gray, unfocusedPlaceholderColor = Color.Gray,
                    focusedLeadingIconColor = Color.Black, unfocusedLeadingIconColor = Color.Black,
                    focusedTrailingIconColor = Color.Black, unfocusedTrailingIconColor = Color.Black,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                ),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
        }
        val r = state.results
        if (state.searching && r == null) {
            item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Accent) } }
        }
        if (r != null) {
            if (r.top.isNotEmpty()) { item { ShelfTitle("Top result") } ; item { CardRow(r.top, state, web) } }
            if (r.tracks.isNotEmpty()) {
                item { ShelfTitle("Songs") }
                items(r.tracks) { t -> TrackRow(t, state, web) }
            }
            if (r.artists.isNotEmpty()) { item { ShelfTitle("Artists") } ; item { CardRow(r.artists, state, web) } }
            if (r.albums.isNotEmpty()) { item { ShelfTitle("Albums") } ; item { CardRow(r.albums, state, web) } }
            if (r.playlists.isNotEmpty()) { item { ShelfTitle("Playlists") } ; item { CardRow(r.playlists, state, web) } }
            if (r.top.isEmpty() && r.tracks.isEmpty() && r.artists.isEmpty() &&
                r.albums.isEmpty() && r.playlists.isEmpty()) {
                item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("No results", color = Color.White.copy(0.5f)) } }
            }
        }
    }
}

@Composable
fun TrackRow(c: Card, state: PlayerState, web: WebView) {
    Row(
        Modifier.fillMaxWidth().clickable { playItem(web, state, c.uri, c.image, c.title, c.subtitle) }
            .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Artwork(c.image, 48.dp, 4.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(c.title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(c.subtitle, color = Color.White.copy(0.55f), fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // A standalone track (search result) has no surrounding context list, so
        // queue it as its own context: resolve-by-uri handles this.
        TrackOverflow(c, contextUri = c.uri, state = state)
    }
}

// Queue a track: append to (or, for playNext, jump the front of) the user queue.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun queueCard(c: Card, contextUri: String, playNext: Boolean) {
    val abs = if (c.ctxIndex >= 0) c.ctxIndex else 0
    if (playNext) NativeAudio.playNextInQueue(contextUri, c.uri, c.uid, abs, c.title, c.subtitle, c.image)
    else NativeAudio.addToQueue(contextUri, c.uri, c.uid, abs, c.title, c.subtitle, c.image)
}

// The clickable 3-dots overflow menu for a track row (Play next / Add to queue).
@Composable
fun TrackOverflow(c: Card, contextUri: String, state: PlayerState) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            SpIcon(R.drawable.ic_more_android_24, Modifier.size(20.dp), Color.White.copy(0.7f), "More options")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            modifier = Modifier.background(Elevated)) {
            DropdownMenuItem(
                text = { Text("Play next", color = Color.White) },
                onClick = { open = false; queueCard(c, contextUri, playNext = true) })
            DropdownMenuItem(
                text = { Text("Add to queue", color = Color.White) },
                onClick = { open = false; queueCard(c, contextUri, playNext = false) })
        }
    }
}

// ---------------- Library ----------------
@Composable
fun LibraryScreen(state: PlayerState, web: WebView) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text("Your Library", color = Color.White, fontSize = 24.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(16.dp))
        }
        if (state.playlists.isEmpty()) {
            item { Text("Loading your playlists…", color = Color.White.copy(0.5f), fontSize = 14.sp,
                modifier = Modifier.padding(16.dp)) }
        }
        items(state.playlists) { pl ->
            Row(
                Modifier.fillMaxWidth().clickable { openDetail(state, web, Card(pl.uri, pl.name, libraryLabel(pl.uri), pl.image, if (pl.uri.contains(":album:")) "album" else "playlist")) }
                    .padding(horizontal = 16.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Artwork(pl.image, 56.dp, 6.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(pl.name, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(libraryLabel(pl.uri), color = Color.White.copy(0.55f), fontSize = 12.sp)
                }
            }
        }
    }
}

// ---------------- Now Playing (full screen) ----------------
@Composable
fun NowPlaying(state: PlayerState, web: WebView) {
    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xFF3A3A3A), Surface, Color.Black))
        )
    ) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                .verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { state.showNowPlaying = false }) {
                    SpIcon(R.drawable.ic_chevron_down_24, Modifier.size(26.dp), Color.White, "Close")
                }
                Spacer(Modifier.weight(1f))
                Text("NOW PLAYING", color = Color.White.copy(0.7f), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.size(48.dp)) // balances the close button so the title stays centred
            }
            Spacer(Modifier.height(24.dp))
            BoxWithConstraints(Modifier.widthIn(max = 420.dp).fillMaxWidth().aspectRatio(1f)) {
                Artwork(state.artwork, maxWidth, 10.dp)
            }
            Spacer(Modifier.height(36.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(state.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (state.isAd) "Advertisement" else state.artist,
                        color = Color.White.copy(0.6f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(14.dp))
            ScrubBar(state, web)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                // Shuffle
                IconButton(onClick = { state.shuffleOn = NativeAudio.toggleShuffle() }) {
                    SpIcon(R.drawable.ic_shuffle_24, Modifier.size(24.dp),
                        if (state.shuffleOn) Accent else Color.White.copy(0.75f), "Shuffle")
                }
                IconButton(onClick = { if (NativeAudio.hasAuth()) NativeAudio.prev() else cmd(web, "prev") }) {
                    SpIcon(R.drawable.ic_skip_back_24, Modifier.size(34.dp), Color.White, "Previous")
                }
                Box(
                    Modifier.size(68.dp).clip(CircleShape).background(Color.White)
                        .clickable { if (NativeAudio.hasAuth()) NativeAudio.playPause() else cmd(web, "playpause") },
                    contentAlignment = Alignment.Center
                ) {
                    SpIcon(if (state.playing) R.drawable.ic_pause_24 else R.drawable.ic_play_24,
                        Modifier.size(32.dp), Color.Black, if (state.playing) "Pause" else "Play")
                }
                IconButton(onClick = { if (NativeAudio.hasAuth()) NativeAudio.next() else cmd(web, "next") }) {
                    SpIcon(R.drawable.ic_skip_forward_24, Modifier.size(34.dp), Color.White, "Next")
                }
                // Repeat (off / context / one)
                IconButton(onClick = { state.repeatMode = NativeAudio.cycleRepeat() }) {
                    SpIcon(if (state.repeatMode == 2) R.drawable.ic_repeat_once_24 else R.drawable.ic_repeat_24,
                        Modifier.size(24.dp), if (state.repeatMode > 0) Accent else Color.White.copy(0.75f), "Repeat")
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Row(Modifier.clickable { state.showQueue = true }.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    SpIcon(R.drawable.ic_queue_24, Modifier.size(20.dp), Color.White.copy(0.85f))
                    Spacer(Modifier.width(6.dp))
                    Text("Queue", color = Color.White.copy(0.85f), fontSize = 13.sp)
                }
            }
            // Up next (queue)
            if (state.queue.isNotEmpty()) {
                Spacer(Modifier.height(28.dp))
                Text("Up next", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                state.queue.take(5).forEach { q ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(q.title, color = Color.White.copy(0.9f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (q.artist.isNotEmpty())
                                Text(q.artist, color = Color.White.copy(0.5f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ScrubBar(state: PlayerState, web: WebView) {
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableStateOf(0f) }
    Column(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(20.dp)) {
            val base = if (state.durationMs > 0) state.positionMs.toFloat() / state.durationMs else 0f
            val frac = (if (dragging) dragFrac else base).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().align(Alignment.Center).height(4.dp)
                .background(Color.White.copy(0.2f), RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxWidth(frac).align(Alignment.CenterStart).height(4.dp)
                .background(Color.White, RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxSize()
                .pointerInput(Unit) { detectTapGestures { off -> seekFrac(web, state, (off.x / size.width).coerceIn(0f, 1f)) } }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { off -> dragging = true; dragFrac = (off.x / size.width).coerceIn(0f, 1f) },
                        onHorizontalDrag = { ch, _ -> dragFrac = (ch.position.x / size.width).coerceIn(0f, 1f) },
                        onDragEnd = { seekFrac(web, state, dragFrac); dragging = false },
                        onDragCancel = { dragging = false }
                    )
                })
        }
        Row(Modifier.fillMaxWidth()) {
            Text(fmt(state.positionMs), color = Color.White.copy(0.5f), fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            Text(fmt(state.durationMs), color = Color.White.copy(0.5f), fontSize = 11.sp)
        }
    }
}

@Composable
fun Artwork(url: String, size: androidx.compose.ui.unit.Dp, radius: androidx.compose.ui.unit.Dp) {
    val shape = RoundedCornerShape(radius)
    if (url.isBlank()) {
        // No cover art (e.g. a pinned "Liked Songs"-style row, or art not yet
        // loaded): show a tasteful gradient tile with a note glyph instead of a
        // bare empty box, so the list never looks broken.
        Box(
            Modifier.size(size).background(
                Brush.linearGradient(listOf(Color(0xFF454545), Color(0xFF262626))), shape
            ),
            contentAlignment = Alignment.Center
        ) {
            SpIcon(R.drawable.ic_playlist_24, Modifier.size(size * 0.46f), Color.White.copy(0.5f))
        }
    } else {
        coil.compose.AsyncImage(
            model = url, contentDescription = null,
            modifier = Modifier.size(size).background(Color.White.copy(0.08f), shape).clip(shape),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop
        )
    }
}

fun fmt(ms: Int): String {
    val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60)
}

// ---------------- Playlist / Album detail ----------------
@Composable
fun DetailScreen(state: PlayerState, web: WebView, card: Card) {
    val tracks = state.detailTracks
    val loading = state.detailLoadingUri == card.uri
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        // Back bar
        item {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (state.nav.isNotEmpty()) state.nav.removeAt(state.nav.lastIndex) }) {
                    SpIcon(R.drawable.ic_chevron_left_24, Modifier.size(26.dp), Color.White, "Back")
                }
            }
        }
        // Header: cover, title, play + shuffle
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Artwork(card.image, 200.dp, 6.dp)
                Spacer(Modifier.height(16.dp))
                Text(card.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(card.subtitle, color = Color.White.copy(0.6f), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                // Shuffle toggle
                IconButton(onClick = { state.shuffleOn = NativeAudio.toggleShuffle() }) {
                    SpIcon(R.drawable.ic_shuffle_24, Modifier.size(26.dp),
                        if (state.shuffleOn) Accent else Color.White.copy(0.8f), "Shuffle")
                }
                Spacer(Modifier.weight(1f))
                // Big green Play button
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(Accent)
                        .clickable {
                            val start = if (state.shuffleOn && tracks.isNotEmpty())
                                (0 until tracks.size).random() else 0
                            playCards(web, state, card.uri, tracks, start)
                            state.showNowPlaying = true
                        },
                    contentAlignment = Alignment.Center
                ) { SpIcon(R.drawable.ic_play_24, Modifier.size(28.dp), Color.Black, "Play") }
            }
        }
        if (loading) {
            item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Accent) } }
        }
        itemsIndexed(tracks) { idx, t ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable {
                        // Play the whole context starting EXACTLY at this track (by URI).
                        playCards(web, state, card.uri, tracks, idx)
                        state.showNowPlaying = true
                    }
                    .padding(start = 16.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val dim = if (t.playable) 1f else 0.4f   // grey restricted tracks, like Spotify
                Artwork(t.image, 48.dp, 4.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.title, color = Color.White.copy(dim), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t.subtitle, color = Color.White.copy(0.55f * dim), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Real 3-dots menu: queue this track within its playlist/album context.
                TrackOverflow(t, contextUri = card.uri, state = state)
            }
        }
        if (!loading && tracks.isEmpty()) {
            item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("Couldn't load tracks", color = Color.White.copy(0.5f)) } }
        }
    }
}

// ---------------- Queue (full screen) ----------------
@Composable
fun QueueScreen(state: PlayerState, web: WebView) {
    Box(Modifier.fillMaxSize().background(Surface)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { state.showQueue = false }) {
                    SpIcon(R.drawable.ic_chevron_down_24, Modifier.size(26.dp), Color.White, "Close")
                }
                Spacer(Modifier.width(4.dp))
                Text("Queue", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                // Now playing
                item {
                    Text("Now playing", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 6.dp))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Artwork(state.artwork, 48.dp, 4.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(state.title, color = Accent, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(state.artist, color = Color.White.copy(0.55f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                // Explicit user queue ("Add to queue") — reorderable + removable.
                if (state.userQueue.isNotEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 16.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Next in queue", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Text("Clear", color = Accent, fontSize = 13.sp,
                                modifier = Modifier.clickable { NativeAudio.clearQueue() }.padding(4.dp))
                        }
                    }
                    // Drag-and-drop reorder (Spotify-style): long-press the handle
                    // and drag; the list shifts live. Rendered as ONE item so the
                    // drag math has a fixed, self-contained layout to work with.
                    item { ReorderableQueue(state) }
                }
                if (state.queue.isNotEmpty()) {
                    item {
                        Text("Next up", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp))
                    }
                    itemsIndexed(state.queue) { idx, q ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { NativeAudio.playAbsolute(state.queueBase + 1 + idx); state.showNowPlaying = true }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(q.title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (q.artist.isNotEmpty())
                                    Text(q.artist, color = Color.White.copy(0.55f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------- Drag-and-drop reorderable user queue ----------------
// Hand-rolled (no external reorderable lib, which would need the offline SDK).
// Long-press the drag handle, then drag: as the dragged row crosses a neighbour
// we commit a single-step move to the engine and shift our own index/offset so
// the row stays under the finger — the list reshuffles live, like Spotify.
@Composable
fun ReorderableQueue(state: PlayerState) {
    val rowH = 56.dp
    val rowPx = with(LocalDensity.current) { rowH.toPx() }
    var dragIndex by remember { mutableStateOf(-1) }   // index being dragged (-1 = none)
    var dragOffset by remember { mutableStateOf(0f) }  // px offset of the dragged row
    val items = state.userQueue
    Column(Modifier.fillMaxWidth()) {
        items.forEachIndexed { idx, q ->
            val dragging = idx == dragIndex
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(rowH)
                    .zIndex(if (dragging) 1f else 0f)
                    .offset { IntOffset(0, if (dragging) dragOffset.roundToInt() else 0) }
                    .background(if (dragging) Elevated else Color.Transparent)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(q.title, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (q.artist.isNotEmpty())
                        Text(q.artist, color = Color.White.copy(0.55f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { NativeAudio.removeFromQueue(idx) }) {
                    Icon(Icons.Filled.Close, "Remove", tint = Color.White.copy(0.75f))
                }
                // Drag handle — long-press and drag to reorder.
                Icon(
                    Icons.Filled.DragHandle, "Reorder",
                    tint = Color.White.copy(0.75f),
                    modifier = Modifier
                        .size(40.dp)
                        .padding(8.dp)
                        .pointerInput(items.size) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { dragIndex = idx; dragOffset = 0f },
                                onDragEnd = { dragIndex = -1; dragOffset = 0f },
                                onDragCancel = { dragIndex = -1; dragOffset = 0f },
                                onDrag = { change, delta ->
                                    change.consume()
                                    dragOffset += delta.y
                                    val cur = dragIndex
                                    if (cur < 0) return@detectDragGesturesAfterLongPress
                                    // Crossed the next row downward.
                                    if (dragOffset > rowPx / 2 && cur < items.lastIndex) {
                                        NativeAudio.moveInQueue(cur, cur + 1)
                                        dragIndex = cur + 1; dragOffset -= rowPx
                                    } else if (dragOffset < -rowPx / 2 && cur > 0) {
                                        NativeAudio.moveInQueue(cur, cur - 1)
                                        dragIndex = cur - 1; dragOffset += rowPx
                                    }
                                }
                            )
                        }
                )
            }
        }
    }
}
