package com.notdxbi.dxbi.tv.marquee

import com.notdxbi.dxbi.tv.BuildConfig
import android.content.Context
import android.content.Intent
import com.notdxbi.dxbi.tv.PlayerActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Live TV: the free live channel playlist only (never the paid one, never movies or shows).
 * Copies of one channel (same tvg-id) become one row; the best working copy plays, and the next
 * copy takes over when one fails. Copies the playlist marks [DOWN] are hidden.
 */
object Live {
    /** The channel playlist: one pasted in Settings, else the build's own (none in the Play build) */
    val playlist: String get() = Prefs.text("live_playlist").ifEmpty { BuildConfig.LIVE_PLAYLIST }
    const val RECENT = "Recent"
    /** A channel shown as a card (Home's Live TV row): its id is the channel's, its poster the channel's logo */
    const val TYPE = "live"

    class Copy(val url: String, val res: String, val height: Int)
    class Channel(val id: String, val name: String, val group: String, val copies: List<Copy>, val down: Int, val logo: String = "") {
        val best get() = copies.firstOrNull()
        /** The guide's channel id (tvg-id) */
        val tvg get() = id.substringAfter('|')
    }
    class Group(val name: String, val channels: List<Channel>)

    @Volatile var channels: List<Channel> = emptyList(); private set
    @Volatile var groups: List<Group> = emptyList(); private set
    /** A side-menu page picked while watching: Home opens it once Live has closed */
    @Volatile var goTo: String? = null

    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    private fun cache(ctx: Context) = File(ctx.filesDir, "live-playlist.m3u")

    /** The playlist from the last run at once (if any), then a fresh copy from the server */
    fun load(ctx: Context, done: (fresh: Boolean) -> Unit) {
        val file = cache(ctx)
        if (channels.isEmpty() && file.exists()) parse(file.readText())
        Thread {
            val ok = try {
                http.newCall(Request.Builder().url(playlist).build()).execute().use { r ->
                    val body = r.body?.string()
                    if (r.isSuccessful && body != null && body.contains("#EXTINF")) { file.writeText(body); parse(body); true } else false
                }
            } catch (_: Exception) { false }
            android.os.Handler(android.os.Looper.getMainLooper()).post { done(ok) }
        }.start()
    }

    private val resRx = Regex("""\[(\d{3,4})p]""")

    fun parse(text: String) {
        data class Entry(val id: String, val name: String, val group: String, val res: String, val height: Int, val down: Boolean, val url: String, val logo: String)
        val entries = ArrayList<Entry>()
        var info: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) { info = line; continue }
            if (line.isEmpty() || line.startsWith("#")) continue
            val i = info ?: continue
            info = null
            val title = i.substringAfterLast(',').trim()
            val down = title.contains("[DOWN]")
            val h = resRx.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val name = title.replace("[DOWN]", "").replace(Regex("""\[[^\]]*]"""), "").trim()
            val group = Regex("""group-title="([^"]*)"""").find(i)?.groupValues?.get(1).orEmpty().ifEmpty { "Other" }
            val id = Regex("""tvg-id="([^"]*)"""").find(i)?.groupValues?.get(1).orEmpty().ifEmpty { name.lowercase() }
            val logo = Regex("""tvg-logo="([^"]*)"""").find(i)?.groupValues?.get(1).orEmpty()
            entries += Entry(id, name, group, if (h > 0) "${h}p" else "", h, down, line, logo)
        }
        val byKey = LinkedHashMap<String, MutableList<Entry>>()
        for (e in entries) byKey.getOrPut(e.group + "|" + e.id) { ArrayList() }.add(e)
        val list = byKey.values.map { es ->
            val up = es.filter { !it.down }.sortedByDescending { it.height }
            Channel(es[0].group + "|" + es[0].id, es[0].name, es[0].group, up.map { Copy(it.url, it.res, it.height) }, es.count { it.down },
                es.firstOrNull { it.logo.isNotEmpty() }?.logo.orEmpty())
        }
        val order = list.map { it.group }.distinct().sortedBy { if (it == "US News") 0 else 1 }
        channels = list
        groups = order.map { g -> Group(g, list.filter { it.group == g && it.copies.isNotEmpty() }) }.filter { it.channels.isNotEmpty() }
    }

    fun byId(id: String) = channels.firstOrNull { it.id == id }

    // ---- what was watched ----
    var lastId: String
        get() = Prefs.text("live_last")
        set(v) = Prefs.setText("live_last", v)

    fun recent(): List<Channel> = Prefs.text("live_recent").split('\n').filter { it.isNotEmpty() }.mapNotNull { byId(it) }

    fun watched(c: Channel) {
        lastId = c.id
        val ids = listOf(c.id) + Prefs.text("live_recent").split('\n').filter { it.isNotEmpty() && it != c.id }
        Prefs.setText("live_recent", ids.take(12).joinToString("\n"))
    }

    /**
     * Home's Live TV row: the channels watched most recently, newest first (up to 10), as cards.
     * Reads the playlist kept on the TV when Live TV has not loaded it yet; runs off the main thread.
     */
    suspend fun recentCards(ctx: Context): List<Item> = offMain {
        if (channels.isEmpty()) cache(ctx).takeIf { it.exists() }?.let { parse(it.readText()) }
        recent().filter { it.copies.isNotEmpty() }.take(10)
            .map { c -> Item(c.id, TYPE, c.name, c.logo, "", "", "", subtitle = c.group) }
    }

    /** Live TV full screen on this channel (a card in Home's Live TV row) */
    fun play(ctx: Context, id: String) {
        lastId = id
        open(ctx)
    }

    /** Opens Live TV full screen on the last channel watched (or the first news channel) */
    fun open(ctx: Context) {
        val stream = JSONObject()
            .put("live", true)
            .put("url", "live:")
            .put("title", "Live TV")
            .put("sourceKey", "live")
            .put("accent", "#FF8A3D")
            .put("clock", true)
            .put("plain", true)
        // A channel already playing is brought back as it is (its buffer kept), never tuned again
        if (PlayerActivity.liveOpen) { ctx.startActivity(Intent(ctx, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)); return }
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_STREAM, stream.toString()))
    }
}
