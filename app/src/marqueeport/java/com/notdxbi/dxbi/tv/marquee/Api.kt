package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import com.notdxbi.dxbi.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** An installed add-on: where it lives and what it says it can do */
class Addon(val transportUrl: String, val manifest: JSONObject) {
    val base: String = transportUrl.substringBefore('?').removeSuffix("/manifest.json").removeSuffix("/")
    // (an add-on's own query, such as a configuration, stays on every call)
    private val query: String = transportUrl.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
    val name: String = manifest.optString("name", manifest.optString("id"))
    val id: String = manifest.optString("id")

    /**
     * Where sources are asked for. Torrentio's own settings can cap how many it answers with
     * (limit=N) and hide torrents the debrid service hasn't cached (debridoptions=nodownloadlinks):
     * both are dropped here so every result shows (uncached ones are marked and ranked last)
     */
    fun streamUrl(type: String, id: String): String {
        val u = url("stream", type, id)
        if (!base.contains("torrentio", ignoreCase = true)) return u
        val head = base.substringBeforeLast('/')
        val config = base.substringAfterLast('/')
        if (!config.contains('=')) return u
        val sep = if (config.contains("%7C", true)) Regex("%7C", RegexOption.IGNORE_CASE) else Regex("""\|""")
        val joint = if (config.contains("%7C", true)) "%7C" else "|"
        val comma = if (config.contains("%2C", true)) "%2C" else ","
        val parts = config.split(sep).mapNotNull { part ->
            val key = part.substringBefore('=').substringBefore("%3D").lowercase()
            when (key) {
                "limit" -> null
                "debridoptions" -> {
                    val eq = if (part.contains('=')) "=" else "%3D"
                    val opts = part.substringAfter(eq).split(comma).filter { !it.equals("nodownloadlinks", true) }
                    if (opts.isEmpty()) null else "debridoptions$eq" + opts.joinToString(comma)
                }
                else -> part
            }
        }
        return u.replaceFirst("$head/$config/", "$head/${parts.joinToString(joint)}/")
    }

    fun url(resource: String, type: String, id: String, extra: String = ""): String {
        val enc = URLEncoder.encode(id, "UTF-8").replace("+", "%20").replace("%3A", ":")
        val tail = if (extra.isEmpty()) "" else "/$extra"
        return "$base/$resource/$type/$enc$tail.json$query"
    }

    /** Whether it answers [resource] for this type and id (Stremio's resources, types and idPrefixes) */
    fun supports(resource: String, type: String, id: String): Boolean {
        val resources = manifest.optJSONArray("resources") ?: return false
        for (i in 0 until resources.length()) {
            val r = resources.opt(i)
            val (name, types, prefixes) = when (r) {
                is String -> Triple(r, manifest.optJSONArray("types"), manifest.optJSONArray("idPrefixes"))
                is JSONObject -> Triple(r.optString("name"), r.optJSONArray("types") ?: manifest.optJSONArray("types"), r.optJSONArray("idPrefixes") ?: manifest.optJSONArray("idPrefixes"))
                else -> continue
            }
            if (name != resource) continue
            if (types != null && !types.strings().contains(type)) continue
            if (prefixes != null && prefixes.length() > 0 && prefixes.strings().none { id.startsWith(it) }) continue
            return true
        }
        return false
    }

    /** Catalogs that can be listed with nothing asked (no required genre, search or ids) */
    fun homeCatalogs(): List<Catalog> {
        val list = manifest.optJSONArray("catalogs") ?: return emptyList()
        return list.objects().mapNotNull { c ->
            val extras = c.optJSONArray("extra").objects()
            val required = extras.any { it.optBoolean("isRequired") } || (c.optJSONArray("extraRequired")?.length() ?: 0) > 0
            if (required) null else Catalog(this, c.optString("type"), c.optString("id"), catalogName(c))
        }
    }

    /** A catalog's own name; an add-on that gives none (or a JSON null, read as "null") gets its own name instead */
    private fun catalogName(c: JSONObject): String =
        c.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: name.takeIf { it.isNotBlank() && it != "null" } ?: c.optString("id")

    fun searchCatalogs(): List<Catalog> {
        val list = manifest.optJSONArray("catalogs") ?: return emptyList()
        return list.objects().mapNotNull { c ->
            val extras = c.optJSONArray("extra").objects()
            val search = extras.any { it.optString("name") == "search" } || c.optJSONArray("extraSupported")?.strings()?.contains("search") == true
            val otherRequired = extras.any { it.optBoolean("isRequired") && it.optString("name") != "search" }
            if (search && !otherRequired) Catalog(this, c.optString("type"), c.optString("id"), catalogName(c)) else null
        }
    }
}

class Catalog(val addon: Addon, val type: String, val id: String, val name: String)

/** A title in a row or a search: enough to show its poster and open it */
data class Item(
    val id: String,
    val type: String,
    val name: String,
    val poster: String,
    val background: String,
    val description: String,
    val year: String,
    val progress: Float = 0f,
    val videoId: String = "",
    val subtitle: String = "",
    val rating: String = "",
) {
    companion object {
        fun from(m: JSONObject) = traced("mq.parse") { Item(
            id = m.optString("id", m.optString("imdb_id")),
            type = m.optString("type"),
            name = m.optString("name"),
            poster = m.optString("poster"),
            background = m.optString("background"),
            description = m.optString("description"),
            year = m.optString("releaseInfo", m.optString("year")),
            rating = m.optString("imdbRating").takeIf { it.isNotEmpty() && it != "null" }.orEmpty(),
        ) }
    }
}

/** A row of cards. A data class: [swapIn] redraws a row only when its title, cards or look changed */
data class Row(val title: String, val items: List<Item>, val wide: Boolean = false, val kind: String = "")

/** Stremio's account services and the add-ons' own APIs, called directly: no web page in between */
object Api {
    private const val API = "https://api.strem.io/api"
    private const val LINK = "https://link.stremio.com/api/v2"
    private val JSON = "application/json".toMediaType()

    /** Set up in [init] with a 64 MB disk cache, so Home, title pages and TMDB lists open from the TV first */
    var http: OkHttpClient = base().build()
        private set

    private fun base() = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)

    /**
     * How long a reply may be reused, in seconds, when the server says nothing useful: catalogs 1 h,
     * a title's details 1 day, TMDB lists and lookups 6 h. Sources, subtitles, Trakt and the account are never kept (-1);
     * anything else (0) follows what its server says.
     */
    private fun keepFor(url: okhttp3.HttpUrl): Int {
        val path = url.encodedPath
        return when {
            url.host == "api.themoviedb.org" -> 6 * 3600
            path.contains("/stream/") || path.contains("/subtitles/") -> -1
            url.host.endsWith("trakt.tv") || url.host == "api.strem.io" || url.host.endsWith("stremio.com") -> -1
            // a plugin's rows and episodes change daily (the server keeps its own short cache)
            path.contains("/plugins/") && path.contains("/stremio/") -> -1
            path.contains("/meta/") && path.endsWith(".json") -> 24 * 3600
            path.contains("/catalog/") && path.endsWith(".json") -> 3600
            else -> 0
        }
    }

    private val keep = okhttp3.Interceptor { chain ->
        val req = chain.request()
        val res = chain.proceed(req)
        val secs = keepFor(req.url)
        when {
            secs < 0 -> res.newBuilder().header("Cache-Control", "no-store").build()
            secs > 0 && req.method == "GET" && res.isSuccessful -> res.newBuilder().removeHeader("Pragma").removeHeader("Vary")
                .header("Cache-Control", "public, max-age=$secs").build()
            else -> res
        }
    }

    /** This TV's name as set in its system settings ("Living room TV"), else its model */
    private var tvName = android.os.Build.MODEL.orEmpty()

    /**
     * Calls to marquee-server say which TV and which build they come from (X-Marquee-Client,
     * X-Marquee-Version), so the server's TV list and usage meter name each TV, and which app profile is on
     * (X-Marquee-Profile). No other host gets them.
     */
    private val ours = okhttp3.Interceptor { chain ->
        val req = chain.request()
        val server = MarqueeServer.address.takeIf { it.isNotEmpty() }?.let { MarqueeServer.normal(it).toHttpUrlOrNull()?.host }
        if (server == null || req.url.host != server) chain.proceed(req)
        else chain.proceed(req.newBuilder().header("X-Marquee-Client", tvName).header("X-Marquee-Version", BuildConfig.VERSION_NAME)
            // Settings → Profile: the server answers Trakt and plugins for this profile (none: the main one)
            // (a call that names a profile itself keeps it: the launch picker asks for each one's avatar; "" is the main one)
            .apply { when (val asked = req.header("X-Marquee-Profile")) {
                null -> Plugins.profile.takeIf { it.isNotEmpty() }?.let { header("X-Marquee-Profile", it) }
                "" -> removeHeader("X-Marquee-Profile")
                else -> header("X-Marquee-Profile", asked)
            } }.build())
    }

    private lateinit var prefs: android.content.SharedPreferences
    fun init(context: Context) {
        prefs = context.getSharedPreferences("marquee", Context.MODE_PRIVATE)
        assets = context.applicationContext.assets
        val named = try { android.provider.Settings.Global.getString(context.contentResolver, "device_name") } catch (_: Exception) { null }
        // headers carry printable ASCII only
        tvName = (named ?: tvName).filter { it in ' '..'~' }.trim().take(40).ifEmpty { "Marquee TV" }
        http = base().cache(okhttp3.Cache(java.io.File(context.cacheDir, "http"), 64L * 1024 * 1024))
            .addInterceptor(ours).addNetworkInterceptor(keep).build()
    }

    var authKey: String?
        get() = prefs.getString("authKey", null)
        set(v) { prefs.edit().putString("authKey", v).apply() }

    /**
     * One add-on answer, fetched and turned into what the page shows off the main thread, so the main thread only
     * draws (CLAUDE.md, "Smooth lists"). Every add-on call goes through here; [parse] never touches a view.
     */
    suspend fun <T> read(url: String, timeoutMs: Long = 0, parse: (JSONObject) -> T): T = withContext(Dispatchers.Default) { parse(get(url, timeoutMs)) }

    /** The raw answer; pages call [read], which also parses it off the main thread */
    suspend fun get(url: String, timeoutMs: Long = 0): JSONObject = withContext(Dispatchers.IO) {
        if (preview && url.startsWith(PREVIEW_HOST)) return@withContext previewReply(url)
        val client = if (timeoutMs > 0) http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build() else http
        client.newCall(Request.Builder().url(url).header("User-Agent", "Marquee").build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiError("${r.code} from ${Request.Builder().url(url).build().url.host}")
            JSONObject(r.body!!.string())
        }
    }

    private suspend fun post(method: String, body: JSONObject): Any = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$API/$method").post(body.toString().toRequestBody(JSON)).build()
        http.newCall(req).execute().use { r ->
            val json = JSONObject(r.body?.string() ?: "{}")
            json.optJSONObject("error")?.let { e ->
                if (e.optInt("code") == 1) authKey = null // the session is gone: sign in again
                throw ApiError(e.optString("message", "Stremio refused"))
            }
            json.opt("result") ?: throw ApiError("no answer from Stremio")
        }
    }

    // ---- Sign in with a phone (Stremio's link codes) ----
    class Link(val code: String, val link: String)

    suspend fun linkCreate(): Link {
        val r = get("$LINK/create?type=Create").optJSONObject("result") ?: throw ApiError("no code")
        return Link(r.optString("code"), r.optString("link"))
    }

    /** The account's key once the code is approved, else null */
    suspend fun linkRead(code: String): String? = try {
        get("$LINK/read?type=Read&code=${URLEncoder.encode(code, "UTF-8")}").optJSONObject("result")?.optString("authKey")?.ifEmpty { null }
    } catch (_: Exception) { null }

    // ---- The account ----
    /** The emulator screen test (debug builds only) runs signed out on Stremio's public add-ons */
    // Public Torrentio answers torrents only, which need a debrid account to play, so the test's sources come from
    // two sample add-ons kept in the debug build's assets (app/src/debug/assets/preview): every card style shows
    private const val PREVIEW_HOST = "https://preview.marquee.invalid/"
    private val PREVIEW_ADDONS = listOf("https://v3-cinemeta.strem.io/manifest.json", "${PREVIEW_HOST}torrentio/manifest.json", "${PREVIEW_HOST}aiostreams/manifest.json")
    private lateinit var assets: android.content.res.AssetManager

    /** A sample add-on's reply, from the debug build's assets */
    private fun previewReply(url: String): JSONObject {
        val path = url.removePrefix(PREVIEW_HOST)
        val addon = path.substringBefore('/')
        val file = if (path.endsWith("manifest.json")) "manifest" else "stream"
        return JSONObject(assets.open("preview/$addon-$file.json").bufferedReader().use { it.readText() })
    }
    /** A sample file from the debug build's assets (TMDB answers for Discover in the emulator) */
    fun previewAsset(name: String): JSONObject? = try { JSONObject(assets.open("preview/$name").bufferedReader().use { it.readText() }) } catch (_: Exception) { null }
    val preview get() = com.notdxbi.dxbi.tv.BuildConfig.DEBUG && authKey == null

    suspend fun addons(): List<Addon> {
        if (preview) return PREVIEW_ADDONS.mapNotNull { u -> try { Addon(u, get(u)) } catch (_: Exception) { null } } + Plugins.addons()
        val key = authKey ?: throw ApiError("signed out")
        val result = post("addonCollectionGet", JSONObject().put("type", "AddonCollectionGet").put("authKey", key).put("update", true)) as JSONObject
        return result.optJSONArray("addons").objects().mapNotNull { a ->
            val url = a.optString("transportUrl")
            val manifest = a.optJSONObject("manifest") ?: return@mapNotNull null
            if (url.startsWith("http")) Addon(url, manifest) else null
        } + Plugins.addons()
    }

    suspend fun library(): List<JSONObject> {
        if (preview) { TestSeed.slow(); return TestSeed.library() }
        val key = authKey ?: throw ApiError("signed out")
        val result = post("datastoreGet", JSONObject().put("authKey", key).put("collection", "libraryItem").put("ids", JSONArray()).put("all", true))
        return (result as? JSONArray).objects()
    }

    suspend fun libraryPut(item: JSONObject) {
        val key = authKey ?: return
        // a Marquee server plugin's title never goes to the Stremio account
        if (Plugins.ownsId(item.optString("_id"))) return
        post("datastorePut", JSONObject().put("authKey", key).put("collection", "libraryItem").put("changes", JSONArray().put(item)))
    }

    fun now(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    /** A library entry as Stremio keeps it: the existing one updated, or a new one */
    fun libraryItem(existing: JSONObject?, meta: Item): JSONObject {
        val now = now()
        val item = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
            .put("_id", meta.id)
            .put("name", meta.name)
            .put("type", meta.type)
            .put("poster", meta.poster)
            .put("posterShape", "poster")
            .put("removed", false)
            .put("temp", true)
            .put("_ctime", now)
            .put("behaviorHints", JSONObject().put("defaultVideoId", JSONObject.NULL).put("featuredVideoId", JSONObject.NULL).put("hasScheduledVideos", false))
        if (item.optJSONObject("state") == null) item.put("state", JSONObject()
            .put("lastWatched", JSONObject.NULL).put("timeWatched", 0).put("timeOffset", 0).put("overallTimeWatched", 0)
            .put("timesWatched", 0).put("flaggedWatched", 0).put("duration", 0).put("video_id", JSONObject.NULL)
            .put("watched", JSONObject.NULL).put("noNotif", false))
        item.put("_mtime", now)
        return item
    }
}

class ApiError(message: String) : Exception(message)

/**
 * A module's work for a page (TMDB, Collections): fetching, parsing and turning answers into cards all run here,
 * off the main thread; the page gets finished results (CLAUDE.md, "Smooth lists")
 */
suspend fun <T> offMain(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T = withContext(Dispatchers.Default, block)

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }
