package com.notdxbi.dxbi.tv.marquee

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Pictures for the timeline while scrubbing (Netflix-style), read once when playback starts and kept in memory only.
 * - Jellyfin: the film's trickplay tiles (grids of small pictures, made by our Fast Trickplay plugin), a few downloads
 *   from our own server; each picture is cut out of its tile when it's shown.
 * - films from a link: BIF too, made on this TV or held by a Marquee server, see [ScrubMaker].
 */
class ScrubThumbs private constructor(
    /** Each picture's time in the film, in ms, ascending */
    private val times: LongArray,
    /** Where the pictures come from, for the stats line ("Jellyfin", "Marquee server") */
    val from: String,
    /** Decodes picture [n] */
    private val picture: (Int) -> Bitmap?,
) {
    private val decoded = LruCache<Int, Bitmap>(12)

    val count get() = times.size

    /** The picture at or just before [ms] (null when there's none) */
    fun at(ms: Long): Bitmap? {
        if (times.isEmpty()) return null
        var lo = 0
        var hi = times.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (times[mid] <= ms) lo = mid else hi = mid - 1
        }
        decoded.get(lo)?.let { return it }
        val raw = try { picture(lo) } catch (_: Exception) { null } ?: return null
        val cut = bars
        val shown = if (cut > 0 && raw.height > 2 * cut) Bitmap.createBitmap(raw, 0, cut, raw.width, raw.height - 2 * cut) else raw
        return shown.also { decoded.put(lo, it) }
    }

    /**
     * Black bars baked into the pictures (a wide film letterboxed in 16:9), in rows cut from the top and the bottom.
     * Found once from a few pictures across the film: the thinnest dark edge any of them has, so a dark scene can't
     * make it bigger. The scrub card then sizes itself to what's left, so it shows the film's own shape, no bars.
     */
    private val bars: Int by lazy {
        val n = times.size
        var best = Int.MAX_VALUE
        var height = 0
        for (i in (1..9).map { (n * it / 10).coerceIn(0, n - 1) }.distinct()) {
            val b = try { picture(i) } catch (_: Exception) { null } ?: continue
            height = b.height
            val top = darkRows(b, top = true)
            // an all-dark picture (a fade) says nothing about the bars
            if (top >= b.height / 2) continue
            best = minOf(best, top, darkRows(b, top = false))
        }
        // under 3% of the height is JPEG edge noise, not bars
        if (best == Int.MAX_VALUE || best * 100 < height * 3) 0 else best
    }

    /** How many rows from the top (or bottom) of [b] are near black */
    private fun darkRows(b: Bitmap, top: Boolean): Int {
        val row = IntArray(b.width)
        for (k in 0 until b.height / 2) {
            b.getPixels(row, 0, b.width, 0, if (top) k else b.height - 1 - k, b.width, 1)
            if (row.any { p -> maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) > 32 }) return k
        }
        return b.height / 2
    }

    companion object {
        private val http by lazy { Api.http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build() }
        private val EMBY_STREAM = Regex("""^(https?://.+)/Videos/([^/?]+)/stream[^?]*\?(.*)$""", RegexOption.IGNORE_CASE)

        /** True for a stream from our own media server (Jellyfin), which makes its own pictures */
        fun isLibrary(streamUrl: String) = EMBY_STREAM.matches(streamUrl)

        /** The scrub pictures for this stream, or null when it has none (not our media server, or not made yet) */
        suspend fun load(streamUrl: String): ScrubThumbs? {
            val m = EMBY_STREAM.find(streamUrl) ?: return null
            val params = m.groupValues[3].split('&').mapNotNull { p ->
                val i = p.indexOf('=')
                if (i <= 0) null else p.substring(0, i).lowercase() to p.substring(i + 1)
            }.toMap()
            return withContext(Dispatchers.IO) {
                try {
                    // Jellyfin takes its token as ApiKey (see Emby.kt)
                    val jfKey = m.groupValues[3].split('&').firstOrNull { it.startsWith("ApiKey=") }?.substringAfter('=')
                    jfKey?.let { jellyfin(m.groupValues[1], m.groupValues[2], params["mediasourceid"], it) }
                } catch (_: Exception) { null }
            }
        }

        private fun fetch(url: String): ByteArray? =
            http.newCall(Request.Builder().url(url).build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }

        /**
         * Jellyfin trickplay: the item's "Trickplay" field says, per media source and width, the picture size, the tile grid
         * (TileWidth x TileHeight pictures per tile), the count and the interval. Tile t is /Videos/{id}/Trickplay/{width}/{t}.jpg;
         * picture n is in tile n / (grid), at column (n % grid) % TileWidth, row (n % grid) / TileWidth, shown at n x interval.
         * The tiles are fetched all at once (a 2 h film at 320 px is about 7 tiles, ~8 MB) and kept as JPEG bytes.
         */
        private suspend fun jellyfin(base: String, itemId: String, sourceId: String?, key: String): ScrubThumbs? {
            val k = URLEncoder.encode(java.net.URLDecoder.decode(key, "UTF-8"), "UTF-8")
            val item = fetch("$base/Items/$itemId?Fields=Trickplay&ApiKey=$k")?.let { JSONObject(String(it)) } ?: return null
            val all = item.optJSONObject("Trickplay") ?: return null
            val forSource = (sourceId?.let { all.optJSONObject(java.net.URLDecoder.decode(it, "UTF-8")) }
                ?: all.keys().asSequence().firstOrNull()?.let { all.optJSONObject(it) }) ?: return null
            // the width nearest 320 (the scrub card shows them at 176 dp)
            val width = forSource.keys().asSequence().mapNotNull { it.toIntOrNull() }.minByOrNull { kotlin.math.abs(it - 320) } ?: return null
            val info = forSource.optJSONObject(width.toString()) ?: return null
            val w = info.optInt("Width"); val h = info.optInt("Height")
            val cols = info.optInt("TileWidth"); val rows = info.optInt("TileHeight")
            val count = info.optInt("ThumbnailCount"); val every = info.optLong("Interval")
            if (w <= 0 || h <= 0 || cols <= 0 || rows <= 0 || count <= 0 || every <= 0) return null
            val grid = cols * rows
            val tiles = coroutineScope {
                (0 until (count + grid - 1) / grid).map { t ->
                    async { fetch("$base/Videos/$itemId/Trickplay/$width/$t.jpg?ApiKey=$k") }
                }.awaitAll()
            }
            // the pictures up to the first missing tile
            val have = tiles.indexOfFirst { it == null }.let { if (it < 0) count else minOf(count, it * grid) }
            if (have <= 0) return null
            val decoders = arrayOfNulls<BitmapRegionDecoder>(tiles.size)
            return ScrubThumbs(LongArray(have) { it * every }, "Jellyfin") { n ->
                val t = n / grid
                val d = decoders[t] ?: tiles[t]!!.let { b ->
                    @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(b, 0, b.size, false)
                }!!.also { decoders[t] = it }
                val col = (n % grid) % cols
                val row = (n % grid) / cols
                d.decodeRegion(Rect(col * w, row * h, col * w + w, row * h + h), null)
            }
        }

        /** Pictures made on this TV ([ScrubMaker]): [jpegs]\[i] is shown from [times]\[i] ms */
        fun of(times: LongArray, jpegs: Array<ByteArray>, from: String): ScrubThumbs =
            ScrubThumbs(times, from) { n -> BitmapFactory.decodeByteArray(jpegs[n], 0, jpegs[n].size) }

        /**
         * The BIF file for [pics] (picture i at i x [unitMs]), laid out as marquee-server writes it: a spot with no
         * picture repeats the one before it. Null when there is no picture at all.
         */
        fun bif(pics: Array<ByteArray?>, unitMs: Int): ByteArray? {
            var last = pics.firstOrNull { it != null } ?: return null
            val filled = Array(pics.size) { i -> pics[i]?.also { last = it } ?: last }
            val n = filled.size
            val out = java.nio.ByteBuffer.allocate(64 + 8 * (n + 1) + filled.sumOf { it.size }).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put(byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)).putInt(0).putInt(n).putInt(unitMs)
            out.position(64)
            var at = 64 + 8 * (n + 1)
            for (i in 0 until n) { out.putInt(i).putInt(at); at += filled[i].size }
            out.putInt(-1).putInt(at)
            for (p in filled) out.put(p)
            return out.array()
        }

        /**
         * The pictures made so far, as marquee-server keeps them (`.part.bif`): one entry per spot (picture i at
         * i x [unitMs]), an empty entry for a spot not made yet. Null when there is no picture at all.
         */
        fun partBif(pics: Array<ByteArray?>, unitMs: Int): ByteArray? {
            if (pics.none { it != null }) return null
            val n = pics.size
            val out = java.nio.ByteBuffer.allocate(64 + 8 * (n + 1) + pics.sumOf { it?.size ?: 0 }).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put(byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)).putInt(0).putInt(n).putInt(unitMs)
            out.position(64)
            var at = 64 + 8 * (n + 1)
            for (i in 0 until n) { out.putInt(i).putInt(at); at += pics[i]?.size ?: 0 }
            out.putInt(-1).putInt(at)
            for (p in pics) if (p != null) out.put(p)
            return out.array()
        }

        /** Each spot's JPEG of a part set ([partBif]) laid onto [n] spots of [unitMs]; null when it is not one */
        fun spots(b: ByteArray, n: Int, unitMs: Long): Array<ByteArray?>? {
            val magic = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)
            if (b.size < 72 || !b.copyOfRange(0, 8).contentEquals(magic)) return null
            val count = u32(b, 12).toInt()
            val unit = u32(b, 16).takeIf { it > 0 } ?: 1000L
            if (count <= 0 || 64 + (count + 1) * 8 > b.size) return null
            val out = arrayOfNulls<ByteArray>(n)
            for (e in 0 until count) {
                val start = u32(b, 64 + e * 8 + 4).toInt()
                val end = u32(b, 64 + (e + 1) * 8 + 4).toInt()
                if (end <= start || start < 0 || end > b.size) continue
                val i = (u32(b, 64 + e * 8) * unit / unitMs).toInt()
                if (i in 0 until n) out[i] = b.copyOfRange(start, end)
            }
            return out
        }

        private fun u32(b: ByteArray, at: Int): Long =
            (b[at].toLong() and 0xFF) or ((b[at + 1].toLong() and 0xFF) shl 8) or
                ((b[at + 2].toLong() and 0xFF) shl 16) or ((b[at + 3].toLong() and 0xFF) shl 24)

        /**
         * BIF (Roku's format, which marquee-server serves): 8-byte magic, version, picture count, ms per time unit,
         * then from byte 64 a (time, offset) pair per picture and a closing pair whose time is all ones (end marker).
         */
        fun parse(b: ByteArray): ScrubThumbs? {
            val magic = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)
            if (b.size < 72 || !b.copyOfRange(0, 8).contentEquals(magic)) return null
            val count = u32(b, 12).toInt()
            val unit = u32(b, 16).takeIf { it > 0 } ?: 1000L
            if (count <= 0 || 64 + (count + 1) * 8 > b.size) return null
            val times = LongArray(count) { u32(b, 64 + it * 8) * unit }
            val offsets = IntArray(count + 1) { u32(b, 64 + it * 8 + 4).toInt() }
            return ScrubThumbs(times, "Marquee server") { n ->
                val start = offsets[n]
                val len = offsets[n + 1] - start
                if (start < 0 || len <= 0 || start + len > b.size) null else BitmapFactory.decodeByteArray(b, start, len)
            }
        }
    }
}
