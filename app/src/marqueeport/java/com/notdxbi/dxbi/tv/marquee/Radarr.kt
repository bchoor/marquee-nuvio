package com.notdxbi.dxbi.tv.marquee

import com.notdxbi.dxbi.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Downloads, through your Marquee server. The server holds Radarr's address and key; Marquee never talks
 * to Radarr itself. For a film that isn't in your library, the server lists its indexers' releases as
 * sources on the title page, and OK on one sends that exact release to Radarr's download client. Radarr
 * tracks the download and imports it; the library picks it up from there.
 */
object Radarr {
    private const val ADDON_PREFIX = "radarr."

    private val JSON = "application/json".toMediaType()
    private val http by lazy { MarqueeServer.http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }
    /** A release search asks every indexer live: it can take a minute or more */
    private val slow by lazy { http.newBuilder().readTimeout(150, TimeUnit.SECONDS).build() }
    private val base get() = MarqueeServer.normal(MarqueeServer.address)

    /** Downloads need a Marquee server with Radarr set up; the Play build has no Download button */
    val enabled get() = !BuildConfig.PLAY && Prefs.ready && MarqueeServer.connected && MarqueeServer.has("radarr")

    class NotInCache : Exception("the search expired")
    /** The server doesn't have this call (an older server): the feature stays hidden */
    class Unsupported : Exception("your Marquee server can't do this yet")

    private suspend fun call(path: String, method: String = "GET", body: JSONObject? = null, long: Boolean = false): Any =
        withContext(Dispatchers.IO) {
            val b = Request.Builder().url(base + path).header("Accept", "application/json")
            val payload = body?.toString()?.toRequestBody(JSON)
            when (method) {
                "POST" -> b.post(payload ?: "{}".toRequestBody(JSON))
                "DELETE" -> b.delete()
            }
            (if (long) slow else http).newCall(b.build()).execute().use { r ->
                val text = r.body?.string().orEmpty().trim()
                val why = try { JSONObject(text).optString("error") } catch (_: Exception) { "" }.trim()
                if (r.code == 404 && path.startsWith("/radarr/grab")) throw NotInCache()
                // a route this server doesn't have answers a bare 404 (no "... not configured" error)
                if ((r.code == 404 || r.code == 405) && why.isEmpty()) throw Unsupported()
                if (!r.isSuccessful) throw ApiError(why.ifEmpty { "your Marquee server answered ${r.code}" })
                if (text.startsWith("[")) JSONArray(text) else JSONObject(text.ifEmpty { "{}" })
            }
        }

    /** Radarr movie id → TMDB id, as learned from the server, so a film's state can be asked for by its id */
    private val tmdbOf = ConcurrentHashMap<Int, Int>()

    /** A film as Radarr knows it: its id there (0 when it isn't added) and whether it has a file */
    class Movie(val id: Int, val tmdb: Int, val hasFile: Boolean, val checked: Boolean = true)

    /** Looks the film up by IMDb id (TMDB finds its TMDB id); null when it can't be found */
    suspend fun lookup(imdb: String): Movie? {
        val tmdb = Tmdb.seedFor(imdb, "movie")?.id?.takeIf { it > 0 } ?: return null
        return movie(tmdb)
    }

    private suspend fun movie(tmdb: Int): Movie {
        val o = try { call("/radarr/movie?tmdb=$tmdb") as JSONObject } catch (_: Unsupported) { return Movie(0, tmdb, false, checked = false) }
        val id = o.optInt("movieId")
        if (id > 0) tmdbOf[id] = tmdb
        return Movie(id, tmdb, o.optBoolean("hasFile"))
    }

    suspend fun hasFile(movieId: Int): Boolean = tmdbOf[movieId]?.let { movie(it).hasFile } ?: false

    /** What's downloading now: movie id → film title (for the "ready to watch" note) */
    suspend fun queuedTitles(): Map<Int, String> = queue().associate { it.optInt("movieId") to it.optString("title") }

    private suspend fun queue(): List<JSONObject> =
        (call("/radarr/queue") as JSONObject).optJSONArray("queue").objects().filter { it.optInt("movieId") > 0 }
            .onEach { q -> q.optInt("tmdb").takeIf { it > 0 }?.let { tmdbOf[q.optInt("movieId")] = it } }

    /**
     * The film's releases from every indexer, as sources; the server adds the film to Radarr unmonitored
     * first when it isn't there (nothing downloads). Returns Radarr's id for the film with them.
     */
    suspend fun releases(tmdb: Int): Pair<Int, List<Source>> {
        val o = call("/radarr/releases?tmdb=$tmdb", long = true) as JSONObject
        val id = o.optInt("movieId")
        if (id > 0) tmdbOf[id] = tmdb
        val list = o.optJSONArray("releases").objects()
            .filter { it.optBoolean("downloadAllowed", true) }
            .filter { r -> r.optJSONArray("rejections").strings().none { it.contains("wrong movie", true) || it.contains("unknown movie", true) } }
            .map { source(it) }
        return id to list
    }

    /** One release written out the way add-ons describe their streams, so the same ranking, cards and filters read it */
    private fun source(r: JSONObject): Source {
        val indexer = r.optString("indexer").ifEmpty { "Indexer" }
        val addon = Addon("radarr://${r.optInt("indexerId")}", JSONObject().put("id", ADDON_PREFIX + r.optInt("indexerId")).put("name", indexer))
        val size = r.optLong("size").takeIf { it > 0 }?.let { "%.2f GB".format(it / 1e9) }.orEmpty()
        val title = r.optString("title")
        val json = JSONObject()
            .put("name", indexer)
            .put("title", listOf(title, size).filter { it.isNotEmpty() }.joinToString("\n"))
            .put("behaviorHints", JSONObject().put("filename", title))
            .put("radarr", JSONObject()
                .put("guid", r.optString("guid"))
                .put("indexerId", r.optInt("indexerId"))
                .put("protocol", r.optString("protocol"))
                .put("seeders", if (r.has("seeders") && !r.isNull("seeders")) r.optInt("seeders") else -1))
        return Source(addon, json)
    }

    fun isRelease(s: Source) = s.addon.id.startsWith(ADDON_PREFIX) || s.json.has("push")
    fun protocol(s: Source) = s.json.optJSONObject("radarr")?.optString("protocol").orEmpty()

    private val HASH = Regex("""(?<![0-9a-fA-F])([0-9a-fA-F]{40})(?![0-9a-fA-F])""")

    /** A torrent's info hash: the add-on's own field, else the one in a debrid link (Torrentio's /resolve/…/<hash>/…) */
    fun hash(s: Source): String? =
        s.json.optString("infoHash").takeIf { it.length == 40 }?.lowercase()
            ?: s.url.takeIf { "/resolve/" in it }?.let { HASH.find(it.substringAfter("/resolve/")) }?.groupValues?.get(1)?.lowercase()

    /**
     * An add-on's torrent stream (Torrentio) as a release Radarr can take at once: no indexer search, the
     * magnet goes to the torrent download client. The card stays the add-on's, so it ranks, filters and
     * reads as on the play list.
     */
    fun fromStream(s: Source): Source? {
        val h = hash(s) ?: return null
        val text = s.json.optString("title").ifEmpty { s.json.optString("description") }
        // the torrent's name is the first line; a pack's file name follows on the next
        val name = text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("👤") && !it.startsWith("💾") }
            ?.ifEmpty { null } ?: s.fileName.ifEmpty { return null }
        val magnet = "magnet:?xt=urn:btih:$h&dn=" + java.net.URLEncoder.encode(name, "UTF-8")
        val json = JSONObject(s.json.toString()).put("push", JSONObject().put("title", name).put("magnet", magnet))
        return Source(s.addon, json)
    }

    /** Hands an add-on's torrent straight to Radarr's torrent client, through the server; returns the client's name */
    suspend fun push(movieId: Int, s: Source): String {
        val p = s.json.optJSONObject("push") ?: throw ApiError("not a torrent")
        val r = call("/radarr/push", "POST", JSONObject().put("movieId", movieId).put("title", p.optString("title")).put("magnet", p.optString("magnet")).put("indexer", s.addon.name)) as JSONObject
        return r.optString("client").ifEmpty { "your download client" }
    }

    /** Sends that exact release to Radarr's download client; returns the client's name */
    suspend fun grab(movieId: Int, s: Source): String {
        val r = s.json.optJSONObject("radarr") ?: throw ApiError("not a Radarr release")
        val o = call("/radarr/grab", "POST", JSONObject().put("movieId", movieId).put("guid", r.optString("guid")).put("indexerId", r.optInt("indexerId")).put("protocol", r.optString("protocol"))) as JSONObject
        return o.optString("client").ifEmpty { "your download client" }
    }

    /** Takes back a film the server added only to list its releases (no files yet, so none are touched) */
    suspend fun remove(id: Int) { try { call("/radarr/movie/$id", "DELETE") } catch (_: Unsupported) {} }

    // ---- films sent from this TV: only these are ever asked about (Bikram: no calls for every film) ----
    private fun sentList() = try { JSONObject(Prefs.text("radarr_sent").ifEmpty { "{}" }) } catch (_: Exception) { JSONObject() }
    /** The Radarr id of a film sent from this TV, or 0 */
    fun sentId(imdb: String) = sentList().optInt(imdb)
    fun markSent(imdb: String, movieId: Int) = Prefs.setText("radarr_sent", sentList().put(imdb, movieId).toString())
    fun forget(imdb: String) = Prefs.setText("radarr_sent", sentList().apply { remove(imdb) }.toString())

    /**
     * Where a sent film is: "Downloading 42% · 12 min left · rdt-client", "Queued in NZBGet", "Importing…",
     * or null once it has left the queue. [done] is true when Radarr has the file.
     */
    class Progress(val line: String?, val done: Boolean, val pct: Int = -1)
    suspend fun progress(movieId: Int): Progress {
        val r = queue().firstOrNull { it.optInt("movieId") == movieId }
        if (r == null) {
            val has = try { hasFile(movieId) } catch (_: Exception) { false }
            return Progress(if (has) "✓ Downloaded · ${Emby.serverName} adds it shortly" else null, has)
        }
        val pct = r.optInt("pct").coerceIn(0, 100)
        val left = r.optDouble("left", 0.0)
        val client = r.optString("client")
        val secs = seconds(r.optString("timeLeft"))
        val eta = secs.takeIf { it > 0 }?.let { s ->
            val d = s / 86400; val h = (s % 86400) / 3600; val m = (s % 3600) / 60
            when { d > 0 -> "$d d $h h left"; h > 0 -> "$h h $m min left"; else -> "${maxOf(1, m)} min left" }
        }
        // the client's own speed: its time left is what's left at the speed it's getting now
        val speed = if (secs > 0 && left > 0) { lastSpeed = left / secs; speedName(left / secs) } else null
        var bar = -1
        val line = when (r.optString("state")) {
            "importing" -> "📥 Importing into your library…"
            "warning" -> "⚠ Download stalled in ${client.ifEmpty { "the client" }} · ✕ to stop it"
            "queued" -> "⏳ Queued in ${client.ifEmpty { "the download client" }}"
            else -> { bar = pct; "⬇ " + listOfNotNull("Downloading $pct%", speed, eta, client.ifEmpty { null }).joinToString(" · ") }
        }
        return Progress(line, false, bar)
    }

    /** Radarr's "00:12:34" or "1.02:03:04" as seconds; 0 when there's none */
    private fun seconds(t: String): Long {
        if (t.isEmpty() || t == "null") return 0
        val days = if ('.' in t.substringBefore(':')) t.substringBefore('.').toLongOrNull() ?: 0 else 0
        val hms = if ('.' in t.substringBefore(':')) t.substringAfter('.') else t
        val p = hms.split(':').mapNotNull { it.substringBefore('.').toLongOrNull() }
        return days * 86400L + if (p.size == 3) p[0] * 3600L + p[1] * 60L + p[2] else 0L
    }

    /**
     * Stops a film's download: the server takes it out of Radarr's queue and the download client, and
     * blocklists that release so it isn't picked again. Returns false when nothing was queued.
     */
    suspend fun cancel(movieId: Int): Boolean = (call("/radarr/queue/$movieId", "DELETE") as JSONObject).optBoolean("removed", true)

    /** Deletes the film's files from disk through Radarr (for a redownload); the film stays in Radarr */
    suspend fun dropFiles(movieId: Int) { call("/radarr/files/$movieId", "DELETE") }

    /** The last speed a download ran at on this TV (bytes a second), for the picker's time estimates */
    var lastSpeed: Double
        get() = Prefs.text("dl_speed").toDoubleOrNull() ?: 0.0
        set(v) { if (v > 0) Prefs.setText("dl_speed", v.toLong().toString()) }

    /** "~25 min", "~2 h 10 min": how long [bytes] takes at the last speed seen; "" before any download */
    fun estimate(bytes: Double): String {
        val bps = lastSpeed.takeIf { it > 0 } ?: return ""
        if (bytes <= 0) return ""
        val min = maxOf(1, (bytes / bps / 60).toInt())
        return if (min >= 60) "~${min / 60} h ${min % 60} min" else "~$min min"
    }

    /** Where a release downloads from, as the picker's badge: Usenet, a torrent Real-Debrid has cached, or a slow torrent */
    enum class Kind(val label: String) { USENET("USENET"), CACHED("TORRENT · instant"), TORRENT("TORRENT · slow") }
    fun kind(s: Source): Kind = when {
        protocol(s).equals("usenet", true) -> Kind.USENET
        s.json.has("push") && s.instant -> Kind.CACHED
        else -> Kind.TORRENT
    }

    private val DISC = Regex("""\.(m2ts|iso)\b|\bBDMV\b|\bCOMPLETE[ ._-]?(UHD[ ._-]?)?BLU-?RAY\b|\bBD(25|50|66|100)\b|\bDISC\b|\bFULL[ ._-]?DISC\b""", RegexOption.IGNORE_CASE)
    /** A disc image (BDMV folders, m2ts, ISO): the library and the TV can't play it as one film file */
    fun disc(s: Source) = DISC.containsMatchIn(s.fileName + "\n" + s.json.optString("title"))

    /** 12.4 MB/s, 850 KB/s */
    private fun speedName(bytesPerSec: Double): String = when {
        bytesPerSec >= 1e6 -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / 1e6)
        else -> "${maxOf(1, (bytesPerSec / 1e3).toInt())} KB/s"
    }
}
