package com.notdxbi.dxbi.tv.marquee

import com.notdxbi.dxbi.tv.BuildConfig
import android.content.Context
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * What's on now and next for Live TV, from the free playlist's own guide (XMLTV, gzipped).
 * Only the programmes around now are kept (a few per channel), never the whole guide.
 */
object Epg {
    /** The channel guide (XMLTV): one pasted in Settings, else the build's own (none in the Play build) */
    val URL: String get() = Prefs.text("live_epg").ifEmpty { BuildConfig.LIVE_EPG }
    private const val MAX_AGE_MS = 8 * 60 * 60 * 1000L

    class Prog(val title: String, val sub: String, val start: Long, val stop: Long)

    @Volatile private var byChannel: Map<String, List<Prog>> = emptyMap()
    @Volatile private var keptUntil = 0L

    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private fun cache(ctx: Context) = File(ctx.filesDir, "live-epg.xml.gz")

    /** Now and next on a channel (by its tvg-id), or nulls when the guide has nothing */
    fun nowNext(tvgId: String): Pair<Prog?, Prog?> {
        val list = byChannel[tvgId] ?: return null to null
        val t = System.currentTimeMillis()
        val i = list.indexOfFirst { it.start <= t && t < it.stop }
        if (i < 0) return null to list.firstOrNull { it.start > t }
        return list[i] to list.getOrNull(i + 1)
    }

    /** True once a guide has been read */
    val ready get() = byChannel.isNotEmpty()

    /** A channel's programmes that overlap from..to */
    fun around(tvgId: String, from: Long, to: Long): List<Prog> = byChannel[tvgId]?.filter { it.stop > from && it.start < to }.orEmpty()

    /** Reads the guide kept on the TV, refreshes it when older than 8 h, then calls done on the main thread */
    fun load(ctx: Context, done: () -> Unit) {
        val file = cache(ctx)
        Thread {
            try {
                val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS
                if (stale) {
                    http.newCall(Request.Builder().url(URL).build()).execute().use { r ->
                        val body = r.body
                        if (r.isSuccessful && body != null) {
                            val tmp = File(file.path + ".part")
                            tmp.outputStream().use { body.byteStream().copyTo(it) }
                            tmp.renameTo(file)
                        }
                    }
                }
            } catch (_: Exception) { }
            if (file.exists() && (byChannel.isEmpty() || System.currentTimeMillis() > keptUntil)) {
                try { parse(file) } catch (_: Exception) { }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { done() }
        }.start()
    }

    private val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)

    private fun time(s: String?): Long = if (s == null) 0 else try { fmt.parse(s.trim())?.time ?: 0 } catch (_: Exception) { 0 }

    /** Streams the file and keeps only programmes from 1 h ago to 12 h ahead */
    private fun parse(file: File) {
        val now = System.currentTimeMillis()
        val from = now - 60 * 60 * 1000L
        val to = now + 12 * 60 * 60 * 1000L
        val out = HashMap<String, MutableList<Prog>>()
        GZIPInputStream(file.inputStream().buffered()).use { input ->
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, "UTF-8")
            var ch: String? = null; var start = 0L; var stop = 0L; var title = ""; var sub = ""
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) when (p.name) {
                    "programme" -> {
                        start = time(p.getAttributeValue(null, "start")); stop = time(p.getAttributeValue(null, "stop"))
                        ch = if (stop > from && start < to) p.getAttributeValue(null, "channel") else null
                        title = ""; sub = ""
                    }
                    "title" -> if (ch != null && title.isEmpty()) title = p.nextText().trim()
                    "sub-title" -> if (ch != null && sub.isEmpty()) sub = p.nextText().trim()
                } else if (ev == XmlPullParser.END_TAG && p.name == "programme") {
                    val c = ch
                    if (c != null && title.isNotEmpty()) out.getOrPut(c) { ArrayList() }.add(Prog(title, sub, start, stop))
                    ch = null
                }
                ev = p.next()
            }
        }
        out.values.forEach { it.sortBy { p -> p.start } }
        byChannel = out
        keptUntil = now + 6 * 60 * 60 * 1000L
    }

    fun clock(ms: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(ms))
}
