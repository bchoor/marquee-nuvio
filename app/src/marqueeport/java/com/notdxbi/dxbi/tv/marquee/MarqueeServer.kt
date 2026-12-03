package com.notdxbi.dxbi.tv.marquee

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * marquee-server: the self-hosted server Marquee can connect to (Settings > Local library).
 * Without it Marquee works as before; with it, streams (Real-Debrid, Easynews) get scrub pictures.
 */
object MarqueeServer {
    val address: String get() = Prefs.text("server_url")
    val connected get() = address.isNotEmpty()

    fun normal(u: String) = u.trim().trimEnd('/').let { if (it.startsWith("http")) it else "https://$it" }

    internal val http by lazy { Api.http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }

    /** The server's features (its /server.json), as last read: "radarr", "tmdb", "omdb", "jellyfin", … */
    @Volatile private var features: JSONObject? = null
    @Volatile private var featuresAt = 0L
    @Volatile private var featuresFor = ""

    /** Whether the server said it has [name]; reads /server.json again in the background every few minutes */
    fun has(name: String): Boolean {
        if (!connected) return false
        val stale = featuresFor != address || System.currentTimeMillis() - featuresAt > 5 * 60_000L
        if (stale) Thread { refreshFeatures() }.start()
        return featuresFor == address && features?.optBoolean(name) == true
    }

    /** Reads the server's features now (blocking); Settings calls it after the address changes */
    fun refreshFeatures() {
        val a = address
        if (a.isEmpty()) return
        try {
            http.newCall(Request.Builder().url(normal(a) + "/server.json").build()).execute().use { r ->
                if (!r.isSuccessful) return
                features = JSONObject(r.body?.string().orEmpty()).optJSONObject("features") ?: JSONObject()
                featuresAt = System.currentTimeMillis()
                featuresFor = a
            }
        } catch (_: Exception) {}
    }

    /** Why [base] is not a working marquee-server with scrub pictures, or null when it is */
    suspend fun test(base: String): String? = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(normal(base) + "/server.json").build()).execute().use { r ->
                if (!r.isSuccessful) return@use "That address didn't answer as a Marquee server."
                val doc = JSONObject(r.body?.string().orEmpty())
                when {
                    doc.optString("name") != "marquee-server" -> "That isn't a Marquee server."
                    doc.optJSONObject("features")?.optBoolean("scrub") != true -> "That server has preview pictures turned off."
                    else -> null
                }
            }
        } catch (_: Exception) { "Marquee couldn't reach that address." }
    }

    /**
     * The server's event stream (GET /events): [onEvent] gets each event's name, such as "trakt.rows",
     * on the main thread, plus "connected" each time the stream (re)opens, so the caller can catch up on
     * what it missed. Reconnects by itself until the returned job is cancelled.
     */
    fun events(scope: CoroutineScope, onEvent: (String) -> Unit): Job = scope.launch(Dispatchers.IO) {
        val stream = http.newBuilder().readTimeout(70, TimeUnit.SECONDS).build()
        var wait = 2_000L
        while (true) {
            if (!connected) return@launch
            try {
                val call = stream.newCall(Request.Builder().url(normal(address) + "/events").build())
                // a blocked read ignores cancellation, so cancelling the job closes the connection
                val stop = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
                try { call.execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("events ${r.code}")
                    val src = r.body?.source() ?: throw java.io.IOException("no body")
                    wait = 2_000L
                    withContext(Dispatchers.Main) { onEvent("connected") }
                    while (true) {
                        val line = src.readUtf8Line() ?: break
                        if (line.startsWith("event:")) {
                            val name = line.removePrefix("event:").trim()
                            withContext(Dispatchers.Main) { onEvent(name) }
                        }
                    }
                } } finally { stop?.dispose() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            delay(wait)
            wait = (wait * 2).coerceAtMost(60_000L)
        }
    }

    /**
     * The server's name for the file a source plays: bt-<infoHash>-<fileIdx> for a torrent, else
     * fn-<sha1 of "filename|size"> (the file's name and byte size, from the add-on). Null when there's neither.
     */
    fun fileKey(json: JSONObject, fileName: String): String? {
        val hash = json.optString("infoHash").lowercase()
        if (Regex("^[0-9a-f]{40}$").matches(hash)) return "bt-$hash-${json.optInt("fileIdx", 0)}"
        if (fileName.isEmpty()) return null
        val size = json.optJSONObject("behaviorHints")?.optLong("videoSize", 0L) ?: 0L
        val sha = MessageDigest.getInstance("SHA-1").digest("$fileName|$size".toByteArray()).joinToString("") { "%02x".format(it) }
        return "fn-$sha"
    }
}
