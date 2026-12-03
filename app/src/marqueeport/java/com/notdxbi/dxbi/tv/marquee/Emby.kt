package com.notdxbi.dxbi.tv.marquee

import com.notdxbi.dxbi.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Your own Jellyfin, as a source beside the add-ons and as rows on Home. (The object keeps its old name and
 * its "emby_*" settings, so a TV signed in before stays signed in; Emby itself is retired and no longer signs in.)
 * Jellyfin 12 takes only the "Authorization: MediaBrowser …" header and an ApiKey parameter.
 * Titles are matched by IMDb id: Emby's movies and shows are read once (id and IMDb id only) and kept
 * for a while; a title page then asks Emby for that one item's files.
 * The sign-in token is kept on the TV only (the "marquee" preferences), never anywhere else.
 */
object Emby {
    const val ADDON_ID = "marquee.emby"
    /** Our own server in the full build; the Play build starts with none */
    const val DEFAULT_SERVER = BuildConfig.EMBY_DEFAULT

    /** The library's sources carry this add-on, so the ranking, cards and filters treat them like any other.
     *  Named after the server it really is (Jellyfin or Emby), which the source card and the stats show. */
    val addon get() = Addon("emby://local", JSONObject().put("id", ADDON_ID).put("name", serverName))

    private val JSON = "application/json".toMediaType()
    private val http by lazy { Api.http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build() }

    // ---- What's kept on the TV ----
    var server: String
        get() = Prefs.text("emby_server").ifEmpty { DEFAULT_SERVER }
        set(v) = Prefs.setText("emby_server", v)
    private var token: String
        get() = Prefs.text("emby_token")
        set(v) = Prefs.setText("emby_token", v)
    private var userId: String
        get() = Prefs.text("emby_user_id")
        set(v) = Prefs.setText("emby_user_id", v)
    var userName: String
        get() = Prefs.text("emby_user_name")
        private set(v) = Prefs.setText("emby_user_name", v)
    private val deviceId: String
        get() = Prefs.text("emby_device").ifEmpty { UUID.randomUUID().toString().also { Prefs.setText("emby_device", it) } }

    /** "jellyfin" once signed in to one; a TV still signed in to Emby (retired) counts as signed out */
    private var kind: String
        get() = Prefs.text("emby_kind")
        set(v) = Prefs.setText("emby_kind", v)
    /** What the server is called on screen */
    const val serverName = "Jellyfin"

    val signedIn get() = Prefs.ready && token.isNotEmpty() && userId.isNotEmpty() && kind == "jellyfin"

    private fun authParams(): String =
        "Client=\"Marquee\", Device=\"Android TV\", DeviceId=\"$deviceId\", Version=\"1\"" +
            (if (token.isNotEmpty()) ", Token=\"$token\"" else "")

    private suspend fun call(path: String, body: JSONObject? = null): Any = withContext(Dispatchers.IO) {
        val b = Request.Builder().url(server.trimEnd('/') + path).header("Accept", "application/json")
        b.header("Authorization", "MediaBrowser " + authParams())
        if (body != null) b.post(body.toString().toRequestBody(JSON))
        http.newCall(b.build()).execute().use { r ->
            if (r.code == 401) throw ApiError(if (path.startsWith("/Users/AuthenticateByName")) "wrong user name or password" else "sign in again in Settings")
            if (!r.isSuccessful) throw ApiError("answered ${r.code}")
            val text = r.body?.string().orEmpty().trim()
            if (text.startsWith("[")) org.json.JSONArray(text) else JSONObject(text.ifEmpty { "{}" })
        }
    }

    private suspend fun obj(path: String) = call(path) as? JSONObject ?: JSONObject()

    /** Signs in with the server's user name and password; only the token it gives back is kept */
    suspend fun signIn(serverUrl: String, user: String, password: String) {
        val clean = serverUrl.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
        server = clean
        token = ""
        userId = ""
        kind = ""
        // answered without a sign-in; only Jellyfin names itself in ProductName (Emby is retired)
        val info = try { obj("/System/Info/Public") } catch (_: Exception) { JSONObject() }
        if (info.length() > 0 && !info.optString("ProductName").contains("jellyfin", true)) throw ApiError("that isn't a Jellyfin server")
        val r = call("/Users/AuthenticateByName", JSONObject().put("Username", user).put("Pw", password)) as JSONObject
        val t = r.optString("AccessToken")
        val u = r.optJSONObject("User")
        if (t.isEmpty() || u == null) throw ApiError("$serverName gave no session")
        token = t
        userId = u.optString("Id")
        userName = u.optString("Name", user)
        kind = "jellyfin"
        index = null
    }

    fun signOut() {
        token = ""
        userId = ""
        userName = ""
        index = null
    }

    /** Forget the library read, so the next look asks Jellyfin again (a download just landed) */
    fun reload() { index = null }

    /**
     * Jellyfin's own push: calls [changed] whenever the library changes (its "LibraryChanged" message, at
     * /socket), until the returned handle is closed.
     */
    fun watchLibrary(changed: () -> Unit): java.io.Closeable? {
        if (!signedIn) return null
        val base = server.trimEnd('/').replaceFirst(Regex("^http"), "ws")
        // Jellyfin 12 takes the token only as ApiKey (api_key is refused with legacy sign-in off)
        val query = "?ApiKey=" + URLEncoder.encode(token, "UTF-8") + "&deviceId=" + URLEncoder.encode(deviceId, "UTF-8")
        val socketClient = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build()
        var current: okhttp3.WebSocket? = null
        var closed = false
        fun open(path: String) {
            if (closed) return
            current = socketClient.newWebSocket(Request.Builder().url(base + path + query).build(), object : okhttp3.WebSocketListener() {
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val type = try { JSONObject(text).optString("MessageType") } catch (_: Exception) { "" }
                    when (type) {
                        "LibraryChanged" -> changed()
                        // Jellyfin closes a socket that never says it's alive
                        "ForceKeepAlive", "KeepAlive" -> webSocket.send("{\"MessageType\":\"KeepAlive\"}")
                    }
                }
                override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {}
            })
        }
        open("/socket")
        return java.io.Closeable { closed = true; current?.close(1000, null) }
    }

    // ---- IMDb id to Emby items ----
    private class Entry(val id: String, val type: String)
    private var index: Map<String, List<Entry>>? = null
    private var indexAt = 0L
    private val indexLock = Mutex()

    private fun imdbOf(o: JSONObject): String {
        val ids = o.optJSONObject("ProviderIds") ?: return ""
        for (k in ids.keys()) if (k.equals("imdb", true)) return ids.optString(k).trim()
        return ""
    }

    /** Every movie and show Emby has, by IMDb id (read again after 10 minutes) */
    private suspend fun index(): Map<String, List<Entry>> = indexLock.withLock {
        index?.takeIf { System.currentTimeMillis() - indexAt < 10 * 60_000 }?.let { return it }
        val r = obj("/Users/$userId/Items?Recursive=true&IncludeItemTypes=Movie,Series&Fields=ProviderIds&EnableImages=false&EnableUserData=false")
        val map = HashMap<String, MutableList<Entry>>()
        for (o in r.optJSONArray("Items").objects()) {
            val imdb = imdbOf(o)
            if (imdb.startsWith("tt")) map.getOrPut(imdb) { mutableListOf() } += Entry(o.optString("Id"), o.optString("Type"))
        }
        index = map
        indexAt = System.currentTimeMillis()
        map
    }

    /**
     * The files Emby has for this title (a movie's id, or an episode's "tt…:season:episode"), as sources.
     * Empty when signed out or when Emby doesn't have it; throws when Emby can't be reached.
     */
    suspend fun sources(type: String, videoId: String): List<Source> {
        return itemIds(type, videoId).flatMap { id ->
            val item = obj("/Users/$userId/Items/$id?Fields=MediaSources,Path")
            item.optJSONArray("MediaSources").objects().map { source(id, item, it) }
        }
    }

    /** The server's own item ids for a movie ("tt…") or an episode ("tt…:season:episode"); empty when it doesn't have it */
    private suspend fun itemIds(type: String, videoId: String): List<String> {
        if (!signedIn || !videoId.startsWith("tt")) return emptyList()
        val parts = videoId.split(':')
        val entries = index()[parts[0]].orEmpty()
        val items = if (type == "series" && parts.size >= 3) {
            val season = parts[parts.size - 2].toIntOrNull() ?: return emptyList()
            val episode = parts.last().toIntOrNull() ?: return emptyList()
            entries.filter { it.type == "Series" }.flatMap { s ->
                obj("/Shows/${s.id}/Episodes?UserId=$userId&EnableImages=false&EnableUserData=false").optJSONArray("Items").objects()
                    .filter { it.optInt("ParentIndexNumber", -1) == season && it.optInt("IndexNumber", -1) == episode }
                    .map { it.optString("Id") }
            }
        } else entries.filter { it.type == "Movie" }.map { it.id }
        return items
    }

    /** Marks a movie or an episode played on the server, so its own Continue watching drops it too. Quiet when it isn't there */
    suspend fun markPlayed(type: String, videoId: String) {
        try { for (id in itemIds(type, videoId)) call("/Users/$userId/PlayedItems/$id", JSONObject()) } catch (_: Exception) { }
    }

    /** One Emby file as a source: its streams written out the way add-ons describe theirs, so the same ranking reads it */
    private fun source(itemId: String, item: JSONObject, ms: JSONObject): Source {
        val streams = ms.optJSONArray("MediaStreams").objects()
        val video = streams.firstOrNull { it.optString("Type") == "Video" }
        val audios = streams.filter { it.optString("Type") == "Audio" }
        val audio = audios.firstOrNull { it.optBoolean("IsDefault") } ?: audios.firstOrNull()
        val width = video?.optInt("Width") ?: 0
        val height = video?.optInt("Height") ?: 0
        val res = when { width >= 3200 || height >= 2000 -> "2160p"; width >= 1800 || height >= 1000 -> "1080p"; width >= 1200 || height >= 700 -> "720p"; width > 0 -> "480p"; else -> "" }
        // Emby: ExtendedVideoType / …SubTypeDescription; Jellyfin: VideoRangeType (DOVIWithHDR10, HDR10Plus…) and VideoDoViTitle
        val range = listOf(video?.optString("VideoRange"), video?.optString("ExtendedVideoType"), video?.optString("ExtendedVideoSubTypeDescription"),
            video?.optString("VideoRangeType"), video?.optString("VideoDoViTitle"), video?.optString("DisplayTitle"))
            .filterNotNull().joinToString(" ")
        val picture = when {
            Regex("""dolby ?vision|\bdovi""", RegexOption.IGNORE_CASE).containsMatchIn(range) -> "Dolby Vision"
            Regex("""hdr10\+|hdr10plus""", RegexOption.IGNORE_CASE).containsMatchIn(range) -> "HDR10+"
            Regex("""hdr|hlg""", RegexOption.IGNORE_CASE).containsMatchIn(range) -> "HDR"
            else -> ""
        }
        val path = ms.optString("Path").ifEmpty { item.optString("Path") }
        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
        val sound = audio?.let { listOf(it.optString("DisplayTitle"), it.optString("Codec"), it.optString("Profile")).joinToString(" ") }.orEmpty()
        val size = ms.optLong("Size").takeIf { it > 0 }?.let { "%.2f GB".format(it / 1e9) }.orEmpty()
        val container = ms.optString("Container").substringBefore(',').ifEmpty { fileName.substringAfterLast('.', "mkv") }
        val url = server.trimEnd('/') + "/Videos/$itemId/stream.$container?Static=true&MediaSourceId=" +
            URLEncoder.encode(ms.optString("Id"), "UTF-8") + "&ApiKey=" + URLEncoder.encode(token, "UTF-8")
        val label = ms.optString("Name").takeIf { it.isNotEmpty() && ms.optString("Name") != item.optString("Name") }
        val json = JSONObject()
            .put("url", url)
            .put("name", serverName)
            .put("title", listOfNotNull(label, fileName, listOf(res, picture, sound, size).filter { it.isNotBlank() }.joinToString(" ")).joinToString("\n"))
            .put("behaviorHints", JSONObject().put("filename", fileName.ifEmpty { "emby/$itemId/${ms.optString("Id")}" }))
        return Source(addon, json)
    }

    // ---- Rows on Home ----
    private fun image(id: String, kind: String, tag: String, height: Int) =
        if (tag.isEmpty()) "" else "${server.trimEnd('/')}/Items/$id/Images/$kind?maxHeight=$height&quality=90&tag=$tag"

    private fun item(o: JSONObject): Item? {
        val imdb = imdbOf(o).takeIf { it.startsWith("tt") } ?: return null
        val id = o.optString("Id")
        val poster = image(id, "Primary", o.optJSONObject("ImageTags")?.optString("Primary").orEmpty(), 450)
        if (poster.isEmpty()) return null
        val backdrop = o.optJSONArray("BackdropImageTags")?.optString(0).orEmpty()
        return Item(
            id = imdb,
            type = if (o.optString("Type") == "Series") "series" else "movie",
            name = o.optString("Name"),
            poster = poster,
            background = image(id, "Backdrop/0", backdrop, 1080),
            description = o.optString("Overview"),
            year = o.optInt("ProductionYear").takeIf { it > 0 }?.toString().orEmpty(),
        )
    }

    /** "Emby · Recently added movies" (or Jellyfin's) and "… shows": newest first, only titles Marquee can open (with an IMDb id) */
    suspend fun rows(): List<Row> {
        if (!signedIn) return emptyList()
        val fields = "Fields=ProviderIds,Overview,ProductionYear&ImageTypeLimit=1&EnableUserData=false&Recursive=true&Limit=40"
        val movies = obj("/Users/$userId/Items?IncludeItemTypes=Movie&SortBy=DateCreated&SortOrder=Descending&$fields").optJSONArray("Items").objects().mapNotNull(::item)
        val shows = obj("/Users/$userId/Items?IncludeItemTypes=Series&SortBy=DateLastContentAdded&SortOrder=Descending&$fields").optJSONArray("Items").objects().mapNotNull(::item)
        return listOfNotNull(
            movies.takeIf { it.isNotEmpty() }?.let { Row("$serverName · Recently added movies", it, kind = "movie") },
            shows.takeIf { it.isNotEmpty() }?.let { Row("$serverName · Recently added shows", it, kind = "series") },
        )
    }
}
