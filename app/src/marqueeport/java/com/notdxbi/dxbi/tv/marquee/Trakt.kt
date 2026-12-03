package com.notdxbi.dxbi.tv.marquee

import com.notdxbi.dxbi.tv.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Trakt, called by the app itself, one account per profile. Each profile signs in on each TV with a device
 * code (trakt.tv/activate); its tokens stay on this TV. The Trakt app's client ID and secret are not part of
 * Marquee: the household registers its own Trakt app and enters them once in Settings (a Marquee server, when
 * there is one, passes them on to the other TVs, see [Household]).
 */
object Trakt {
    private val JSON = "application/json".toMediaType()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy { Api.http.newBuilder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build() }

    /** api.trakt.tv, or a stand-in in a debug build's test */
    private val api get() = Prefs.text("test_trakt_api").ifEmpty { "https://api.trakt.tv" }
    private val site get() = Prefs.text("test_trakt_api").ifEmpty { "https://trakt.tv" }

    val clientId get() = Prefs.text("trakt_client_id").trim()
    private val clientSecret get() = Prefs.text("trakt_client_secret").trim()
    /** The Trakt app is set up on this TV: without it Marquee never calls Trakt */
    val available get() = clientId.isNotEmpty() && clientSecret.isNotEmpty()
    val rowsOn get() = Prefs.on("trakt_rows", true)

    /** Sets the household's Trakt app (Settings, or a test); "" clears it */
    fun setApp(id: String, secret: String) {
        Prefs.setText("trakt_client_id", id.trim())
        Prefs.setText("trakt_client_secret", secret.trim())
        Household.changed()
    }

    // ---- Each profile's sign-in, kept on this TV ----

    private class Token(val access: String, val refresh: String, val expires: Long, val user: String)

    private fun tokenKey(profile: String) = "trakt_token:$profile"
    private fun token(profile: String): Token? = Prefs.text(tokenKey(profile)).takeIf { it.isNotEmpty() }?.let {
        try { JSONObject(it).let { o -> Token(o.getString("access"), o.optString("refresh"), o.optLong("expires"), o.optString("user")) } } catch (_: Exception) { null }
    }
    private fun keep(profile: String, t: Token?) = Prefs.setText(tokenKey(profile), t?.let {
        JSONObject().put("access", it.access).put("refresh", it.refresh).put("expires", it.expires).put("user", it.user).toString()
    }.orEmpty())

    /** The current profile is signed in to Trakt on this TV */
    val signedIn get() = available && token(Plugins.profile) != null
    /** Debug logs only: whether [profile] has a sign-in on this TV */
    /** [profile]'s Trakt name; "" when it isn't signed in here */
    fun userOf(profile: String) = if (available) token(profile)?.user.orEmpty() else ""
    fun signedInAs(profile: String) = available && token(profile) != null
    /** The current profile's Trakt name; "" when it isn't signed in here */
    val userName get() = if (available) token(Plugins.profile)?.user.orEmpty() else ""

    /** A profile's Trakt picture ("" = the main profile); "" when none is known */
    fun avatar(profile: String) = Prefs.text("trakt_avatar:$profile")
    /** A profile disconnected from Trakt loses its picture too (the household learns it) */
    fun avatarGone(profile: String) { if (avatar(profile).isNotEmpty()) { Prefs.setText("trakt_avatar:$profile", ""); Household.changed() } }

    private fun fromOAuth(o: JSONObject, user: String = ""): Token? {
        val access = o.optString("access_token").takeIf { it.isNotEmpty() } ?: return null
        val life = o.optLong("expires_in", 7 * 86400L)
        val created = o.optLong("created_at", System.currentTimeMillis() / 1000)
        return Token(access, o.optString("refresh_token"), (created + life) * 1000, user)
    }

    private fun request(path: String, bearer: String? = null) = Request.Builder().url(api + path)
        .header("trakt-api-version", "2").header("trakt-api-key", clientId).header("Content-Type", "application/json")
        .cacheControl(CacheControl.FORCE_NETWORK).apply { bearer?.let { header("Authorization", "Bearer $it") } }

    private class Answer(val code: Int, val body: String)

    private fun send(method: String, path: String, body: JSONObject? = null, bearer: String? = null): Answer {
        val b = request(path, bearer).method(method, body?.toString()?.toRequestBody(JSON) ?: if (method == "GET" || method == "DELETE") null else "{}".toRequestBody(JSON)).build()
        http.newCall(b).execute().use { r -> return Answer(r.code, r.body?.string().orEmpty()) }
    }

    private val refreshing = Mutex()

    /** [profile]'s access token, refreshed first when it runs out within a day (or when [force]) */
    private suspend fun bearer(profile: String, force: Boolean = false): String? = refreshing.withLock {
        val t = token(profile) ?: return null
        if (!force && t.expires - System.currentTimeMillis() > 86_400_000L) return t.access
        if (t.refresh.isEmpty()) return t.access
        val a = try {
            send("POST", "/oauth/token", JSONObject().put("refresh_token", t.refresh).put("client_id", clientId).put("client_secret", clientSecret)
                .put("redirect_uri", "urn:ietf:wg:oauth:2.0:oob").put("grant_type", "refresh_token"))
        } catch (_: Exception) { return t.access }
        when {
            a.code == 200 -> fromOAuth(JSONObject(a.body), t.user)?.also { keep(profile, it) }?.access ?: t.access
            a.code == 400 || a.code == 401 -> { keep(profile, null); null } // refused for good: sign in again
            else -> t.access
        }
    }

    /** A call as [profile]; null when it isn't signed in. A 401 refreshes the token and tries once more */
    private suspend fun user(method: String, path: String, body: JSONObject? = null, profile: String = Plugins.profile): Answer? {
        if (!available) return null
        val b = bearer(profile) ?: return null
        val a = send(method, path, body, b)
        if (a.code != 401) return a
        val again = bearer(profile, force = true) ?: return a
        return send(method, path, body, again)
    }

    // ---- Sign-in (Settings → Trakt) ----

    class Code(val user: String, val url: String, val device: String, val intervalS: Int)

    /** Starts a device-code sign-in for the current profile: the code to enter, and where */
    suspend fun startSignIn(): Code? = if (!available) null else withContext(Dispatchers.IO) {
        try {
            val a = send("POST", "/oauth/device/code", JSONObject().put("client_id", clientId))
            if (a.code != 200) return@withContext null
            JSONObject(a.body).let { Code(it.optString("user_code"), it.optString("verification_url").ifEmpty { "$site/activate" }, it.optString("device_code"), it.optInt("interval", 5).coerceIn(1, 30)) }
                .takeIf { it.user.isNotEmpty() }
        } catch (_: Exception) { null }
    }

    /** One check of a sign-in: "pending", "done", or "stop" (refused, expired or cancelled on trakt.tv) */
    suspend fun pollSignIn(c: Code, profile: String = Plugins.profile): String = withContext(Dispatchers.IO) {
        try {
            val a = send("POST", "/oauth/device/token", JSONObject().put("code", c.device).put("client_id", clientId).put("client_secret", clientSecret))
            when (a.code) {
                200 -> {
                    val t = fromOAuth(JSONObject(a.body)) ?: return@withContext "stop"
                    keep(profile, t)
                    loadAccount(profile)
                    "done"
                }
                400, 429 -> "pending"
                else -> "stop"
            }
        } catch (_: Exception) { "pending" }
    }

    /** Forgets the current profile's sign-in on this TV */
    fun signOut(p: String = Plugins.profile) {
        val t = token(p) ?: return
        keep(p, null)
        scope.launch { try { send("POST", "/oauth/revoke", JSONObject().put("token", t.access).put("client_id", clientId).put("client_secret", clientSecret)) } catch (_: Exception) {} }
    }

    /** Reads [profile]'s Trakt name and picture (/users/settings) */
    private suspend fun loadAccount(profile: String): Boolean {
        val a = try { user("GET", "/users/settings", profile = profile) } catch (_: Exception) { null } ?: return false
        if (a.code != 200) return false
        val u = JSONObject(a.body).optJSONObject("user") ?: return false
        val name = u.optString("name").takeIf { it.isNotEmpty() && it != "null" } ?: u.optString("username")
        val pic = u.optJSONObject("images")?.optJSONObject("avatar")?.optString("full").orEmpty().takeIf { it.startsWith("http") }.orEmpty()
        token(profile)?.let { keep(profile, Token(it.access, it.refresh, it.expires, name.ifEmpty { "Trakt" })) }
        if (pic != avatar(profile)) { Prefs.setText("trakt_avatar:$profile", pic); Household.changed() }
        return true
    }

    /** Re-reads the current profile's account; true when what Settings shows changed */
    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        if (!signedIn) return@withContext false
        val before = userName
        loadAccount(Plugins.profile)
        before != userName
    }

    /** Re-reads the pictures of [profiles] signed in on this TV (the launch picker shows what was kept, so it never waits) */
    fun refreshAvatars(profiles: List<String>) {
        if (!available) return
        scope.launch { for (p in profiles) if (token(p) != null) loadAccount(p) }
    }

    // ---- Home rows ----

    private class Spec(val title: String, val kind: String, val paths: List<Pair<String, String>>, val public: Boolean = false)

    /** The current profile's rows, in order: Watchlist, Recommended Movies and Shows, Trending Movies and Shows */
    suspend fun rows(): List<Row> = if (!available || !rowsOn) emptyList() else withContext(Dispatchers.IO) {
        flush()
        val specs = buildList {
            if (signedIn) {
                add(Spec("Trakt Watchlist", "trakt", listOf("/sync/watchlist/movies?sort=added" to "movie", "/sync/watchlist/shows?sort=added" to "series")))
                add(Spec("Recommended Movies", "movie", listOf("/recommendations/movies?limit=30&ignore_collected=true&ignore_watchlisted=true" to "movie")))
                add(Spec("Recommended Shows", "series", listOf("/recommendations/shows?limit=30&ignore_collected=true&ignore_watchlisted=true" to "series")))
            }
            add(Spec("Trending Movies", "movie", listOf("/movies/trending?limit=30" to "movie"), public = true))
            add(Spec("Trending Shows", "series", listOf("/shows/trending?limit=30" to "series"), public = true))
        }
        coroutineScope {
            specs.map { s -> async {
                val items = s.paths.flatMap { (path, type) -> list(path, type, s.public) }.distinctBy { it.id }
                if (items.isEmpty()) null else Row(s.title, items, kind = s.kind)
            } }.awaitAll().filterNotNull()
        }
    }

    private suspend fun list(path: String, type: String, public: Boolean): List<Item> {
        val a = try { if (public) send("GET", path) else user("GET", path) } catch (_: Exception) { null } ?: return emptyList()
        if (a.code != 200) return emptyList()
        val arr = try { JSONArray(a.body) } catch (_: Exception) { return emptyList() }
        val key = if (type == "series") "show" else "movie"
        return (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val m = e.optJSONObject(key) ?: e
            val tt = m.optJSONObject("ids")?.optString("imdb").orEmpty()
            if (!tt.startsWith("tt")) return@mapNotNull null
            Item(id = tt, type = type, name = m.optString("title"), poster = "https://images.metahub.space/poster/medium/$tt/img",
                background = "https://images.metahub.space/background/medium/$tt/img", description = m.optString("overview").takeIf { it != "null" }.orEmpty(),
                year = m.optInt("year").takeIf { it > 0 }?.toString().orEmpty())
        }.take(40)
    }

    // ---- Changes sent to Trakt, kept until Trakt takes them ----

    /** Waiting sends, each with its profile: a refused or failed one stays here and goes with the next */
    private const val QUEUE = "trakt_queue"
    private val sending = Mutex()

    private fun queue(method: String, path: String, body: JSONObject, profile: String = Plugins.profile) {
        if (!available || token(profile) == null) return
        val q = try { JSONArray(Prefs.text(QUEUE).ifEmpty { "[]" }) } catch (_: Exception) { JSONArray() }
        q.put(JSONObject().put("profile", profile).put("method", method).put("path", path).put("body", body))
        // the newest 100 only
        val list = (0 until q.length()).map { q.getJSONObject(it) }.takeLast(100)
        Prefs.setText(QUEUE, JSONArray(list).toString())
        scope.launch { flush() }
    }

    /** Sends what is waiting, oldest first; stops at the first that fails for now (no network, Trakt busy) */
    suspend fun flush() = sending.withLock {
        while (true) {
            val q = try { JSONArray(Prefs.text(QUEUE).ifEmpty { "[]" }) } catch (_: Exception) { JSONArray() }
            val job = q.optJSONObject(0) ?: return@withLock
            val profile = job.optString("profile")
            val ok = try {
                val a = if (token(profile) == null) null else user(job.optString("method"), job.optString("path"), job.optJSONObject("body"), profile)
                // taken, or refused for good (a title Trakt doesn't know): either way it is done with
                a == null || a.code < 300 || (a.code in 400..499 && a.code != 401 && a.code != 408 && a.code != 429)
            } catch (_: Exception) { false }
            if (!ok) return@withLock
            if (BuildConfig.DEBUG) android.util.Log.i("MarqueeTrakt", "sent ${job.optString("path")} as ${profile.ifEmpty { "main" }}")
            val rest = JSONArray().apply { val now = try { JSONArray(Prefs.text(QUEUE).ifEmpty { "[]" }) } catch (_: Exception) { JSONArray() }
                for (i in 1 until now.length()) put(now.get(i)) }
            Prefs.setText(QUEUE, rest.toString())
        }
    }

    private fun ids(item: Item) = JSONObject().put("ids", JSONObject().put("imdb", item.id.substringBefore(':')))

    private fun episode(videoId: String): Pair<Int, Int>? {
        val parts = videoId.split(':')
        val s = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val e = parts.getOrNull(2)?.toIntOrNull() ?: return null
        return s to e
    }

    /** A film, or a show with one episode, as Trakt's sync bodies take it */
    private fun body(item: Item, videoId: String?): JSONObject? {
        if (item.type == "movie") return JSONObject().put("movies", JSONArray().put(ids(item)))
        val show = ids(item)
        if (videoId != null) {
            val (s, e) = episode(videoId) ?: return null
            show.put("seasons", JSONArray().put(JSONObject().put("number", s).put("episodes", JSONArray().put(JSONObject().put("number", e)))))
        }
        return JSONObject().put("shows", JSONArray().put(show))
    }

    /** My List's + and ✓ also add to and take off the Trakt watchlist */
    fun setWatchlist(item: Item, on: Boolean) {
        if (!item.id.startsWith("tt")) return
        body(item, null)?.let { queue("POST", if (on) "/sync/watchlist" else "/sync/watchlist/remove", it) }
    }

    /** A finished film, or an episode ("tt…:season:episode"), marked watched; [on] false takes the mark off */
    fun watched(item: Item, videoId: String, on: Boolean = true) {
        if (!item.id.startsWith("tt")) return
        val b = body(item, if (item.type == "movie") null else videoId) ?: return
        queue("POST", if (on) "/sync/history" else "/sync/history/remove", b)
        // a watched title has no paused spot left on Trakt
        if (on) WatchState.playbackId(if (item.type == "movie") item.id.substringBefore(':') else videoId)?.let { queue("DELETE", "/sync/playback/$it", JSONObject()) }
    }

    /** The title Trakt was last told is playing (start), so the 5 s reports send it once */
    @Volatile private var started = ""

    /**
     * The player's report to Trakt: "playing" sends /scrobble/start once, "paused" /scrobble/pause and
     * "stopped" /scrobble/stop. The 5 s heartbeat goes to the Marquee server only ([WatchState]).
     * [profile] is the profile that played it (the crash catch-up sends for the one that was on).
     */
    fun playing(item: Item, videoId: String, ms: Long, durationMs: Long, state: String, profile: String = Plugins.profile) {
        if (!item.id.startsWith("tt") || durationMs <= 0) return
        val path = when (state) {
            "playing" -> if (started == "$profile|$videoId") return else "/scrobble/start".also { started = "$profile|$videoId" }
            "paused" -> "/scrobble/pause".also { started = "" }
            "stopped" -> "/scrobble/stop".also { started = "" }
            else -> return
        }
        val b = JSONObject().put("progress", (100.0 * ms / durationMs).coerceIn(0.1, 99.0))
        if (item.type == "movie") b.put("movie", ids(item)) else {
            val (s, e) = episode(videoId) ?: return
            b.put("show", ids(item)).put("episode", JSONObject().put("season", s).put("number", e))
        }
        queue("POST", path, b, profile)
    }

    // ---- Thumbs up / down (Trakt ratings 10 and 1) ----

    /** Thumbs by IMDb id, kept on this TV per profile so they show at once; Trakt's list wins when it answers */
    private var thumbsOf: String? = null
    private val thumbMap = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val thumbs: MutableMap<String, String> get() {
        if (thumbsOf != Plugins.profile) {
            thumbMap.clear()
            try { val o = JSONObject(Prefs.text(thumbsKey()).ifEmpty { "{}" }); o.keys().forEach { k -> thumbMap[k] = o.optString(k) } } catch (_: Exception) {}
            thumbsOf = Plugins.profile
        }
        return thumbMap
    }
    private fun thumbsKey() = if (Plugins.profile.isEmpty()) "thumbs" else "thumbs:${Plugins.profile}"
    private fun saveThumbs() = Prefs.setText(thumbsKey(), JSONObject(thumbs.toMap()).toString())

    /** "up", "down" or "" for a film or a whole show */
    fun thumb(id: String): String = thumbs[id.substringBefore(':')].orEmpty()

    /** Sets thumbs up or down, or clears it (""): here at once, and on Trakt as a rating */
    fun setThumb(item: Item, value: String) {
        val tt = item.id.substringBefore(':')
        if (!tt.startsWith("tt")) return
        if (value.isEmpty()) thumbs.remove(tt) else thumbs[tt] = value
        saveThumbs()
        val one = ids(item).apply { if (value.isNotEmpty()) put("rating", if (value == "up") 10 else 1) }
        val b = JSONObject().put(if (item.type == "movie") "movies" else "shows", JSONArray().put(one))
        queue("POST", if (value.isEmpty()) "/sync/ratings/remove" else "/sync/ratings", b)
    }

    /** Reads the profile's thumbs from Trakt; false when it couldn't */
    suspend fun loadThumbs(): Boolean = withContext(Dispatchers.IO) {
        if (!signedIn) return@withContext false
        val fresh = HashMap<String, String>()
        for (kind in listOf("movies", "shows")) {
            val a = try { user("GET", "/sync/ratings/$kind") } catch (_: Exception) { null }
            if (a == null || a.code != 200) return@withContext false
            val arr = try { JSONArray(a.body) } catch (_: Exception) { return@withContext false }
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val tt = (e.optJSONObject("movie") ?: e.optJSONObject("show"))?.optJSONObject("ids")?.optString("imdb").orEmpty()
                val r = e.optInt("rating")
                if (tt.startsWith("tt") && (r >= 7 || r in 1..4)) fresh[tt] = if (r >= 7) "up" else "down"
            }
        }
        thumbs.let { it.clear(); it.putAll(fresh) }; saveThumbs()
        true
    }

    // ---- Watch state (WatchState.refresh) ----

    class Progress(val playback: List<Triple<String, Float, Long>>, val playbackIds: Map<String, Long>, val watched: Set<String>)

    /** The profile's paused spots (id, 0..1, when) and watched films and episodes; null when Trakt didn't answer */
    suspend fun progress(): Progress? = withContext(Dispatchers.IO) {
        if (!signedIn) return@withContext null
        flush()
        try {
            val spots = mutableListOf<Triple<String, Float, Long>>()
            val pids = HashMap<String, Long>()
            for (kind in listOf("movies", "episodes")) {
                val a = user("GET", "/sync/playback/$kind?limit=200") ?: return@withContext null
                if (a.code != 200) return@withContext null
                val arr = JSONArray(a.body)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optJSONObject("movie")?.optJSONObject("ids")?.optString("imdb")
                        ?: o.optJSONObject("show")?.optJSONObject("ids")?.optString("imdb")?.let { tt ->
                            o.optJSONObject("episode")?.let { "$tt:${it.optInt("season")}:${it.optInt("number")}" }
                        }
                    if (id == null || !id.startsWith("tt")) continue
                    val at = try { java.time.Instant.parse(o.optString("paused_at")).toEpochMilli() } catch (_: Exception) { 0L }
                    spots += Triple(id, (o.optDouble("progress") / 100).toFloat(), at)
                    pids[id] = o.optLong("id")
                }
            }
            val watched = HashSet<String>()
            val m = user("GET", "/sync/watched/movies") ?: return@withContext null
            if (m.code != 200) return@withContext null
            JSONArray(m.body).let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.optJSONObject("movie")?.optJSONObject("ids")?.optString("imdb")?.takeIf { it.startsWith("tt") }?.let(watched::add) }
            // episodes from the history, page by page
            for (page in 1..40) {
                val a = user("GET", "/sync/history/episodes?limit=500&page=$page") ?: return@withContext null
                if (a.code != 200) return@withContext null
                val arr = JSONArray(a.body)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tt = o.optJSONObject("show")?.optJSONObject("ids")?.optString("imdb").orEmpty()
                    val e = o.optJSONObject("episode") ?: continue
                    if (tt.startsWith("tt")) watched += "$tt:${e.optInt("season")}:${e.optInt("number")}"
                }
                if (arr.length() < 500) break
            }
            Progress(spots.sortedByDescending { it.third }, pids, watched)
        } catch (_: Exception) { null }
    }
}
