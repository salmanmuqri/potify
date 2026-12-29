package com.spotifyre

// Native Spotify data layer. Talks to the SAME Pathfinder GraphQL endpoint the
// real Spotify client uses (api-partner.spotify.com/pathfinder/v2/query), with
// the bearer + client-token captured from the signed-in WebView session. This
// replaces the old web-player DOM scraping (the source of the UI jank) with
// clean, typed JSON. Persisted-query hashes + headers were taken from a real
// session capture (research: ~/Downloads/spotify.har).

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// --- UI-facing models ---
data class Img(val url: String)
data class Card(          // a generic shelf/grid/list item
    val uri: String,
    val title: String,
    val subtitle: String,
    val image: String,
    val kind: String,     // track | album | artist | playlist | show | episode
    val ctxIndex: Int = -1, // absolute position within its source context (playlist/album)
    val uid: String = "",   // playlist-item uid — Spotify's authoritative skip_to target
    val playable: Boolean = true // false = COUNTRY_RESTRICTED/unavailable (skip instantly)
)
data class Shelf(val title: String, val items: List<Card>)
data class SearchResults(
    val top: List<Card>,
    val tracks: List<Card>,
    val artists: List<Card>,
    val albums: List<Card>,
    val playlists: List<Card>
)

object SpotifyApi {
    private const val TAG = "spfyre-api"
    private const val PATHFINDER = "https://api-partner.spotify.com/pathfinder/v2/query"
    private val JSON = "application/json;charset=UTF-8".toMediaTypeOrNull()
    private val ok = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    private val bg = Executors.newFixedThreadPool(3)

    // Persisted-query hashes (captured). If Spotify rotates these the call 400s and
    // we surface an empty result rather than crash.
    private const val SHA_SEARCH = "dd4baf2c2759133c5422531bda654eadd8363589991778e0496abb8b9d9a40bc"
    private const val SHA_ALBUM_TRACKS = "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f"
    private const val SHA_ARTIST = "eafb1620d783ece118e72fbfede2b0064483e029d3c1aafafa1c2de0e25a89e7"
    private const val SHA_PLAYLIST = "9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e"
    private const val SHA_HOME = "b15801631eddd11480e2ffff75f2e7e68678c3f2fa4e9893829ee6b7dff1ff0b"

    private const val WEBAPI = "https://api.spotify.com/v1"

    fun ready() = NativeAudio.hasAuth()

    // ---- Web API (for detail track listings): same bearer token ----
    private fun webGet(path: String): JSONObject? {
        val a = NativeAudio.auth ?: return null
        val r = Request.Builder().url("$WEBAPI$path")
            .header("authorization", a.bearer).header("accept", "application/json").build()
        return runCatching {
            ok.newCall(r).execute().use {
                val t = it.body?.string() ?: return null
                if (!it.isSuccessful) { Log.e(TAG, "webGet $path ${it.code}: ${t.take(140)}"); if (it.code == 401) NativeAudio.notifyAuthExpired(); return null }
                JSONObject(t)
            }
        }.getOrNull()
    }

    private fun smallImg(images: JSONArray?): String {
        if (images == null || images.length() == 0) return ""
        // Web API images sorted largest-first; take the last (smallest) that's >=200 else first.
        var best = images.optJSONObject(0)?.optString("url") ?: ""
        for (i in 0 until images.length()) {
            val im = images.getJSONObject(i)
            if (im.optInt("width", 0) in 200..400) best = im.optString("url")
        }
        return best
    }

    // A track node → Card (handles the artists + albumOfTrack cover shape).
    private fun trackCard(d: JSONObject, fallbackImg: String): Card? {
        val uri = d.optString("uri"); val name = d.optString("name")
        if (uri.isEmpty() || name.isEmpty()) return null
        val artists = d.optJSONObject("artists")?.optJSONArray("items")
        val an = (0 until (artists?.length() ?: 0)).joinToString(", ") {
            artists!!.getJSONObject(it).optJSONObject("profile")?.optString("name") ?: "" }.trim(',', ' ')
        val img = imgFrom(d.optJSONObject("albumOfTrack")).ifBlank { fallbackImg }
        return Card(uri, name, an.ifBlank { "" }, img, "track")
    }

    // Playlist tracks via Pathfinder fetchPlaylist (api-partner — NOT rate-limited).
    fun playlistTracks(id: String, cb: (List<Card>) -> Unit) {
        bg.execute {
            // Always invoke cb, even if the JSON shape is unexpected — a thrown
            // JSONException here would otherwise leave the detail screen spinning.
            val out = runCatching {
                val vars = JSONObject().put("uri", "spotify:playlist:$id")
                    .put("offset", 0).put("limit", 100).put("enableWatchFeedEntrypoint", false)
                val root = call("fetchPlaylist", SHA_PLAYLIST, vars)
                val pl = root?.optJSONObject("data")?.optJSONObject("playlistV2")
                val items = pl?.optJSONObject("content")?.optJSONArray("items")
                val list = ArrayList<Card>()
                for (i in 0 until (items?.length() ?: 0)) {
                    val wrap = items!!.getJSONObject(i)
                    val d = (wrap.optJSONObject("itemV2") ?: wrap.optJSONObject("item"))
                        ?.optJSONObject("data") ?: continue
                    if (d.optString("__typename") != "Track") continue
                    // i is the ABSOLUTE position in the playlist context; uid is the
                    // playlist-item id Spotify uses to skip to this exact track.
                    val uid = wrap.optString("uid")
                    val playable = d.optJSONObject("playability")?.optBoolean("playable", true) ?: true
                    trackCard(d, "")?.let { list.add(it.copy(ctxIndex = i, uid = uid, playable = playable)) }
                }
                list as List<Card>
            }.getOrElse { Log.e(TAG, "playlistTracks: $it"); emptyList() }
            cb(out)
        }
    }

    // A single playlist's cover — INCLUDING the auto-generated 2x2 mosaic for
    // user playlists with no custom image. The hidden 1dp WebView never renders
    // those mosaics, so DOM scraping leaves them blank. We resolve via Pathfinder
    // (api-partner), NOT the Web API: api.spotify.com/v1 is rate-limited and 429s
    // on a burst of library covers. fetchPlaylist with limit 1 keeps it tiny.
    // Runs off the main thread; cb fires on a bg thread.
    fun playlistImage(id: String, cb: (String) -> Unit) {
        bg.execute {
            val img = runCatching {
                val vars = JSONObject().put("uri", "spotify:playlist:$id")
                    .put("offset", 0).put("limit", 1).put("enableWatchFeedEntrypoint", false)
                val pl = call("fetchPlaylist", SHA_PLAYLIST, vars)
                    ?.optJSONObject("data")?.optJSONObject("playlistV2")
                val found = imgFrom(pl?.optJSONObject("images")?.optJSONArray("items")?.optJSONObject(0) ?: JSONObject())
                if (found.isEmpty()) Log.d(TAG, "playlistImage $id: null=${pl == null} keys=${pl?.keys()?.asSequence()?.toList()} imagesItems=${pl?.optJSONObject("images")?.optJSONArray("items")?.length()}")
                found
            }.getOrElse { Log.e(TAG, "playlistImage $id: $it"); "" }
            cb(img)
        }
    }

    // Resolve ANY entity's cover (album, artist, track, playlist, show, episode) via
    // Spotify's public oEmbed endpoint. queryAlbumTracks returns no coverArt and the
    // artist overview's avatar shape is unreliable, but oEmbed returns a thumbnail_url
    // for every uri type with no auth and no Pathfinder rate limit — the robust source
    // for the odd blanks (saved albums / followed artists) Pathfinder leaves empty.
    fun oembedImage(uri: String, cb: (String) -> Unit) {
        bg.execute {
            val img = runCatching {
                val req = Request.Builder()
                    .url("https://open.spotify.com/oembed?url=" +
                        java.net.URLEncoder.encode(uri, "UTF-8"))
                    .header("User-Agent", "Mozilla/5.0").get().build()
                ok.newCall(req).execute().use { r ->
                    val body = r.body?.string().orEmpty()
                    if (!r.isSuccessful || body.isEmpty()) return@use ""
                    // thumbnail_url -> 300px art; bump to full-res 640 (ab67…e02 -> …b273)
                    val thumb = JSONObject(body).optString("thumbnail_url", "")
                    thumb.replace("ab67616d00001e02", "ab67616d0000b273")
                }
            }.getOrElse { Log.e(TAG, "oembedImage $uri: $it"); "" }
            cb(img)
        }
    }

    // Album tracks via Pathfinder queryAlbumTracks.
    fun albumTracks(id: String, albumImage: String, cb: (List<Card>) -> Unit) {
        bg.execute {
            val out = runCatching {
                val vars = JSONObject().put("uri", "spotify:album:$id").put("offset", 0).put("limit", 300)
                val root = call("queryAlbumTracks", SHA_ALBUM_TRACKS, vars)
                val items = root?.optJSONObject("data")?.optJSONObject("albumUnion")
                    ?.optJSONObject("tracksV2")?.optJSONArray("items")
                val list = ArrayList<Card>()
                for (i in 0 until (items?.length() ?: 0)) {
                    val d = items!!.getJSONObject(i).optJSONObject("track") ?: continue
                    val playable = d.optJSONObject("playability")?.optBoolean("playable", true) ?: true
                    trackCard(d, albumImage)?.let { list.add(it.copy(ctxIndex = i, playable = playable)) }
                }
                list as List<Card>
            }.getOrElse { Log.e(TAG, "albumTracks: $it"); emptyList() }
            cb(out)
        }
    }

    private fun req(operationName: String, sha: String, variables: JSONObject): Request? {
        val a = NativeAudio.auth ?: return null
        val body = JSONObject()
            .put("operationName", operationName)
            .put("variables", variables)
            .put("extensions", JSONObject().put("persistedQuery",
                JSONObject().put("version", 1).put("sha256Hash", sha)))
        return Request.Builder().url(PATHFINDER)
            .header("authorization", a.bearer)
            .header("client-token", a.clientToken)
            .header("accept", "application/json")
            .header("accept-language", "en")
            .header("app-platform", "WebPlayer")
            .header("spotify-app-version", "896000000")
            .header("content-type", "application/json;charset=UTF-8")
            .header("origin", "https://open.spotify.com")
            .header("referer", "https://open.spotify.com/")
            .header("sec-fetch-dest", "empty")
            .header("sec-fetch-mode", "cors")
            .header("sec-fetch-site", "same-site")
            .header("user-agent",
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36")
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private fun call(operationName: String, sha: String, variables: JSONObject): JSONObject? {
        val r = req(operationName, sha, variables) ?: return null
        return runCatching {
            ok.newCall(r).execute().use {
                val txt = it.body?.string() ?: return null
                if (!it.isSuccessful) { Log.e(TAG, "$operationName ${it.code}: ${txt.take(180)}"); if (it.code == 401) NativeAudio.notifyAuthExpired(); return null }
                JSONObject(txt)
            }
        }.onFailure { Log.e(TAG, "$operationName: $it") }.getOrNull()
    }

    // Pick the smallest image >= 200px (crisp on mobile cards) else the largest.
    private fun pickImage(sources: JSONArray?): String {
        if (sources == null || sources.length() == 0) return ""
        var best = ""; var bestW = -1; var small = ""; var smallW = Int.MAX_VALUE
        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            val w = s.optInt("width", 0); val u = s.optString("url")
            if (u.isEmpty()) continue
            if (w > bestW) { bestW = w; best = u }
            if (w in 200..smallW) { smallW = w; small = u }
        }
        return if (small.isNotEmpty()) small else best
    }

    private fun imgFrom(obj: JSONObject?): String {
        obj ?: return ""
        // coverArt.sources | visualIdentity.image[0].sources | sources
        obj.optJSONObject("coverArt")?.let { return pickImage(it.optJSONArray("sources")) }
        obj.optJSONArray("sources")?.let { return pickImage(it) }
        obj.optJSONObject("avatarImage")?.let { return pickImage(it.optJSONArray("sources")) }
        return ""
    }

    // ---- Search (proven: searchDesktop) ----
    private fun emptyResults() = SearchResults(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    fun search(term: String, cb: (SearchResults) -> Unit) {
        bg.execute {
            // Always invoke cb exactly once — a parse failure must not leave the
            // search UI stuck on its spinner.
            val results = runCatching {
                val vars = JSONObject()
                    .put("searchTerm", term).put("offset", 0).put("limit", 20)
                    .put("numberOfTopResults", 5).put("includeAudiobooks", true)
                    .put("includeArtistHasConcertsField", false)
                    .put("includePreReleases", true).put("includeLocalConcertsField", false)
                    .put("includeAuthors", false)
                val root = call("searchDesktop", SHA_SEARCH, vars)
                val v = root?.optJSONObject("data")?.optJSONObject("searchV2")
                    ?: return@runCatching emptyResults()
                SearchResults(
                    top = parseTop(v.optJSONObject("topResultsV2")),
                    tracks = parseTracks(v.optJSONObject("tracksV2")),
                    artists = parseList(v.optJSONObject("artists"), "artist"),
                    albums = parseList(v.optJSONObject("albumsV2"), "album"),
                    playlists = parseList(v.optJSONObject("playlists"), "playlist")
                )
            }.getOrElse { Log.e(TAG, "search: $it"); emptyResults() }
            cb(results)
        }
    }

    private fun parseTracks(tr: JSONObject?): List<Card> {
        val items = tr?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<Card>()
        for (i in 0 until items.length()) {
            val d = items.getJSONObject(i).optJSONObject("item")?.optJSONObject("data") ?: continue
            if (d.optString("__typename") != "Track") continue
            val artists = d.optJSONObject("artists")?.optJSONArray("items")
            val artistName = (0 until (artists?.length() ?: 0))
                .joinToString(", ") { artists!!.getJSONObject(it).optJSONObject("profile")?.optString("name") ?: "" }
                .trim(',', ' ')
            out.add(Card(
                uri = d.optString("uri"),
                title = d.optString("name"),
                subtitle = artistName,
                image = imgFrom(d.optJSONObject("albumOfTrack")),
                kind = "track"))
        }
        return out
    }

    private fun parseTop(top: JSONObject?): List<Card> {
        val items = top?.optJSONArray("itemsV2") ?: return emptyList()
        val out = ArrayList<Card>()
        for (i in 0 until items.length()) {
            val d = items.getJSONObject(i).optJSONObject("item")?.optJSONObject("data") ?: continue
            out.add(cardFromData(d) ?: continue)
        }
        return out
    }

    // Generic connection{ items[]{ data{} } } used by artists/albumsV2/playlists.
    private fun parseList(conn: JSONObject?, kind: String): List<Card> {
        val items = conn?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<Card>()
        for (i in 0 until items.length()) {
            val obj = items.getJSONObject(i)
            val d = obj.optJSONObject("data") ?: obj
            out.add(cardFromData(d) ?: continue)
        }
        return out
    }

    private fun cardFromData(d: JSONObject): Card? {
        return when (d.optString("__typename")) {
            "Artist" -> Card(d.optString("uri"), d.optJSONObject("profile")?.optString("name") ?: "",
                "Artist", imgFrom(d.optJSONObject("visualIdentity") ?: d), "artist")
            "Album", "AlbumV2" -> Card(d.optString("uri"), d.optString("name"),
                d.optJSONObject("artists")?.optJSONArray("items")?.optJSONObject(0)
                    ?.optJSONObject("profile")?.optString("name") ?: "Album",
                imgFrom(d), "album")
            "Playlist" -> Card(d.optString("uri"), d.optString("name"),
                d.optJSONObject("ownerV2")?.optJSONObject("data")?.optString("name") ?: "Playlist",
                imgFrom(d.optJSONObject("images")?.optJSONArray("items")?.optJSONObject(0) ?: d), "playlist")
            "Track" -> {
                val artists = d.optJSONObject("artists")?.optJSONArray("items")
                val an = (0 until (artists?.length() ?: 0)).joinToString(", ") {
                    artists!!.getJSONObject(it).optJSONObject("profile")?.optString("name") ?: "" }
                Card(d.optString("uri"), d.optString("name"), an.ifBlank { "Track" },
                    imgFrom(d.optJSONObject("albumOfTrack")), "track")
            }
            else -> null
        }
    }
}
