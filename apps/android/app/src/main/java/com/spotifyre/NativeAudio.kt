package com.spotifyre

// Native audio engine: plays free-tier Spotify audio WITHOUT the WebView, by
// replicating the web client's HTTP + dealer-WebSocket flow to resolve the
// Widevine (mp4_cbcs) stream, then decrypting on the device's own Widevine CDM
// via ExoPlayer. Proven in research/native-audio/resolve.py.

import android.content.Context
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TAG = "spfyre-native"
private const val SPC = "https://gae2-spclient.spotify.com"
private const val WV_LICENSE = "https://spclient.wg.spotify.com/widevine-license/v1/audio/license"
private const val WV_CERT = "https://spclient.wg.spotify.com/widevine-license/v1/application-certificate"

data class SpotifyAuth(val bearer: String, val clientToken: String)
data class Resolved(val cdnUrl: String, val title: String, val artist: String, val durationMs: Int)

object NativeAudio {
    private val ok = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS).build()

    private val bg = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile var auth: SpotifyAuth? = null
    @Volatile var active = false // native engine is the source of truth for playback state
    private var ws: WebSocket? = null
    @Volatile private var connId: String? = null
    private var deviceId: String = randomHex(20)
    // Written on cmdExec (resolve), read/invoked on the OkHttp WS listener thread
    // (onMessage) — MUST be @Volatile so the WS thread sees the latest callback.
    @Volatile private var pendingState: ((JSONObject) -> Unit)? = null
    private val rng = java.util.Random()

    fun hasAuth() = auth?.bearer?.isNotEmpty() == true

    // Fired when a request returns 401 (token expired) so the UI can re-mint one.
    @Volatile var onAuthFail: (() -> Unit)? = null
    private fun authFailed() { onAuthFail?.invoke() }
    /// Public hook so NON-playback paths (SpotifyApi search/detail) can report a
    /// 401 and trigger the same web-token re-mint — otherwise search silently dies
    /// after the ~1h token expires while only native playback would recover.
    fun notifyAuthExpired() { authFailed() }

    // --- dealer connection (kept alive for commands, auto-reconnecting) ---
    @Volatile private var dealerConnecting = false
    @Volatile private var reconnectAttempts = 0
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Callers waiting for the dealer connection. Guarded by synchronized(dealerWaiters).
    private class DealerWaiter(val playback: Boolean, val onReady: () -> Unit, val onFail: (() -> Unit)?) {
        var timeout: Runnable? = null
    }
    private val dealerWaiters = ArrayList<DealerWaiter>()

    fun ensureDealer(playback: Boolean = false, onFail: (() -> Unit)? = null, onReady: () -> Unit) {
        val a = auth
        var ready = false
        var connect = false
        synchronized(dealerWaiters) {
            if (connId != null) ready = true
            else if (a != null) {
                // Only the newest playback request matters: firing stale ones too
                // would race on pendingState and their timeouts would auto-skip.
                if (playback) dealerWaiters.removeAll { w ->
                    if (w.playback) w.timeout?.let { mainHandler.removeCallbacks(it) }
                    w.playback
                }
                val w = DealerWaiter(playback, onReady, onFail)
                val t = Runnable {
                    if (synchronized(dealerWaiters) { dealerWaiters.remove(w) }) {
                        Log.e(TAG, "dealer not ready in 15s")
                        w.onFail?.invoke()
                    }
                }
                w.timeout = t
                dealerWaiters.add(w)
                mainHandler.postDelayed(t, 15000L)
                if (!dealerConnecting) { dealerConnecting = true; connect = true }
            }
        }
        if (ready) { onReady(); return }
        if (a == null) { onFail?.invoke(); return }
        if (!connect) return
        val access = a.bearer.removePrefix("Bearer ").trim()
        val req = Request.Builder().url("wss://dealer.spotify.com/?access_token=$access").build()
        ws = ok.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val m = JSONObject(text)
                    val hdr = m.optJSONObject("headers")
                    if (connId == null && hdr != null && hdr.has("Spotify-Connection-Id")) {
                        val waiting = synchronized(dealerWaiters) {
                            connId = hdr.getString("Spotify-Connection-Id")
                            dealerConnecting = false
                            ArrayList(dealerWaiters).also { dealerWaiters.clear() }
                        }
                        reconnectAttempts = 0
                        Log.d(TAG, "dealer connected")
                        registerDevice()
                        waiting.forEach { w ->
                            w.timeout?.let { mainHandler.removeCallbacks(it) }
                            runCatching { w.onReady() }.onFailure { Log.e(TAG, "dealer waiter: $it") }
                        }
                    }
                    if (text.contains("file_ids_mp4")) pendingState?.invoke(m)
                } catch (e: Exception) { Log.e(TAG, "ws msg: $e") }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.e(TAG, "dealer closed $code; reconnecting"); scheduleReconnect()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) {
                Log.e(TAG, "dealer fail: ${t.message}; reconnecting")
                if (r?.code == 401) authFailed()   // token expired → re-mint
                scheduleReconnect()
            }
        })
    }

    // Exponential backoff reconnect so playback commands keep working after a drop.
    private fun scheduleReconnect() {
        connId = null; dealerConnecting = false
        if (auth == null) return
        val delay = (500L * (1 shl reconnectAttempts.coerceAtMost(5))).coerceAtMost(15000L)
        reconnectAttempts++
        mainHandler.postDelayed({ ensureDealer {} }, delay)
    }

    private fun headers(b: Request.Builder, extra: Map<String, String> = emptyMap()): Request.Builder {
        val a = auth!!
        b.header("authorization", a.bearer).header("client-token", a.clientToken)
        extra.forEach { (k, v) -> b.header(k, v) }
        return b
    }

    private fun registerDevice(onDone: ((ok: Boolean) -> Unit)? = null) {
        val cid = connId ?: run { onDone?.invoke(false); return }
        val caps = JSONObject()
            .put("change_volume", true).put("enable_play_token", true)
            .put("supports_file_media_type", true).put("play_token_lost_behavior", "pause")
            .put("disable_connect", false).put("audio_podcasts", true).put("video_playback", true)
            .put("manifest_formats", JSONArray(listOf("file_ids_mp3", "file_urls_mp3",
                "manifest_urls_audio_ad", "manifest_ids_video", "file_urls_external", "file_ids_mp4")))
            .put("supports_preferred_media_type", true).put("supports_playback_offsets", true)
            .put("supports_playback_speed", true)
        // device_type MUST be "computer"/web_player: Spotify now 403s
        // ("premium_only_device") any registration declaring device_type
        // "smartphone" on a free account. The web player registers as a
        // computer and is free-allowed — verified end-to-end against the live
        // API (register 200 → play → storage-resolve → widevine license 200).
        val dev = JSONObject().put("brand", "spotify").put("capabilities", caps)
            .put("device_id", deviceId).put("device_type", "computer").put("metadata", JSONObject())
            .put("model", "web_player").put("name", "Potify")
            .put("platform_identifier", "web_player android 15;chrome 124;mobile")
            .put("is_group", false).put("is_public", false).put("correlation_id", randomHex(8))
            .put("client_version", "harmony:4.82.0-04bdb077a")
        val body = JSONObject().put("device", dev).put("outro_endcontent_snooping", false)
            .put("connection_id", cid).put("client_version", "harmony:4.82.0-04bdb077a").put("volume", 65535)
        val req = headers(Request.Builder().url("$SPC/track-playback/v1/devices"))
            .post(body.toString().toRequestBody(JSON)).build()
        // Async: this runs on the OkHttp WS listener thread (from onMessage) — a
        // blocking execute() here stalls dealer message delivery. enqueue() keeps
        // the WS thread free.
        ok.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) { Log.e(TAG, "register fail: $e"); onDone?.invoke(false) }
            override fun onResponse(call: Call, response: Response) {
                val code = response.use {
                    Log.d(TAG, "register: ${it.code} ${if (it.code != 200) it.body?.string()?.take(160) else ""}"); it.code
                }
                onDone?.invoke(code == 200)
            }
        })
    }

    // --- queue / context tracking (for auto-advance + "Up next") ---
    // The engine is AUTHORITATIVE on the full ordered track list the UI shows:
    // we drive queue + next/prev from THIS list (by URI), not from the tiny
    // state-machine window Spotify streams back (that window is why the queue
    // used to show only 1-2 songs). Each track is resolved exactly by its URI
    // (skip_to.track_uri) so the tapped song is the one that plays — resolving
    // by track_index drifted because our list is filtered vs Spotify's context.
    @Volatile private var curContext: String? = null
    @Volatile var curIndex = 0; private set
    @Volatile private var trackCount = 0
    @Volatile private var ctxUris: List<String> = emptyList()      // full ordered track URIs (display order)
    @Volatile private var ctxAbs: List<Int> = emptyList()          // each track's ABSOLUTE index in the Spotify context
    @Volatile private var ctxUids: List<String> = emptyList()      // each track's playlist-item uid (authoritative skip_to)
    @Volatile private var ctxPlayable: List<Boolean> = emptyList() // false = known-restricted (skip instantly, no round-trip)
    @Volatile private var ctxImages: List<String> = emptyList()    // cover art per track (display order)
    @Volatile private var ctxMeta: List<Pair<String, String>> = emptyList() // (title, artist)
    // Fired when the engine settles on a track (incl. after auto-skips) so the UI
    // can show the ACTUAL playing track's title/artist/cover, not the tapped row's.
    @Volatile var onTrackResolved: ((title: String, artist: String, image: String) -> Unit)? = null
    @Volatile var shuffle = false
    @Volatile var repeatMode = 0 // 0 = off, 1 = repeat context, 2 = repeat one
    // Full context (title,artist) + the index currently playing, for the queue UI.
    @Volatile var onQueue: ((tracks: List<Pair<String, String>>, current: Int) -> Unit)? = null
    val contextTrackCount get() = trackCount

    // --- user queue (explicit "Add to queue" / "Play next") ---
    // Spotify semantics: user-queued tracks play BEFORE the context resumes, in
    // order, and don't move curIndex — when the queue drains, context advance
    // continues from where it was. Each item carries everything resolve needs.
    data class QItem(val contextUri: String, val uri: String, val uid: String,
                     val absIndex: Int, val title: String, val artist: String, val image: String)
    private val userQueue = java.util.Collections.synchronizedList(ArrayList<QItem>())
    // Snapshot of the user queue for the UI (title/artist per item), fired on change.
    @Volatile var onUserQueue: ((items: List<Pair<String, String>>) -> Unit)? = null
    private fun publishUserQueue() {
        val snap = synchronized(userQueue) { userQueue.map { it.title to it.artist } }
        main.post { onUserQueue?.invoke(snap) }
    }

    /// Append a track to the end of the user queue.
    fun addToQueue(contextUri: String, uri: String, uid: String, absIndex: Int,
                   title: String, artist: String, image: String) {
        userQueue.add(QItem(contextUri, uri, uid, absIndex, title, artist, image)); publishUserQueue()
    }
    /// Insert a track at the front of the user queue (plays right after the current one).
    fun playNextInQueue(contextUri: String, uri: String, uid: String, absIndex: Int,
                        title: String, artist: String, image: String) {
        userQueue.add(0, QItem(contextUri, uri, uid, absIndex, title, artist, image)); publishUserQueue()
    }
    fun removeFromQueue(index: Int) {
        synchronized(userQueue) { if (index in userQueue.indices) userQueue.removeAt(index) }; publishUserQueue()
    }
    /// Reorder within the user queue (move up/down in the Queue screen).
    fun moveInQueue(from: Int, to: Int) {
        synchronized(userQueue) {
            if (from in userQueue.indices && to in userQueue.indices && from != to)
                userQueue.add(to, userQueue.removeAt(from))
        }
        publishUserQueue()
    }
    fun clearQueue() { userQueue.clear(); publishUserQueue() }
    @Volatile private var playingFromQueue = false

    // Resolve a context at a specific ABSOLUTE track index to its Widevine CDN url.
    // Spotify only honours skip_to.track_index (track_uri/track_uid is rejected as
    // command_not_allowed), so we skip by index; matchUri is used afterwards purely
    // to verify parseState landed on the right song.
    fun resolve(contextUri: String, trackIndex: Int, trackUid: String, trackUri: String?,
                expectTitle: String?, cb: (Resolved?) -> Unit) {
        val cid = connId ?: return cb(null)
        // Single-shot guard: exactly one of {dealer response, timeout, send-failure}
        // may fire cb — the WS listener thread and the timeout/send paths race.
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeout = Runnable {
            if (done.compareAndSet(false, true)) {
                pendingState = null
                Log.e(TAG, "resolve timeout — no dealer response in 8s")
                cb(null)
            }
        }
        pendingState = { state ->
            if (done.compareAndSet(false, true)) {
                pendingState = null
                mainHandler.removeCallbacks(timeout)
                try { cb(parseState(state, trackUid, trackUri, expectTitle)) } catch (e: Exception) { Log.e(TAG, "parse: $e"); cb(null) }
            }
        }
        // No response within 8s (non-200, no dealer file_ids_mp4 message, dropped
        // socket) → clear pending + cb(null) so the UI recovers / auto-advances.
        mainHandler.postDelayed(timeout, 8000L)
        val options = JSONObject().put("license", "premium")
        // Target the exact track: uid (authoritative) + uri + index together, exactly
        // as Spotify's own client does. Only when none is available (single track) do
        // we omit skip_to.
        if (trackUid.isNotEmpty() || !trackUri.isNullOrEmpty() || trackIndex > 0) {
            val skip = JSONObject().put("track_index", trackIndex.coerceAtLeast(0))
            if (trackUid.isNotEmpty()) skip.put("track_uid", trackUid)
            if (!trackUri.isNullOrEmpty()) skip.put("track_uri", trackUri)
            options.put("skip_to", skip)
        }
        val cmd = JSONObject().put("command", JSONObject()
            .put("context", JSONObject().put("uri", contextUri).put("url", "context://$contextUri"))
            .put("options", options)
            .put("play_origin", JSONObject().put("feature_identifier", "harmony").put("feature_version", "4.82.0"))
            .put("logging_params", JSONObject().put("command_id", randomHex(16)))
            .put("endpoint", "play"))
        // connect-state rejects a command that arrives while the device is mid-
        // transition (403 command_not_allowed). Retry a few times with a short
        // delay so rapid skips / play-from-detail don't stall on "Loading…".
        // Async (enqueue + scheduled retry) so we NEVER block the executor — a
        // blocking sleep-retry here would stall all other playback ops.
        val bodyStr = cmd.toString()
        fun fail() {
            if (done.compareAndSet(false, true)) {
                pendingState = null
                mainHandler.removeCallbacks(timeout)
                cb(null)
            }
        }
        fun send(attempt: Int) {
            if (done.get()) return
            val req = headers(Request.Builder()
                .url("$SPC/connect-state/v1/player/command/from/$deviceId/to/$deviceId"),
                mapOf("x-spotify-connection-id" to cid))
                .post(bodyStr.toRequestBody(JSON)).build()
            ok.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    Log.e(TAG, "play cmd fail: $e"); fail()
                }
                override fun onResponse(call: Call, response: Response) {
                    val code = response.use { r ->
                        val c = r.code
                        if (c != 200) Log.d(TAG, "play cmd: $c ${r.body?.string()?.take(140)}")
                        else Log.d(TAG, "play cmd: 200")
                        c
                    }
                    when {
                        // 200 → wait for the dealer state message (or the 8s timeout).
                        code == 200 -> {}
                        code == 401 -> { authFailed(); fail() }
                        // 404 DEVICE_NOT_FOUND: Spotify expires the device
                        // registration server-side after inactivity, but our dealer
                        // socket stays open (connId non-null) so onConnect never
                        // re-registers. Re-register on THIS live connection, then
                        // retry the command — this self-heals the "works at launch,
                        // dead after idle, every track skips as Unavailable" bug.
                        code == 404 && attempt < 2 -> {
                            Log.d(TAG, "device not found — re-registering then retrying")
                            registerDevice { ok ->
                                mainHandler.postDelayed({ send(attempt + 1) }, if (ok) 250L else 600L)
                            }
                        }
                        code == 403 && attempt < 2 ->
                            mainHandler.postDelayed({ send(attempt + 1) }, 300L)
                        else -> fail()   // retries exhausted
                    }
                }
            })
        }
        send(0)
    }

    // Resolve the track we actually asked for out of the state-machine window.
    //
    // The window's tracks[] objects carry NO uri/uid — but the state_machine's
    // states[] array does: each state has `track` (an index into tracks[]) and
    // `track_uid` (the playlist-item uid we sent in skip_to). So the authoritative,
    // spelling-proof way to find our track is: look up the state whose track_uid ==
    // the uid we requested, then resolve tracks[state.track]. This is exactly the
    // uid Pathfinder gives us per playlist item, echoed back mapped to the right
    // track object — it lands the exact song every time and handles duplicate
    // tracks (each occurrence has its own uid). Verified on-device across Ustad.
    //
    // Fallbacks, only if the uid isn't in states[] (shouldn't happen for a real
    // playlist item): title-match within the window (tolerant of transliteration),
    // then the first track that has a playable Widevine manifest. The command
    // succeeded, so every track here is a real track from THIS context — never
    // autoplay filler. Returns null only when nothing in the window is playable,
    // so the caller auto-skips (as Spotify greys out region-restricted tracks).
    private fun parseState(state: JSONObject, wantUid: String?, wantUri: String?, expectTitle: String?): Resolved? {
        val payloads = state.optJSONArray("payloads") ?: return null
        for (i in 0 until payloads.length()) {
            val sm = payloads.getJSONObject(i).optJSONObject("state_machine") ?: continue
            val tracks = sm.optJSONArray("tracks") ?: continue
            if (tracks.length() == 0) continue
            val names = ArrayList<String>()
            for (t in 0 until tracks.length())
                names.add(tracks.getJSONObject(t).optJSONObject("metadata")?.optString("name") ?: "")

            // Priority 1 — uid map from states[]: the exact track we asked for.
            var uidIdx = -1
            if (!wantUid.isNullOrEmpty()) {
                val states = sm.optJSONArray("states")
                if (states != null) {
                    for (s in 0 until states.length()) {
                        val st = states.getJSONObject(s)
                        if (st.optString("track_uid") == wantUid) {
                            val ti = st.optInt("track", -1)
                            if (ti in 0 until tracks.length()) { uidIdx = ti; break }
                        }
                    }
                }
            }
            // Priority 2 — title match (transliteration-tolerant) if uid not found.
            var matchIdx = -1
            if (uidIdx < 0 && !expectTitle.isNullOrEmpty())
                for (t in names.indices) if (titleMatch(names[t], expectTitle)) { matchIdx = t; break }

            val pick = if (uidIdx >= 0) uidIdx else matchIdx
            Log.d(TAG, "want uid=$wantUid title='${expectTitle ?: "?"}' window=$names uidIdx=$uidIdx titleIdx=$matchIdx")
            if (pick >= 0) resolveTrack(tracks.getJSONObject(pick))?.let { return it }

            // Priority 3 — first track with a playable manifest. ONLY for a real
            // multi-track context (playlist/album), where the window holds genuine
            // neighbours. For a single-track context (search/top-result tap) the
            // window is seeded with autoplay RADIO after the requested track, so
            // "first playable" would play a random filler song — the exact bug.
            // Return null instead so the caller stops / skips rather than guessing.
            if (trackCount > 1)
                for (t in 0 until tracks.length()) resolveTrack(tracks.getJSONObject(t))?.let { return it }
            return null
        }
        return null
    }

    // Loose title equality that tolerates punctuation, case, " - Live"/version
    // suffixes and spacing, but not different songs.
    private fun titleMatch(a: String, b: String): Boolean {
        val na = normTitle(a); val nb = normTitle(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length >= 8 && (na.startsWith(nb.take(12)) || nb.startsWith(na.take(12)))) return true
        // Token overlap for transliteration variants of the SAME song. Require a
        // high ratio AND at least one distinctive shared word (>=5 chars) so we
        // don't match two different songs that merely share short common words.
        val ta = na.chunkedWords(); val tb = nb.chunkedWords()
        if (ta.isEmpty() || tb.isEmpty()) return false
        val shared = ta.intersect(tb)
        val ratio = shared.size.toDouble() / minOf(ta.size, tb.size)
        return ratio >= 0.6 && shared.any { it.length >= 5 }
    }
    private fun normTitle(s: String) = s.lowercase()
        .replace(Regex("[\\(\\[].*?[\\)\\]]"), " ")      // drop (feat…) [live]
        .replace(Regex(" - .*$"), " ")                   // drop " - Live/Remastered"
        .replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), "")  // keep every script, not just Latin
        .replace(Regex("\\s+"), " ").trim()
    private fun String.chunkedWords() = split(" ").filter { it.length >= 3 }.toSet()

    private fun resolveTrack(track: JSONObject): Resolved? {
        val manifest = track.optJSONObject("manifest") ?: return null
        val files = manifest.optJSONArray("file_ids_mp4") ?: return null
        if (files.length() == 0) return null
        val fid = files.getJSONObject(0).optString("file_id")
        val fmt = files.getJSONObject(0).optInt("format", 10)
        val meta = track.optJSONObject("metadata") ?: JSONObject()
        val title = meta.optString("name")
        val artist = meta.optJSONArray("authors")?.optJSONObject(0)?.optString("name") ?: ""
        val dur = meta.optLong("duration").toInt()
        val cdn = storageResolve(fid, fmt) ?: return null
        return Resolved(cdn, title, artist, dur)
    }

    private fun storageResolve(fileId: String, fmt: Int = 10): String? {
        val req = headers(Request.Builder().url(
            "$SPC/storage-resolve/v2/files/audio/interactive/$fmt/$fileId?version=10000000&product=9&platform=39&alt=json")).build()
        ok.newCall(req).execute().use { r ->
            if (r.code == 401) { authFailed(); return null }
            if (!r.isSuccessful) return null
            val bodyStr = r.body?.string() ?: run { Log.e(TAG, "storageResolve: empty body"); return null }
            val j = JSONObject(bodyStr)
            return j.optJSONArray("cdnurl")?.optString(0)
        }
    }

    // Widevine service certificate (privacy mode) — the web player fetches this
    // and setServerCertificate()s it before asking for keys. Without it the
    // license keys don't apply, so audio stays silent even though it "plays".
    @Volatile private var serviceCert: ByteArray? = null

    // --- Widevine license: challenges go to Spotify's endpoint ---
    @UnstableApi
    private val drmCallback = object : MediaDrmCallback {
        override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray {
            val url = request.defaultUrl + "&signedRequest=" + String(request.data)
            Log.d(TAG, "PROVISION req -> $url")
            ok.newCall(Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build())
                .execute().use {
                    Log.d(TAG, "provision resp ${it.code}")
                    val body = it.body ?: throw java.io.IOException("provision: empty body (${it.code})")
                    return body.bytes()
                }
        }
        override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
            val req = headers(Request.Builder().url(WV_LICENSE))
                .post(request.data.toRequestBody(null)).build()
            ok.newCall(req).execute().use {
                if (!it.isSuccessful) {
                    // Never hand an error body to the CDM as a license.
                    if (it.code == 401) authFailed()
                    throw java.io.IOException("widevine license: HTTP ${it.code}")
                }
                val body = it.body ?: throw java.io.IOException("widevine license: empty body (${it.code})")
                val bytes = body.bytes()
                Log.d(TAG, "LICENSE req=${request.data.size} resp=${it.code} len=${bytes.size}")
                return bytes
            }
        }
    }

    @UnstableApi
    private val drmProvider = ExoMediaDrm.Provider { uuid ->
        val drm = FrameworkMediaDrm.newInstance(uuid)
        serviceCert?.let {
            try { drm.setPropertyByteArray("serviceCertificate", it); Log.d(TAG, "service cert set ${it.size}") }
            catch (e: Exception) { Log.e(TAG, "set serviceCertificate failed: $e") }
        }
        drm
    }

    @Volatile private var exo: ExoPlayer? = null
    /// The underlying ExoPlayer, for the foreground MediaSessionService to wrap
    /// in a MediaSession (lockscreen/notification controls). Null until init().
    val player: ExoPlayer? get() = exo
    /// Fired on the main thread right after the ExoPlayer is created, so the
    /// PlaybackService can build its MediaSession as soon as the player exists.
    @Volatile var onPlayerReady: ((ExoPlayer) -> Unit)? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile var onState: ((playing: Boolean, posMs: Int, durMs: Int, title: String, artist: String) -> Unit)? = null

    @UnstableApi
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        if (exo != null) return
        bg.execute { fetchServiceCert() }
        // Build synchronously if already on the main thread (e.g. the service's
        // onCreate), so player is available immediately; otherwise hop to main.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) buildPlayer(ctx)
        else main.post { buildPlayer(ctx) }
    }

    @UnstableApi
    private fun buildPlayer(ctx: Context) {
        if (exo != null) return
        run {
            val drmManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, drmProvider)
                .setMultiSession(true).build(drmCallback)
            val mediaSourceFactory = ProgressiveMediaSource.Factory(DefaultHttpDataSource.Factory())
                .setDrmSessionManagerProvider { drmManager }
            val p = ExoPlayer.Builder(ctx).setMediaSourceFactory(mediaSourceFactory).build()
            p.setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build(), true)
            // Hold a CPU + WiFi wakelock WHILE playing (released when paused), so
            // playback doesn't die a few minutes after the screen turns off and
            // the buffer drains — the classic "stops after a while" bug. Needs
            // WAKE_LOCK (declared). ExoPlayer manages acquire/release by play state.
            p.setWakeMode(C.WAKE_MODE_NETWORK)
            // Keep retrying transient network drops instead of stopping (e.g. when
            // the radio briefly sleeps on a flaky connection).
            p.setHandleAudioBecomingNoisy(true)
            p.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onDrmKeysLoaded(et: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime) {
                    Log.d(TAG, "DRM keys LOADED")
                }
                override fun onDrmSessionManagerError(et: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, e: Exception) {
                    Log.e(TAG, "DRM session error: $e")
                }
                override fun onAudioSinkError(et: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, e: Exception) {
                    Log.e(TAG, "audio sink error: $e")
                }
            })
            p.addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
                    Log.e(TAG, "player error: ${e.errorCodeName} ${e.message}")
                }
                override fun onPlaybackStateChanged(s: Int) {
                    Log.d(TAG, "playbackState=$s")
                    if (s == androidx.media3.common.Player.STATE_ENDED && curContext != null) {
                        Log.d(TAG, "track ended → auto-advancing")
                        next()
                    }
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    Log.d(TAG, "isPlaying=$isPlaying"); pushWidget(isPlaying)
                }
            })
            exo = p
            main.post(ticker)
            onPlayerReady?.invoke(p)
        }
    }

    private fun fetchServiceCert() {
        try {
            val a = auth ?: return
            val req = Request.Builder().url(WV_CERT)
                .header("authorization", a.bearer).header("client-token", a.clientToken).build()
            ok.newCall(req).execute().use {
                val body = it.body
                if (it.isSuccessful && body != null) { serviceCert = body.bytes(); Log.d(TAG, "fetched service cert ${serviceCert?.size}") }
                else Log.e(TAG, "fetchServiceCert: ${it.code} empty/failed")
            }
        } catch (e: Exception) { Log.e(TAG, "fetchServiceCert: $e") }
    }

    // Written on the resolve callback thread, read on the main ticker → @Volatile.
    @Volatile private var curTitle = ""; @Volatile private var curArtist = ""
    @Volatile private var curArt = ""

    // --- home-screen control widget (ControlWidget) ---
    // App context kept so the engine can refresh the widget from any thread,
    // even with no Activity alive. Artwork is fetched once per URL and cached.
    @Volatile private var appCtx: Context? = null
    @Volatile private var artUrlCached = ""
    @Volatile private var artBmp: android.graphics.Bitmap? = null

    /// Redraw the widget with the engine's current state (called by the widget
    /// provider on placement / button taps). Reads ExoPlayer state on main.
    @UnstableApi
    fun refreshWidget(ctx: Context) {
        appCtx = ctx.applicationContext
        main.post { pushWidget(exo?.isPlaying ?: false) }
    }

    // Push current now-playing + play state to the widget. MUST be called on the
    // main thread (reads ExoPlayer). Renders instantly with the cached cover,
    // then fetches a new cover off-thread if the artwork URL changed.
    private fun pushWidget(playing: Boolean) {
        val ctx = appCtx ?: return
        val title = curTitle; val artist = curArtist; val art = curArt
        ControlWidget.render(ctx, title, artist, playing, artBmp)
        if (art.isNotEmpty() && art != artUrlCached) {
            bg.execute {
                try {
                    val bytes = ok.newCall(Request.Builder().url(art).build())
                        .execute().use { it.body?.bytes() }
                    if (bytes != null) {
                        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            artBmp = bmp; artUrlCached = art
                            ControlWidget.render(ctx, title, artist, playing, bmp)
                        }
                    }
                } catch (e: Exception) { Log.e(TAG, "widget art: $e") }
            }
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            exo?.let { p ->
                onState?.invoke(p.isPlaying, p.currentPosition.toInt(),
                    (if (p.duration > 0) p.duration else 0).toInt(), curTitle, curArtist)
            }
            main.postDelayed(this, 500)
        }
    }

    // Start playback of a FULL context the UI already fetched. uris/meta are the
    // complete ordered track list (what the user sees); we resolve each exactly by
    // URI and drive the queue + next/prev from this list. Safe from any thread.
    @UnstableApi
    fun playContext(ctx: Context, contextUri: String, uris: List<String>,
                    meta: List<Pair<String, String>>, absIndices: List<Int>,
                    uids: List<String>, playable: List<Boolean>, images: List<String>, startIndex: Int = 0) {
        init(ctx)
        active = true
        curContext = contextUri
        ctxUris = uris; ctxMeta = meta; ctxAbs = absIndices; ctxUids = uids
        ctxPlayable = playable; ctxImages = images; trackCount = uris.size
        // If the user starts on a restricted track, begin at the next playable one.
        var s = startIndex.coerceIn(0, (uris.size - 1).coerceAtLeast(0))
        while (s < uris.size && ctxPlayable.getOrNull(s) == false) s++
        if (s >= uris.size) s = startIndex.coerceAtLeast(0)
        playIndex(s)
    }

    // A bare context (playlist/album/artist URI) with no fetched track list —
    // e.g. the empty-cards fallback in playCards. Spotify owns the ordering and
    // auto-advances through the real context. NOT for a lone track URI (that
    // seeds autoplay radio — use playSingleTrack).
    @UnstableApi
    fun playContext(ctx: Context, contextUri: String, startIndex: Int = 0) {
        init(ctx)
        active = true
        curContext = contextUri
        ctxUris = emptyList(); ctxMeta = emptyList(); ctxAbs = emptyList(); ctxUids = emptyList()
        ctxPlayable = emptyList(); ctxImages = emptyList(); trackCount = 0
        // This context carries no display list, so playIndex won't publish a queue.
        // Clear any stale "Up Next" left by a previous playlist/album so a leftover
        // row can't be tapped and resolve the wrong track against this context.
        main.post { onQueue?.invoke(emptyList(), 0) }
        playIndex(startIndex)
    }

    // A single track tapped with NO surrounding list (a search result, a top
    // result, a lone track card). We model it as a ONE-ITEM context so that:
    //   * resolve targets the exact track (skip_to.track_uri lands THIS song), and
    //   * auto-advance STOPS when it ends (trackCount == 1) instead of falling
    //     into Spotify's single-track autoplay radio.
    // Passing a bare `spotify:track:…` URI as a play *context* seeds radio, so
    // after the tapped song the engine used to keep pulling random tracks — the
    // "playing from Search plays random songs" bug. Our own 1-item list makes
    // next() stop (or honour repeat / the user queue) rather than fetch radio.
    @UnstableApi
    fun playSingleTrack(ctx: Context, uri: String, title: String = "",
                        artist: String = "", image: String = "") {
        init(ctx)
        active = true
        curContext = uri
        ctxUris = listOf(uri)
        ctxMeta = listOf(title to artist)
        ctxAbs = listOf(0)
        ctxUids = listOf("")
        ctxPlayable = listOf(true)
        ctxImages = listOf(image)
        trackCount = 1
        playIndex(0)
    }

    @Volatile private var skipGuard = 0

    // Build a MediaItem that carries title/artist/artwork so the foreground
    // MediaSession notification and lockscreen show the real song metadata.
    private fun mediaItemFor(r: Resolved, image: String): MediaItem {
        val md = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(r.title).setArtist(r.artist)
        if (image.isNotBlank()) runCatching { md.setArtworkUri(android.net.Uri.parse(image)) }
        return MediaItem.Builder().setUri(r.cdnUrl).setMediaMetadata(md.build()).build()
    }

    // Resolve a target (by uid/uri inside its context) and start playback with
    // metadata. onNull is invoked when the track isn't playable so the caller
    // decides how to skip (context auto-advance vs user-queue drain).
    @UnstableApi
    private fun loadAndPlay(useCtx: String, absIndex: Int, wantUid: String, wantUri: String?,
                            expectTitle: String?, image: String, onNull: () -> Unit) {
        bg.execute {
            if (serviceCert == null) fetchServiceCert()   // init()'s one-shot fetch may have failed
            ensureDealer(playback = true, onFail = {
                // Clear the "Loading…" state, unless an earlier track is still playing.
                main.post { if (exo?.isPlaying != true) { curTitle = "Couldn't connect"; curArtist = "" } }
            }) {
            resolve(useCtx, absIndex, wantUid, wantUri, expectTitle) { r ->
                if (r == null) { onNull(); return@resolve }
                skipGuard = 0
                curTitle = r.title; curArtist = r.artist; curArt = image
                main.post { onTrackResolved?.invoke(r.title, r.artist, image) }
                main.post {
                    val e = exo ?: return@post
                    e.setMediaItem(mediaItemFor(r, image))
                    e.prepare(); e.playWhenReady = true
                    pushWidget(true)   // update the home-screen control widget
                }
            }
            }
        }
    }

    @UnstableApi
    private fun playIndex(index: Int) {
        val ctx = curContext ?: return
        playingFromQueue = false
        curIndex = index.coerceAtLeast(0)
        // Known-restricted track → skip instantly without a network round-trip.
        if (ctxPlayable.getOrNull(curIndex) == false) {
            if (ctxMeta.isNotEmpty()) onQueue?.invoke(ctxMeta, curIndex)
            val n = curIndex + 1
            if (n < trackCount) { playIndex(n); return }
            main.post { curTitle = "Unavailable"; curArtist = ""; exo?.playWhenReady = false }
            return
        }
        val wantUri = ctxUris.getOrNull(curIndex)
        val wantUid = ctxUids.getOrNull(curIndex) ?: ""
        val absIndex = ctxAbs.getOrNull(curIndex) ?: curIndex
        val expectTitle = ctxMeta.getOrNull(curIndex)?.first
        // Resolve EXACTLY the tapped track inside its real playlist context using the
        // playlist-item uid — the authoritative target Spotify's own app uses. No
        // dependence on context ORDERING, and no autoplay-radio substitution (which
        // is what a single-track context does). parseState verifies position 0 is the
        // track we asked for; if not, we auto-skip. Navigation is driven by our list.
        val useCtx = if (wantUri != null && wantUid.isNotEmpty()) ctx else (wantUri ?: ctx)
        // Publish the full queue immediately from our own list — instant and complete.
        if (ctxMeta.isNotEmpty()) onQueue?.invoke(ctxMeta, curIndex)
        loadAndPlay(useCtx, absIndex, wantUid, wantUri, expectTitle,
                    ctxImages.getOrNull(curIndex) ?: "") {
            // This exact track isn't playable (unavailable on free tier / region).
            // Auto-skip forward like Spotify, never substitute. Bounded so a run of
            // dead tracks can't loop.
            Log.e(TAG, "unplayable @ $curIndex ($wantUri) — skipping")
            if (ctxUris.isNotEmpty() && skipGuard < 25) {
                skipGuard++
                val n = curIndex + 1
                if (n < trackCount) playIndex(n)
                else main.post { exo?.playWhenReady = false }
            } else {
                skipGuard = 0
                main.post { curTitle = "Unavailable"; curArtist = "" }
            }
        }
    }

    // Play the next user-queued track (front of the queue). Does NOT change
    // curIndex — when the queue drains, context advance resumes from where it was.
    @UnstableApi
    private fun playQueued() {
        val q = synchronized(userQueue) { if (userQueue.isEmpty()) null else userQueue.removeAt(0) }
        if (q == null) { playingFromQueue = false; next(); return }
        publishUserQueue()
        playingFromQueue = true
        val useCtx = if (q.uri.isNotEmpty() && q.uid.isNotEmpty()) q.contextUri
                     else if (q.uri.isNotEmpty()) q.uri else q.contextUri
        loadAndPlay(useCtx, q.absIndex, q.uid, q.uri.ifEmpty { null }, q.title.ifEmpty { null }, q.image) {
            Log.e(TAG, "queued track unplayable (${q.title}) — skipping")
            playQueued()   // drop it, try the next queued item (or resume context)
        }
    }

    @UnstableApi fun next() {
        if (curContext == null) return
        // User-queued tracks play first (Spotify semantics): drain the queue
        // before continuing the context. repeat-one still re-plays the current.
        if (repeatMode != 2 && synchronized(userQueue) { userQueue.isNotEmpty() }) { playQueued(); return }
        val n = when {
            repeatMode == 2 -> curIndex
            shuffle && trackCount > 0 -> {
                // Reuse one Random; never re-pick the current track (would repeat it).
                // A 1-track context returns trackCount so the n>=trackCount guard
                // below stops it (or repeats) rather than looping the same song.
                if (trackCount <= 1) trackCount
                else { var r = rng.nextInt(trackCount); if (r == curIndex) r = (curIndex + 1) % trackCount; r }
            }
            else -> curIndex + 1
        }
        if (trackCount > 0 && n >= trackCount) {
            if (repeatMode == 1) playIndex(0) else main.post { exo?.playWhenReady = false }
        } else playIndex(n)
    }
    @UnstableApi fun playAbsolute(index: Int) {
        if (curContext != null && (trackCount == 0 || index in 0 until trackCount)) playIndex(index)
    }
    fun toggleShuffle(): Boolean { shuffle = !shuffle; return shuffle }
    fun cycleRepeat(): Int { repeatMode = (repeatMode + 1) % 3; return repeatMode }
    @UnstableApi fun prev() {
        // Spotify behaviour: restart current track if >3s in, else go to previous.
        main.post {
            val pos = exo?.currentPosition ?: 0
            if (pos > 3000) exo?.seekTo(0) else if (curIndex > 0) bg.execute { playIndex(curIndex - 1) }
        }
    }

    @UnstableApi fun playPause() { main.post { exo?.let { it.playWhenReady = !it.playWhenReady } } }
    @UnstableApi fun seekTo(ms: Int) { main.post { exo?.seekTo(ms.toLong()) } }
    // Relative seek (±ms), clamped to the track — used by the notification /
    // lockscreen "skip 15s" buttons. Reads position on the main thread.
    @UnstableApi fun seekBy(deltaMs: Int) {
        main.post {
            val p = exo ?: return@post
            val dur = if (p.duration > 0) p.duration else Long.MAX_VALUE
            p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, dur))
        }
    }

    // Full teardown — called from Activity.onDestroy so the ExoPlayer (and its
    // MediaDrm/codec sessions), the dealer socket, the ticker and all pending
    // handler callbacks are released instead of leaking for the process lifetime.
    @UnstableApi fun release() {
        main.removeCallbacks(ticker)
        mainHandler.removeCallbacksAndMessages(null)
        onState = null; onTrackResolved = null; onQueue = null; onAuthFail = null
        onUserQueue = null; onPlayerReady = null
        userQueue.clear()
        synchronized(dealerWaiters) { dealerWaiters.clear() }
        pendingState = null
        active = false; curContext = null; playingFromQueue = false
        ws?.cancel(); ws = null; connId = null
        main.post { exo?.release(); exo = null }
    }

    private val JSON = "application/json".toMediaTypeOrNull()
    private fun randomHex(n: Int): String {
        val b = ByteArray(n); java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}
