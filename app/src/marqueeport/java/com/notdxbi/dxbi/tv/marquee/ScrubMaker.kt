package com.notdxbi.dxbi.tv.marquee

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.AvcConfig
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.HevcConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Scrub pictures made on the TV itself, for a film played from a link (Bikram, 2026-12-01). It reads the film
 * through the player's one reader ([SourceReads]), so playback always goes first: only the film's index and
 * then one keyframe per picture are read, each read is cut the moment playback needs the line, and none starts
 * until the buffer is full again. The TV's own decoder turns each keyframe into a small JPEG, kept in memory.
 * One picture a minute comes first (nearest the spot being watched), then one every 10 s.
 *
 * With a Marquee server: it is asked first, and a set it already has for this title and length is used as it
 * is (nothing is read or made); a set made here is sent to it when complete, so the next TV gets it at once.
 * The pictures made so far go to it too (a part set), about once a minute and when the film closes, so none are
 * lost: the next play of the film, on any TV, starts from them and makes only the spots they lack.
 *
 * MKV: the Cues say where each keyframe's block is, down to the byte. MP4: Media3's own reader, whose index
 * knows every keyframe. Anything else, a codec other than HEVC or H.264, or a TV with no decoder to spare:
 * [onCannot]: the film has no scrub pictures. The server is never asked to make them. The film's address is never logged.
 */
@OptIn(UnstableApi::class)
class ScrubMaker(
    private val reads: SourceReads,
    private val uri: Uri,
    /** The server's name for this file and the title it is ("" when there is none) */
    private val key: String,
    private val title: String,
    /** The film's length once the player knows it (0 before), and where it is playing */
    private val lengthMs: () -> Long,
    private val positionMs: () -> Long,
    private val onPictures: (ScrubThumbs) -> Unit,
    /** No pictures will come: why, in a few words for the stats line */
    private val onCannot: (String) -> Unit,
    /** How often the pictures made so far go to the server ([PART_EVERY_MS]; the emulator tests shorten it) */
    private val partEveryMs: Long = PART_EVERY_MS,
) {
    /** How far the set is; [final] once the every-10-seconds set is in */
    data class Progress(val done: Int = 0, val total: Int = 0, val final: Boolean = false, val coarse: Boolean = false, val problem: String? = null, val reading: Boolean = false,
                        /** Making waits for playback's buffer to fill (pictures from the server may already be shown) */
                        val waiting: Boolean = false) {
        val percent get() = if (total > 0) (done * 100 / total).coerceIn(0, 99) else 0
    }

    @Volatile var progress = Progress()
        private set

    /** [progress] as the stats show it: while playback has the line back, making waits for its buffer */
    val shown: Progress get() = progress.let { if (!it.final && !it.waiting && it.total > 0 && !reads.clear) it.copy(waiting = true, reading = false) else it }
    @Volatile private var stopped = false
    private var worker: Thread? = null

    private class Stop : RuntimeException()
    private class Cannot(why: String) : Exception(why)

    /** One keyframe, as the decoder takes it */
    private class Frame(val bytes: ByteBuffer, val size: Int, val ptsUs: Long, val id: Long)

    /** A film's keyframes */
    private interface Keys {
        val format: MediaFormat
        /** The film's transfer as its container says (MediaFormat.COLOR_TRANSFER_*; 0 when it says none). The
         *  decoder's own word, from the stream itself, wins once the first picture is out ([GlOut.follow]) */
        val transfer: Int
        /** What names the keyframe at or before [ms], when that's known without reading (-1 when not) */
        fun id(ms: Long): Long
        /** The keyframe at or before [ms]; null when the film has none there */
        fun read(ms: Long): Frame?
        /** The spots read after the next one, in order: an MKV fetches their keyframes in the same request */
        fun plan(next: List<Long>) {}
        fun close() {}
    }

    private fun log(s: String) { Log.i(SourceReads.TAG, s) }

    fun start() {
        worker = thread(name = "ScrubMaker") {
            // below playback's threads: on a slow TV the maker only gets CPU that playback leaves
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try { run() } catch (_: Stop) {} catch (_: InterruptedException) {} catch (e: Cannot) {
                log("cannot: ${e.message}")
                if (!stopped) onCannot(e.message.orEmpty())
            } catch (t: Throwable) {
                if (!stopped) { log("failed: ${t.javaClass.simpleName}"); onCannot(t.javaClass.simpleName) }
            }
        }
    }

    fun stop() {
        stopped = true
        worker?.interrupt()
    }

    /**
     * One keyframe, read while the maker has the line; [aimedAt] is the hold count the order was aimed at. Playback
     * taking the line back (a hold) ends it at once with [Reaim]: the maker waits, then aims again
     */
    private fun readKey(keys: Keys, ms: Long, aimedAt: Int): Frame? {
        var tries = 0
        while (true) {
            if (stopped) throw Stop()
            if (!reads.clear || reads.holds.get() != aimedAt) throw Reaim()
            try { return keys.read(ms) } catch (_: SourceReads.Held) { throw Reaim() } catch (_: SourceReads.Refused) { throw Stop() } catch (e: IOException) {
                if (stopped) throw Stop()
                if (reads.noRanges) throw Cannot("the source does not serve ranges")
                if (!reads.clear || reads.holds.get() != aimedAt) throw Reaim()
                if (++tries >= 3) throw e
                // the wait ends the moment playback takes the line back
                val until = SystemClock.elapsedRealtime() + 1_000L * tries
                while (SystemClock.elapsedRealtime() < until) { if (!reads.clear) throw Reaim(); Thread.sleep(100) }
            }
        }
    }

    /** Playback had the line while a picture waited: the order is aimed again before it is read */
    private class Reaim : Exception()

    /**
     * Runs [block] while the maker may read; a read cut by playback waits its turn and runs again. With [aimedAt] (the
     * hold count the order was aimed at), a hold since then throws [Reaim] instead of running it again
     */
    private fun <T> turn(aimedAt: Int = -1, block: () -> T): T {
        var tries = 0
        while (true) {
            if (stopped || !reads.await()) throw Stop()
            if (aimedAt >= 0 && reads.holds.get() != aimedAt) throw Reaim()
            try { return block() } catch (e: SourceReads.Held) {
                log("cut ${e.afterMs} ms after playback asked")
            } catch (_: SourceReads.Refused) { throw Stop() } catch (e: IOException) {
                if (stopped) throw Stop()
                if (reads.noRanges) throw Cannot("the source does not serve ranges")
                if (!reads.clear) continue
                if (++tries >= 3) throw e
                Thread.sleep(1_000L * tries)
            }
        }
    }

    /**
     * [length] bytes of the film from [position]: from what the last request for several pictures brought when it holds
     * that place (as much of it as that brought; the caller asks again for the rest), otherwise in a request of its own
     */
    private fun fetch(position: Long, length: Int): ByteArray {
        got.firstOrNull { position >= it.first && position < it.first + it.second.size }?.let { (at, b) ->
            val from = (position - at).toInt()
            return b.copyOfRange(from, minOf(b.size, from + length))
        }
        val d = reads.scrub.createDataSource()
        try {
            d.open(DataSpec.Builder().setUri(uri).setPosition(position).setLength(length.toLong()).build())
            val out = ByteArray(length)
            var n = 0
            while (n < length) {
                val r = d.read(out, n, length - n)
                if (r < 0) break
                n += r
            }
            return if (n == length) out else out.copyOf(n)
        } finally { try { d.close() } catch (_: Exception) {} }
    }

    /** What the last request for several pictures brought: (where in the film, the bytes) */
    private var got: List<Pair<Long, ByteArray>> = emptyList()
    /** The source answers several ranges with the whole file or the first range only: one range a request from now on */
    private var oneRange = false

    /**
     * Several keyframes in one request (Range: bytes=a-b,c-d,...), so one connection brings several pictures per request
     * and the source sees few requests. A source that answers with the whole file is closed at once, unread, and from
     * then on each keyframe is asked for alone.
     */
    private fun fetchMany(ranges: List<Pair<Long, Int>>) {
        if (oneRange || ranges.size < 2) return
        // ranges that touch or overlap are asked as one
        val merged = ArrayList<LongArray>()
        for ((a, n) in ranges.sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && a <= last[1] + 1) last[1] = maxOf(last[1], a + n - 1) else merged += longArrayOf(a, a + n - 1)
        }
        if (merged.size < 2) return
        val want = merged.sumOf { it[1] - it[0] + 1 }
        val d = reads.scrub.createDataSource()
        try {
            d.open(DataSpec.Builder().setUri(uri)
                .setHttpRequestHeaders(mapOf("Range" to "bytes=" + merged.joinToString(",") { "${it[0]}-${it[1]}" })).build())
            fun header(name: String) = d.responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
            val type = header("Content-Type").orEmpty()
            val range = header("Content-Range")
            val boundary = Regex("boundary=(?:\"([^\"]+)\"|([^;\\s]+))", RegexOption.IGNORE_CASE).find(type)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            got = when {
                type.startsWith("multipart/byteranges", ignoreCase = true) && boundary != null -> parts(body(d, (want + (64 shl 10)).toInt()), boundary)
                range != null -> {
                    // one range back: the server joined them, or answered only the first
                    val m = Regex("bytes\\s+(\\d+)-(\\d+)/").find(range)
                    val one = m?.let { listOf(it.groupValues[1].toLong() to body(d, (it.groupValues[2].toLong() - it.groupValues[1].toLong() + 1).toInt())) }.orEmpty()
                    if (one.isEmpty() || one[0].first > merged[0][0] || one[0].first + one[0].second.size <= merged.last()[0]) {
                        oneRange = true
                        log("several ranges: the source answers one, a request per picture from now on")
                    }
                    one
                }
                else -> {
                    oneRange = true
                    log("several ranges: the source answers with the whole file, a request per picture from now on")
                    emptyList()
                }
            }
        } finally { try { d.close() } catch (_: Exception) {} }
    }

    /** Reads the answer to its end, at most [max] bytes (more is not what was asked for: none of it is kept) */
    private fun body(d: androidx.media3.datasource.DataSource, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 shl 10)
        while (true) {
            val r = d.read(buf, 0, buf.size)
            if (r < 0) break
            out.write(buf, 0, r)
            if (out.size() > max) { oneRange = true; return ByteArray(0) }
        }
        return out.toByteArray()
    }

    /** The parts of a multipart/byteranges answer: (where in the film, the bytes) */
    private fun parts(body: ByteArray, boundary: String): List<Pair<Long, ByteArray>> {
        val marker = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val gap = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val out = ArrayList<Pair<Long, ByteArray>>()
        var p = find(body, marker, 0)
        while (p >= 0) {
            p += marker.size
            if (p + 1 < body.size && body[p] == '-'.code.toByte() && body[p + 1] == '-'.code.toByte()) break
            val headEnd = find(body, gap, p)
            if (headEnd < 0) break
            val m = Regex("content-range:\\s*bytes\\s+(\\d+)-(\\d+)/", RegexOption.IGNORE_CASE).find(String(body, p, headEnd - p, Charsets.ISO_8859_1)) ?: break
            val a = m.groupValues[1].toLong()
            val start = headEnd + gap.size
            val end = start + (m.groupValues[2].toLong() - a + 1).toInt()
            if (end > body.size) break
            out += a to body.copyOfRange(start, end)
            p = find(body, marker, end)
        }
        return out
    }

    private fun find(b: ByteArray, what: ByteArray, from: Int): Int {
        var i = from
        while (i <= b.size - what.size) {
            var k = 0
            while (k < what.size && b[i + k] == what[k]) k++
            if (k == what.size) return i
            i++
        }
        return -1
    }

    private val server get() = key.isNotEmpty() && MarqueeServer.connected

    private fun run() {
        while (lengthMs() <= 0) { Thread.sleep(500); if (stopped) return }
        // how many spots the film has is known from its length: the stats show "0/<spots> frames" while waiting
        val spots = (lengthMs() / UNIT_MS).toInt() + 1
        progress = Progress(total = spots, waiting = true)
        // the server may have them already: this title at this length, sent in by any TV. It is our own server on
        // the home network, not the film's source, so this is asked while playback fills its buffer
        var start: Array<ByteArray?>? = null
        if (server) {
            val had = try { askServer() } catch (_: Exception) { null }
            val pictures = had?.bytes?.let { ScrubThumbs.parse(it) }
            if (pictures != null) onPictures(pictures)
            if (pictures != null && had?.final == true) {
                log("reuse: the server had ${pictures.count} pictures, scrub read ${reads.scrubBytes.get()} bytes in ${reads.scrubOpens.get()} opens")
                progress = Progress(final = true)
                return
            }
            // the pictures an earlier play made before it was closed
            start = try { askPart() } catch (_: Exception) { null }
            if (start != null) {
                val n = start.count { it != null }
                showSpots(start)
                progress = Progress(n, start.size, waiting = true)
                log("resumed: $n of ${start.size} pictures from the server")
            }
        }
        // nothing read from the film until playback's buffer is full
        if (stopped || !reads.await()) return
        val length = lengthMs()
        if (length <= 0) throw Cannot("no length")
        progress = Progress(progress.done, progress.total, reading = true)
        val head = turn { fetch(0, HEAD) }
        val keys: Keys = when {
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> mkv(head)
            head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4()
            else -> throw Cannot("not an MKV or MP4 file")
        }
        val indexBytes = reads.scrubBytes.get()
        log("index: $indexBytes bytes in ${reads.scrubOpens.get()} opens")
        var gl: GlOut? = null
        var codec: MediaCodec? = null
        try {
            val w = keys.format.getInteger(MediaFormat.KEY_WIDTH)
            val h = keys.format.getInteger(MediaFormat.KEY_HEIGHT)
            if (w <= 0 || h <= 0) throw Cannot("no picture size")
            gl = GlOut(WIDTH, (((WIDTH.toLong() * h / w).toInt() + 1) and 1.inv()).coerceAtLeast(2), keys.transfer)
            codec = decoder(keys.format, gl.surface) ?: throw Cannot(
                if (keys.format.getString(MediaFormat.KEY_MIME) == DV) "Dolby Vision profile 5, the TV's decoder is busy with playback"
                else "no decoder to spare for ${keys.format.getString(MediaFormat.KEY_MIME)}")
            make(keys, codec, gl, length, indexBytes, start)
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            gl?.release()
            keys.close()
        }
    }

    /** Puts [pics] (one per 10 s spot, null where there is none) on the timeline */
    private fun showSpots(pics: Array<ByteArray?>) {
        val have = pics.indices.filter { pics[it] != null }
        if (have.isEmpty()) return
        onPictures(ScrubThumbs.of(LongArray(have.size) { have[it] * UNIT_MS }, Array(have.size) { pics[have[it]]!! }, "This TV"))
    }

    private fun make(keys: Keys, codec: MediaCodec, gl: GlOut, length: Long, indexBytes: Long, start: Array<ByteArray?>?) {
        val n = (length / UNIT_MS).toInt() + 1
        val pics = arrayOfNulls<ByteArray>(n)
        start?.let { for (i in 0 until minOf(n, it.size)) pics[i] = it[i] }
        val made = HashMap<Long, ByteArray>()
        val each = (COARSE_MS / UNIT_MS).toInt()
        // one a minute first, nearest the spot being watched; then the rest, onward from that spot and round.
        // Aimed again each time making goes on after playback had the line (a pause, a seek, a stall)
        fun aim(now: Int) = (0 until n step each).sortedBy { kotlin.math.abs(it - now) } + (0 until n).map { (now + it) % n }.filter { it % each != 0 }
        // a spot is tried once: made, or skipped when it cannot be; spots an earlier play made are not made again
        val tried = BooleanArray(n) { pics[it] != null }
        val loaded = tried.count { it }
        var done = loaded
        var decodes = 0
        var keyBytes = 0L
        val jpeg = ByteArrayOutputStream(32 shl 10)
        var logged = 0
        fun publish(final: Boolean) {
            val have = (0 until n).count { pics[it] != null }
            if (have == 0) return
            showSpots(pics)
            // the count goes to the log at the first picture, every 10 after it, and at the end
            if (final || logged == 0 || have - logged >= 10) {
                logged = have
                log("pictures $have/$n${if (final) " final" else ""}, decoded $decodes, scrub read ${reads.scrubBytes.get()} bytes in ${reads.scrubOpens.get()} opens, keyframes $keyBytes bytes, index $indexBytes bytes")
            }
        }
        // the pictures made so far go to the server about once a minute, and when the film closes
        var sent = pics.count { it != null }
        var sentAt = SystemClock.elapsedRealtime()
        fun sendPart(why: String) {
            val have = pics.count { it != null }
            if (!server || have <= sent) return
            val bif = ScrubThumbs.partBif(pics, UNIT_MS.toInt()) ?: return
            Thread.interrupted() // a close interrupts this thread; the send still goes
            try { log("part sent ($why): ${putPart(bif, length)}, $have of $n pictures, ${bif.size} bytes"); sent = have } catch (e: Exception) { log("part send failed: ${e.javaClass.simpleName}") }
            sentAt = SystemClock.elapsedRealtime()
        }
        progress = Progress(done, n)
        var finished = false
        try {
            var order = emptyList<Int>()
            var at = 0
            var aimedAt = -1
            // one read at a time, on one connection (Bikram, 2026-12-02: four at once got the home refused by a CDN)
            var reading = false
            while (true) {
                if (stopped) throw Stop()
                // playback has the line: nothing more is read until it gives it back
                if (!reads.clear) { reading = false; log("reads: 0 in flight"); if (!reads.await()) throw Stop() }
                // aimed once the maker may read again, from where the film is then
                if (reads.holds.get() != aimedAt) {
                    aimedAt = reads.holds.get()
                    val pos = positionMs()
                    order = aim((pos / UNIT_MS).toInt().coerceIn(0, n - 1)); at = 0
                    log("aim: ${pos / 1000} s")
                }
                while (at < order.size && tried[order[at]]) at++
                if (at >= order.size) break
                val i = order[at]
                val ms = i * UNIT_MS
                val known = keys.id(ms)
                var picture = if (known >= 0) made[known] else null
                if (picture == null) {
                    // the next spots in the order that still need a keyframe: their keyframes come in the same request
                    val next = ArrayList<Long>()
                    val ids = HashSet<Long>().apply { add(known) }
                    var k = at + 1
                    while (next.size < BATCH - 1 && k < order.size) {
                        val spot = order[k++]
                        if (tried[spot]) continue
                        val id = keys.id(spot * UNIT_MS)
                        if (id >= 0 && (made.containsKey(id) || !ids.add(id))) continue
                        next += spot * UNIT_MS
                    }
                    keys.plan(next)
                    if (!reading) { reading = true; log("reads: 1 in flight") }
                    val frame = try { readKey(keys, ms, aimedAt) } catch (_: Reaim) { continue } catch (e: IOException) {
                        log("picture $i skipped: ${e.javaClass.simpleName}"); null
                    }
                    if (frame != null) {
                        picture = made[frame.id]
                        if (picture == null) {
                            keyBytes += frame.size
                            frame.bytes.position(0).limit(frame.size)
                            decodes++
                            val bitmap = decodeOne(codec, frame, gl)
                            if (bitmap != null) {
                                jpeg.reset()
                                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, jpeg)
                                picture = jpeg.toByteArray()
                                made[frame.id] = picture
                            }
                        }
                    }
                }
                pics[i] = picture
                tried[i] = true
                done++
                if (picture != null && DEBUG_SPOTS) Log.d(SourceReads.TAG, "made spot $i")
                val coarseDone = (0 until n step each).all { tried[it] }
                progress = Progress(done, n, coarse = coarseDone)
                // each picture shows on the timeline as soon as it is made
                if (picture != null) publish(false)
                if (SystemClock.elapsedRealtime() - sentAt >= partEveryMs) sendPart("minute")
            }
            finished = true
        } finally {
            // closed or failed part way: what was made is kept on the server for the next play
            if (!finished) sendPart("close")
        }
        publish(true)
        if (loaded > 0) log("made $decodes pictures, $loaded came from an earlier play")
        progress = Progress(final = true)
        // a set with holes (reads or pictures that failed) stays on this TV: the server would hand it to every TV as the full set
        val real = pics.count { it != null }
        if (real * 100 < n * 95) { log("upload skipped: $real of $n pictures made"); sendPart("holes") }
        else if (key.isNotEmpty() && MarqueeServer.connected && reads.await()) ScrubThumbs.bif(pics, UNIT_MS.toInt())?.let { bif ->
            try { log("upload: ${sendToServer(bif, length)}, ${pics.size} pictures, ${bif.size} bytes") } catch (e: Exception) { log("upload failed: ${e.javaClass.simpleName}") }
        }
    }

    // ---- the server ----

    private fun serverUrl(length: Long, ext: String = ".bif"): okhttp3.HttpUrl? {
        val u = (MarqueeServer.normal(MarqueeServer.address) + "/scrub/$key$ext").toHttpUrlOrNull()?.newBuilder() ?: return null
        if (title.isNotEmpty()) u.addQueryParameter("title", title)
        if (length > 0) u.addQueryParameter("durationMs", length.toString())
        return u.build()
    }

    private class Had(val bytes: ByteArray?, val final: Boolean)

    /** The server's set for this file or title; null when it has none. It is not asked to make one (make=0). */
    private fun askServer(): Had? {
        val u = serverUrl(lengthMs())?.newBuilder()?.addQueryParameter("partial", "1")?.addQueryParameter("make", "0")?.build() ?: return null
        MarqueeServer.http.newCall(Request.Builder().url(u).build()).execute().use { r ->
            return when (r.code) {
                200 -> Had(r.body?.bytes(), r.header("X-Scrub-Final") != "0")
                else -> null
            }
        }
    }

    /** The pictures an earlier play made (one per spot, null where none); null when the server has none */
    private fun askPart(): Array<ByteArray?>? {
        val length = lengthMs()
        val u = serverUrl(length, ".part.bif") ?: return null
        MarqueeServer.http.newCall(Request.Builder().url(u).build()).execute().use { r ->
            if (r.code != 200) return null
            val b = r.body?.bytes() ?: return null
            return ScrubThumbs.spots(b, (length / UNIT_MS).toInt() + 1, UNIT_MS)
        }
    }

    private fun putPart(bif: ByteArray, length: Long): Int {
        val u = serverUrl(length, ".part.bif") ?: return -1
        MarqueeServer.http.newCall(Request.Builder().url(u).put(bif.toRequestBody("application/octet-stream".toMediaType())).build()).execute().use { return it.code }
    }

    private fun sendToServer(bif: ByteArray, length: Long): Int {
        val u = serverUrl(length) ?: return -1
        MarqueeServer.http.newCall(Request.Builder().url(u).put(bif.toRequestBody("application/octet-stream".toMediaType())).build()).execute().use { return it.code }
    }

    // ---- MKV ----

    private class Cue(val ms: Long, val cluster: Long, val rel: Long)

    /** Walks EBML elements in a byte array */
    private class Ebml(val b: ByteArray) {
        /** The element read last: where it starts, its ID, its payload's size and start */
        var at = 0
        var id = 0
        var size = 0L
        var data = 0

        private fun lengthOf(first: Int): Int {
            var n = 1
            var mask = 0x80
            while (n <= 8 && first and mask == 0) { n++; mask = mask shr 1 }
            return if (n > 8) 0 else n
        }

        /** Reads the element header at [p] into [id], [size] (-1: unknown) and [data]; false when it isn't all there */
        fun head(p: Int): Boolean {
            if (p < 0 || p >= b.size) return false
            val n = lengthOf(b[p].toInt() and 0xFF)
            if (n == 0 || n > 4 || p + n >= b.size) return false
            var v = 0
            for (i in 0 until n) v = (v shl 8) or (b[p + i].toInt() and 0xFF)
            val q = p + n
            val first = b[q].toInt() and 0xFF
            val m = lengthOf(first)
            if (m == 0 || q + m > b.size) return false
            var s = (first and (0xFF shr m)).toLong()
            var ones = s == (0xFF shr m).toLong()
            for (i in 1 until m) {
                val x = b[q + i].toInt() and 0xFF
                s = (s shl 8) or x.toLong()
                if (x != 0xFF) ones = false
            }
            at = p
            id = v
            size = if (ones) -1 else s
            data = q + m
            return true
        }

        /** Each element in [a, z): its id, where its payload starts and where it ends (past the array when it's cut short) */
        inline fun each(a: Int, z: Int, f: (id: Int, data: Int, end: Long) -> Unit) {
            var p = a
            while (p < z && head(p)) {
                val end = if (size < 0) z.toLong() else data + size
                f(id, data, end)
                if (end <= p || end > Int.MAX_VALUE) break
                p = end.toInt()
            }
        }

        fun uint(data: Int, end: Long): Long {
            var v = 0L
            for (i in data until minOf(end, b.size.toLong()).toInt()) v = (v shl 8) or (b[i].toLong() and 0xFF)
            return v
        }

        fun float(data: Int, end: Long): Double = when (end - data) {
            4L -> java.lang.Float.intBitsToFloat(uint(data, end).toInt()).toDouble()
            8L -> java.lang.Double.longBitsToDouble(uint(data, end))
            else -> 0.0
        }
    }

    /** The whole element at [position]: from [head] when it is all in there, else read ([guess]: its likely size) */
    private fun element(head: ByteArray, position: Long, guess: Int, cap: Int): ByteArray {
        if (position < head.size) {
            val e = Ebml(head)
            if (e.head(position.toInt()) && e.size >= 0 && e.data + e.size <= head.size) return head.copyOfRange(position.toInt(), (e.data + e.size).toInt())
        }
        var buf = turn { fetch(position, guess) }
        val e = Ebml(buf)
        if (!e.head(0) || e.size < 0) throw Cannot("a broken MKV index")
        val total = e.data + e.size
        if (total > cap) throw Cannot("an MKV index of $total bytes")
        if (total > buf.size) {
            val have = buf.size
            val rest = turn { fetch(position + have, (total - have).toInt()) }
            buf = buf + rest
        }
        if (buf.size < total) throw Cannot("a cut-off MKV index")
        return if (buf.size.toLong() == total) buf else buf.copyOf(total.toInt())
    }

    private fun mkv(head: ByteArray): Keys {
        val e = Ebml(head)
        if (!e.head(0) || e.id != 0x1A45_DFA3 || e.size < 0) throw Cannot("not an MKV file")
        if (!e.head((e.data + e.size).toInt()) || e.id != 0x1853_8067) throw Cannot("an MKV with no Segment")
        val segData = e.data
        // SeekHead: where Info, Tracks and Cues are
        val seek = HashMap<Int, Long>()
        var inHead = true
        e.each(segData, head.size) { id, data, end ->
            if (id == 0x1F43_B675) inHead = false
            // (met on the way, before any SeekHead names them)
            if (inHead && (id == 0x1549_A966 || id == 0x1654_AE6B || id == 0x1C53_BB6B) && id !in seek) seek[id] = e.at.toLong()
            if (inHead && id == 0x114D_9B74 && end <= head.size) Ebml(head).each(data, end.toInt()) { sid, sdata, send ->
                if (sid == 0x4DBB && send <= head.size) {
                    var kid = 0
                    var pos = -1L
                    Ebml(head).each(sdata, send.toInt()) { fid, fdata, fend ->
                        when (fid) {
                            0x53AB -> kid = Ebml(head).uint(fdata, fend).toInt()
                            0x53AC -> pos = Ebml(head).uint(fdata, fend)
                        }
                    }
                    if (kid != 0 && pos >= 0 && kid !in seek) seek[kid] = segData + pos
                }
            }
        }
        val infoAt = seek[0x1549_A966] ?: throw Cannot("an MKV with no Info")
        val tracksAt = seek[0x1654_AE6B] ?: throw Cannot("an MKV with no Tracks")
        val cuesAt = seek[0x1C53_BB6B] ?: throw Cannot("an MKV with no Cues")

        val info = element(head, infoAt, 4 shl 10, 1 shl 20)
        var scale = 1_000_000L
        Ebml(info).let { x -> x.head(0); x.each(x.data, info.size) { id, data, end -> if (id == 0x2AD7B1) scale = x.uint(data, end) } }

        val tracks = element(head, tracksAt, 16 shl 10, 4 shl 20)
        var video = -1L
        var codecId = ""
        var w = 0
        var h = 0
        var transfer = 0
        var dvProfile = -1
        var packed = false
        var codecPrivate: ByteArray? = null
        Ebml(tracks).let { x ->
            x.head(0)
            x.each(x.data, tracks.size) { id, data, end ->
                if (id == 0xAE && video < 0 && end <= tracks.size) {
                    var num = -1L
                    var kind = 0L
                    var cid = ""
                    var tw = 0
                    var th = 0
                    var ttransfer = 0
                    var tdv = -1
                    var tpacked = false
                    var tprivate: ByteArray? = null
                    Ebml(tracks).each(data, end.toInt()) { fid, fdata, fend ->
                        val y = Ebml(tracks)
                        when (fid) {
                            0xD7 -> num = y.uint(fdata, fend)
                            0x83 -> kind = y.uint(fdata, fend)
                            0x86 -> if (fend - fdata <= 64) cid = String(tracks, fdata, (fend - fdata).toInt(), Charsets.ISO_8859_1)
                            0x63A2 -> tprivate = tracks.copyOfRange(fdata, fend.toInt())
                            0x6D80 -> tpacked = true
                            // BlockAdditionMapping: a Dolby Vision configuration record (dvcC / dvvC) names the profile
                            0x41E4 -> {
                                var type = 0L
                                var extra: ByteArray? = null
                                y.each(fdata, fend.toInt()) { bid, bdata, bend ->
                                    when (bid) {
                                        0x41E7 -> type = Ebml(tracks).uint(bdata, bend)
                                        0x41ED -> extra = tracks.copyOfRange(bdata, bend.toInt())
                                    }
                                }
                                val e = extra
                                if ((type == fourcc("dvcC") || type == fourcc("dvvC")) && e != null && e.size > 2) tdv = (e[2].toInt() and 0xFE) shr 1
                            }
                            0xE0 -> y.each(fdata, fend.toInt()) { vid, vdata, vend ->
                                when (vid) {
                                    0xB0 -> tw = Ebml(tracks).uint(vdata, vend).toInt()
                                    0xBA -> th = Ebml(tracks).uint(vdata, vend).toInt()
                                    0x55B0 -> Ebml(tracks).each(vdata, vend.toInt()) { cidd, cdata, cend ->
                                        if (cidd == 0x55BA) ttransfer = when (Ebml(tracks).uint(cdata, cend)) {
                                            16L -> MediaFormat.COLOR_TRANSFER_ST2084
                                            18L -> MediaFormat.COLOR_TRANSFER_HLG
                                            else -> 0
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (kind == 1L) { video = num; codecId = cid; w = tw; h = th; transfer = ttransfer; dvProfile = tdv; packed = tpacked; codecPrivate = tprivate }
                }
            }
        }
        if (video < 0) throw Cannot("an MKV with no video track")
        if (packed) throw Cannot("an MKV video track with content encoding")
        val priv = codecPrivate ?: throw Cannot("an MKV video track with no codec data")
        val format: MediaFormat
        val nal: Int
        when (codecId) {
            "V_MPEGH/ISO/HEVC" -> {
                val c = HevcConfig.parse(ParsableByteArray(priv))
                format = MediaFormat.createVideoFormat("video/hevc", w, h)
                MediaFormatUtil.setCsdBuffers(format, c.initializationData)
                nal = c.nalUnitLengthFieldLength
            }
            "V_MPEG4/ISO/AVC" -> {
                val c = AvcConfig.parse(ParsableByteArray(priv))
                format = MediaFormat.createVideoFormat("video/avc", w, h)
                MediaFormatUtil.setCsdBuffers(format, c.initializationData)
                nal = c.nalUnitLengthFieldLength
            }
            else -> throw Cannot("the codec $codecId")
        }

        val cuesRaw = element(head, cuesAt, 256 shl 10, 16 shl 20)
        val cues = ArrayList<Cue>()
        Ebml(cuesRaw).let { x ->
            x.head(0)
            x.each(x.data, cuesRaw.size) { id, data, end ->
                if (id == 0xBB && end <= cuesRaw.size) {
                    var t = -1L
                    var cluster = -1L
                    var rel = -1L
                    Ebml(cuesRaw).each(data, end.toInt()) { fid, fdata, fend ->
                        when (fid) {
                            0xB3 -> t = Ebml(cuesRaw).uint(fdata, fend)
                            0xB7 -> {
                                var track = -1L
                                var c = -1L
                                var r = -1L
                                Ebml(cuesRaw).each(fdata, fend.toInt()) { gid, gdata, gend ->
                                    when (gid) {
                                        0xF7 -> track = Ebml(cuesRaw).uint(gdata, gend)
                                        0xF1 -> c = Ebml(cuesRaw).uint(gdata, gend)
                                        0xF0 -> r = Ebml(cuesRaw).uint(gdata, gend)
                                    }
                                }
                                if (track == video && c >= 0 && cluster < 0) { cluster = c; rel = r }
                            }
                        }
                    }
                    if (t >= 0 && cluster >= 0) cues.add(Cue(t * scale / 1_000_000, cluster, rel))
                }
            }
        }
        if (cues.isEmpty()) throw Cannot("an MKV with no video cues")
        cues.sortBy { it.ms }
        log("mkv: $codecId ${w}x$h transfer=$transfer${if (dvProfile >= 0) " dolby vision $dvProfile" else ""}, ${cues.size} cues, ${cues.count { it.rel >= 0 }} with a block position")
        // profile 5 has no picture an ordinary decoder can colour right (its colours are Dolby's own): only the TV's
        // Dolby Vision decoder can make it, if playback leaves one free
        if (dvProfile == 5) dv5(format)
        return MkvKeys(format, transfer, segData.toLong(), video, nal, cues)
    }

    private inner class MkvKeys(
        override val format: MediaFormat,
        override val transfer: Int,
        private val segData: Long,
        private val video: Long,
        private val nal: Int,
        private val cues: List<Cue>,
    ) : Keys {
        /** How big keyframe blocks have been: the next read asks for a little more than that */
        private var sizes = 0L
        private var count = 0
        /** How long the cluster's own header was last time: where the search for the block starts */
        private var lastSkip = 7
        /** The spots read after this one ([plan]) */
        private var next: List<Long> = emptyList()

        override fun plan(next: List<Long>) { this.next = next }

        private fun at(ms: Long): Int {
            var lo = 0
            var hi = cues.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (cues[mid].ms <= ms) lo = mid else hi = mid - 1
            }
            return lo
        }

        override fun id(ms: Long) = at(ms).toLong()

        override fun read(ms: Long): Frame? {
            val i = at(ms)
            val c = cues[i]
            val guess = if (count == 0) FIRST_BLOCK else (sizes / count * 5 / 4).toInt().coerceIn(8 shl 10, 1 shl 20)
            // this keyframe and the next ones in one request, unless the last one brought it already
            if (c.rel >= 0 && got.none { start(c) >= it.first && start(c) < it.first + it.second.size }) {
                val batch = (listOf(c) + next.map { cues[at(it)] }).filter { it.rel >= 0 }.distinctBy { start(it) }.take(BATCH)
                fetchMany(batch.map { start(it) to guess + 8 })
            }
            val block = (if (c.rel >= 0) byPosition(c, guess) else null) ?: fromClusterStart(c, guess) ?: return null
            sizes += block.size
            count++
            val size = annexB(block, nal) ?: return null
            return Frame(ByteBuffer.wrap(block), size, c.ms * 1000, i.toLong())
        }

        /**
         * The block the cue points at. Its place is [Cue.rel] bytes into the cluster's payload, and the payload starts
         * after the cluster's 4-byte ID and a size of 1 to 8 bytes, so the block starts 5 to 12 bytes past the cluster's
         * start plus rel. One read covers all eight; the right one is a block of the video track holding whole NAL units.
         */
        private fun start(c: Cue) = segData + c.cluster + 5 + c.rel

        private fun byPosition(c: Cue, guess: Int): ByteArray? {
            val from = start(c)
            var buf = fetch(from, guess + 8)
            for (skip in listOf(lastSkip) + (0..7).filter { it != lastSkip }) {
                val e = Ebml(buf)
                if (!e.head(skip) || (e.id != 0xA3 && e.id != 0xA0) || e.size <= 4 || e.size > MAX_BLOCK) continue
                val total = e.data + e.size
                val f = frameIn(buf, e.id, e.data, minOf(total, buf.size.toLong()).toInt(), total) ?: continue
                // (bytes that only look like a block are told apart before anything more is read: its first NAL unit must fit)
                if (f[0] + nal > buf.size || nalLength(buf, f[0].toInt(), nal).let { it <= 0 || f[0] + nal + it > f[1] }) continue
                if (total > buf.size) buf = buf + fetch(from + buf.size, (total - buf.size).toInt())
                if (buf.size < total) continue
                val frame = buf.copyOfRange(f[0].toInt(), f[1].toInt())
                if (!wholeNals(frame, nal)) continue
                lastSkip = skip
                return frame
            }
            return null
        }

        /**
         * Where the video frame starts and ends inside the SimpleBlock or BlockGroup whose payload is at [data] and whose
         * end is [total] ([have]: how much of it is in [b]); null when it is not a keyframe of the video track
         */
        private fun frameIn(b: ByteArray, id: Int, data: Int, have: Int, total: Long): LongArray? {
            var p = data
            var end = total
            if (id == 0xA0) {
                // the Block comes first in its group; what follows it (a duration, additions) is not picture
                val e = Ebml(b)
                if (!e.head(p) || e.id != 0xA1 || e.size <= 4 || e.data + e.size > total) return null
                p = e.data
                end = e.data + e.size
            }
            if (p >= have) return null
            val first = b[p].toInt() and 0xFF
            var n = 1
            var mask = 0x80
            while (n <= 8 && first and mask == 0) { n++; mask = mask shr 1 }
            if (n > 8 || p + n + 3 > have) return null
            var track = (first and (0xFF shr n)).toLong()
            for (k in 1 until n) track = (track shl 8) or (b[p + k].toLong() and 0xFF)
            if (track != video) return null
            val flags = b[p + n + 2].toInt() and 0xFF
            // laced frames are not video; a SimpleBlock says itself whether it is a keyframe, a group the cue points at is one
            if (flags and 0x06 != 0) return null
            if (id == 0xA3 && flags and 0x80 == 0) return null
            return longArrayOf((p + n + 3).toLong(), end)
        }

        /** No block position in the cue (or it led nowhere): the cluster is read from its start up to the video keyframe */
        private fun fromClusterStart(c: Cue, guess: Int): ByteArray? {
            val from = segData + c.cluster
            var buf = fetch(from, guess + 64)
            val e = Ebml(buf)
            if (!e.head(0) || e.id != 0x1F43_B675) return null
            var p = e.data
            while (true) {
                if (p + 16 > buf.size) {
                    if (buf.size > MAX_BLOCK * 2) return null
                    val more = fetch(from + buf.size, maxOf(guess, p + 16 - buf.size))
                    if (more.isEmpty()) return null
                    buf = buf + more
                    continue
                }
                val x = Ebml(buf)
                if (!x.head(p) || x.size < 0) return null
                val total = x.data + x.size
                if (x.id == 0x1F43_B675) return null
                if (x.id == 0xA3 || x.id == 0xA0) {
                    val f = frameIn(buf, x.id, x.data, minOf(total, buf.size.toLong()).toInt(), total)
                    if (f != null) {
                        if (x.size > MAX_BLOCK) return null
                        if (total > buf.size) buf = buf + fetch(from + buf.size, (total - buf.size).toInt())
                        if (buf.size < total) return null
                        return buf.copyOfRange(f[0].toInt(), f[1].toInt()).takeIf { wholeNals(it, nal) }
                    }
                }
                if (total > MAX_BLOCK * 2) return null
                p = total.toInt()
            }
        }
    }

    private fun nalLength(b: ByteArray, at: Int, nal: Int): Int {
        var len = 0
        for (k in 0 until nal) len = (len shl 8) or (b[at + k].toInt() and 0xFF)
        return len
    }

    /** True when [b] is NAL units one after another, each behind its [nal]-byte length, with nothing left over */
    private fun wholeNals(b: ByteArray, nal: Int): Boolean {
        var p = 0
        var units = 0
        while (p + nal <= b.size) {
            var len = 0
            for (k in 0 until nal) len = (len shl 8) or (b[p + k].toInt() and 0xFF)
            if (len <= 0 || p + nal + len > b.size) return false
            p += nal + len
            units++
        }
        return p == b.size && units > 0
    }

    /** Turns the lengths before each NAL unit into start codes, in place; the frame's new size (null: not possible) */
    private fun annexB(b: ByteArray, nal: Int): Int? {
        if (nal != 4 && nal != 3) return null
        var p = 0
        while (p + nal <= b.size) {
            var len = 0
            for (k in 0 until nal) len = (len shl 8) or (b[p + k].toInt() and 0xFF)
            for (k in 0 until nal - 1) b[p + k] = 0
            b[p + nal - 1] = 1
            p += nal + len
        }
        return b.size
    }

    // ---- MP4 ----

    /** How much of the film one MP4 read may ask the source for: a little over the last keyframe's size */
    @Volatile private var window = 1L shl 20

    /**
     * Media3's MP4 reader opens the film "from here to its end", so the source would keep sending long after the
     * keyframe is in. This asks for [window] bytes at a time instead, and for the next piece only when the reader
     * really reads that far (a long index, a keyframe bigger than the last).
     */
    private val pieces = DataSource.Factory {
        val d = reads.scrub.createDataSource()
        object : DataSource by d {
            private var whole: DataSpec? = null
            private var at = 0L
            private var asked = 0L
            private var got = 0L
            private fun piece(spec: DataSpec) {
                asked = window
                got = 0
                d.open(spec.buildUpon().setPosition(at).setLength(asked).build())
            }
            override fun open(dataSpec: DataSpec): Long {
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) { whole = null; return d.open(dataSpec) }
                whole = dataSpec
                at = dataSpec.position
                piece(dataSpec)
                return C.LENGTH_UNSET.toLong()
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val spec = whole ?: return d.read(buffer, offset, length)
                var n = d.read(buffer, offset, length)
                if (n == C.RESULT_END_OF_INPUT) {
                    if (got < asked) return n // the source had less than asked: the film ends here
                    try { d.close() } catch (_: IOException) {}
                    try { piece(spec) } catch (e: IOException) {
                        if (androidx.media3.datasource.DataSourceException.isCausedByPositionOutOfRange(e)) return C.RESULT_END_OF_INPUT
                        throw e
                    }
                    n = d.read(buffer, offset, length)
                }
                if (n > 0) { at += n; got += n }
                return n
            }
        }
    }

    private fun mp4(): Keys {
        var ex: MediaExtractorCompat? = null
        turn {
            val x = MediaExtractorCompat(DefaultExtractorsFactory(), pieces)
            try { x.setDataSource(uri, 0) } catch (e: IOException) { x.release(); throw e }
            ex = x
        }
        val x = ex!!
        var track = -1
        for (i in 0 until x.trackCount) if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) { track = i; break }
        if (track < 0) { x.release(); throw Cannot("an MP4 with no video track") }
        val made = x.getTrackFormat(track)
        val mime = made.getString(MediaFormat.KEY_MIME).orEmpty()
        // a Dolby Vision track is decoded as the HEVC it carries; profile 5 has no picture an ordinary decoder can colour right
        if (mime == "video/dolby-vision") {
            if (made.containsKey(MediaFormat.KEY_PROFILE) && made.getInteger(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn) {
                if (dvDecoders().isEmpty()) { x.release(); throw Cannot("Dolby Vision profile 5") }
            } else made.setString(MediaFormat.KEY_MIME, "video/hevc")
        }
        else if (mime != "video/hevc" && mime != "video/avc") { x.release(); throw Cannot("the codec $mime") }
        x.selectTrack(track)
        val transfer = if (made.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) made.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
        log("mp4: $mime ${made.getInteger(MediaFormat.KEY_WIDTH)}x${made.getInteger(MediaFormat.KEY_HEIGHT)} transfer=$transfer")
        val sample = ByteBuffer.allocateDirect(MAX_BLOCK)
        return object : Keys {
            override val format = made
            override val transfer = transfer
            override fun id(ms: Long) = -1L
            override fun read(ms: Long): Frame? {
                val holdsBefore = reads.holds.get()
                x.seekTo(ms * 1000, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                // (the reader swallows a failed read and says "no sample": a read that playback cut is tried again)
                val need = x.sampleSize
                if (stopped) throw Stop()
                if (need < 0) { if (!reads.clear || reads.holds.get() != holdsBefore || reads.noRanges) throw IOException("read cut"); return null }
                if (need > sample.capacity()) return null
                sample.clear()
                val size = x.readSampleData(sample, 0)
                if (size <= 0) { if (!reads.clear || reads.holds.get() != holdsBefore) throw IOException("read cut"); return null }
                val pts = x.sampleTime
                window = (size * 5L / 4).coerceIn(128L shl 10, 4L shl 20)
                return Frame(sample, size, pts, pts)
            }
            override fun close() { x.release() }
        }
    }

    /** The TV's Dolby Vision decoders that read profile 5 (none on most TVs and on the emulator) */
    private fun dvDecoders() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
        !info.isEncoder && !info.name.endsWith(".secure") && info.supportedTypes.any { it.equals(DV, ignoreCase = true) } &&
            try { info.getCapabilitiesForType(DV).profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn } } catch (_: Exception) { false }
    }

    /** A profile 5 HEVC track as the Dolby Vision decoder takes it; no Dolby Vision decoder at all: no pictures */
    private fun dv5(format: MediaFormat) {
        if (dvDecoders().isEmpty()) throw Cannot("Dolby Vision profile 5")
        format.setString(MediaFormat.KEY_MIME, DV)
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn)
    }

    /** A four-letter code as the number MKV stores it ("dvcC") */
    private fun fourcc(s: String): Long = s.fold(0L) { n, ch -> (n shl 8) or ch.code.toLong() }

    // ---- decoding ----

    /** A decoder for [format] drawing into [surface]: the TV's hardware ones first, each tried in turn (the film itself holds one) */
    private fun decoder(format: MediaFormat, surface: Surface): MediaCodec? {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        // Dolby Vision profile 5: one try of the decoders that read it (the TV may have only one, held by playback)
        val all = if (mime == DV) dvDecoders() else MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && !info.name.endsWith(".secure") && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        fun software(name: String) = name.startsWith("OMX.google.") || name.startsWith("c2.android.")
        // hardware only: a software decoder would take this TV's CPU from playback. Debug builds (the emulator
        // tests, which have no hardware decoder to spare) may fall back to software after the hardware ones
        format.setInteger(MediaFormat.KEY_PRIORITY, 1)
        val allowed = if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) all.sortedBy { software(it.name) } else all.filterNot { software(it.name) }
        for (info in allowed) {
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createByCodecName(info.name)
                c.configure(format, surface, null, 0)
                c.start()
                log(if (mime == DV) "dv decoder: opened ${info.name}" else "decoder: ${info.name}")
                return c
            } catch (e: Throwable) {
                log(if (mime == DV) "dv decoder: refused ${info.name} ${e.javaClass.simpleName}${(e as? MediaCodec.CodecException)?.let { " ${it.errorCode}" } ?: ""}"
                    else "decoder ${info.name} refused: ${e.javaClass.simpleName}")
                try { c?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    /** One keyframe in, one picture out: the keyframe, then end-of-stream so the decoder gives it up, then a flush for the next */
    private fun decodeOne(c: MediaCodec, frame: Frame, gl: GlOut): Bitmap? {
        val inAt = c.dequeueInputBuffer(2_000_000)
        if (inAt < 0) return null
        val input = c.getInputBuffer(inAt) ?: return null
        input.clear()
        if (frame.size > input.capacity()) { c.queueInputBuffer(inAt, 0, 0, frame.ptsUs, 0); c.flush(); return null }
        input.put(frame.bytes)
        c.queueInputBuffer(inAt, 0, frame.size, frame.ptsUs, 0)
        val endAt = c.dequeueInputBuffer(2_000_000)
        if (endAt >= 0) c.queueInputBuffer(endAt, 0, 0, frame.ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val info = MediaCodec.BufferInfo()
        var got: Bitmap? = null
        val until = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < until) {
            if (stopped) throw Stop() // the film is ending: the decoder goes back at once, the next film may need it
            val out = c.dequeueOutputBuffer(info, 100_000)
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { gl.follow(c.outputFormat); continue }
            if (out < 0) continue
            val show = info.size > 0 && got == null
            if (show) gl.expect()
            c.releaseOutputBuffer(out, show)
            if (show) { if (gl.await(2_000)) got = gl.grab() else gl.drop() }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        c.flush()
        return got
    }

    /** An off-screen GL surface the decoder draws into, scaled by the GPU to [w] x [h] and read back as a bitmap */
    private class GlOut(val w: Int, val h: Int, private var transfer: Int) {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val pbuffer: android.opengl.EGLSurface
        private val texture: Int
        private var program = 0
        private var plain = 0
        private var toned = 0
        private var hlg = 0
        /** Started last in init, so a GL setup that fails leaves no thread behind */
        private val frames: HandlerThread
        private val lock = Object()
        private var ready = false
        private val st: SurfaceTexture
        val surface: Surface
        private val matrix = FloatArray(16)
        /** The one bitmap every picture is read into (the caller encodes it before the next) */
        private val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        private val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        // x, y, u, v: v flipped so the rows read back top first
        private val quad = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)); position(0)
        }

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, configs, 0, 1, n, 0)
            check(n[0] > 0) { "no EGL config" }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texture = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            // both shaders are built, so a TV that cannot compile the HDR one says so on any film
            val plain = try { link(PLAIN) } catch (e: Throwable) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, pbuffer); EGL14.eglDestroyContext(display, context)
                throw e
            }
            this.plain = plain
            toned = try { link(TONED) } catch (e: IllegalStateException) { Log.i(SourceReads.TAG, "no HDR shader: ${e.message}"); 0 }
            hlg = try { link(HLG) } catch (e: IllegalStateException) { Log.i(SourceReads.TAG, "no HLG shader: ${e.message}"); 0 }
            pick("container")
            frames = HandlerThread("ScrubMakerFrames").apply { start() }
            st = SurfaceTexture(texture)
            st.setOnFrameAvailableListener({ synchronized(lock) { ready = true; lock.notifyAll() } }, Handler(frames.looper))
            surface = Surface(st)
        }

        private fun link(fragment: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER,
                "attribute vec4 aPos; attribute vec4 aTex; uniform mat4 uTex; varying vec2 vTex; void main() { gl_Position = aPos; vTex = (uTex * aTex).xy; }"))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "GL program: " + GLES20.glGetProgramInfoLog(p) }
            return p
        }

        private fun shader(type: Int, code: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, code)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "GL shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }

        /** The shader for [transfer]: PQ (HDR10, Dolby Vision 8.1) and HLG are toned to an ordinary picture */
        private fun pick(from: String) {
            program = when {
                transfer == MediaFormat.COLOR_TRANSFER_ST2084 && toned != 0 -> toned
                transfer == MediaFormat.COLOR_TRANSFER_HLG && hlg != 0 -> hlg
                else -> plain
            }
            Log.i(SourceReads.TAG, "colour: transfer $transfer from the $from, shader ${when (program) { toned -> "pq"; hlg -> "hlg"; else -> "plain" }}")
        }

        /** The decoder's own output format: its transfer (read from the stream itself) wins over the container's */
        fun follow(format: MediaFormat) {
            if (!format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) return
            val t = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            if (t == transfer || t == 0) return
            transfer = t
            pick("decoder")
        }

        fun expect() { synchronized(lock) { ready = false } }

        /** A frame that came too late: latched and thrown away, so the next spot never shows it */
        fun drop() { try { st.updateTexImage() } catch (_: Throwable) {} }

        fun await(ms: Long): Boolean {
            val until = SystemClock.elapsedRealtime() + ms
            synchronized(lock) {
                while (!ready) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0) return false
                    lock.wait(left)
                }
            }
            return true
        }

        fun grab(): Bitmap {
            st.updateTexImage()
            st.getTransformMatrix(matrix)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(program)
            val pos = GLES20.glGetAttribLocation(program, "aPos")
            val tex = GLES20.glGetAttribLocation(program, "aTex")
            quad.position(0)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(pos)
            quad.position(2)
            GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(tex)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, matrix, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTex"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            pixels.position(0)
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            pixels.position(0)
            out.copyPixelsFromBuffer(pixels)
            return out
        }

        fun release() {
            try { surface.release(); st.release() } catch (_: Throwable) {}
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
            frames.quitSafely()
        }

        private companion object {
            const val HEAD = "#extension GL_OES_EGL_image_external : require\n#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\nvarying vec2 vTex; uniform samplerExternalOES sTex;\n"
            const val PLAIN = HEAD + "void main() { gl_FragColor = texture2D(sTex, vTex); }"
            // Light (1.0 = 100 nits, BT.2020) to an ordinary picture: BT.2020 to BT.709, then the brightest channel
            // rolled off from 0.3 towards 1000 nits (the Moebius curve, as ffmpeg's tonemap=mobius), the colour kept,
            // then the usual gamma
            const val TONE = "vec4 tone(vec3 l) {\n" +
                "  l = max(mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187) * l, 0.0);\n" +
                "  float s = max(max(l.r, l.g), max(l.b, 1e-6));\n" +
                "  float m = s <= 0.3 ? s : 1.054445 * (s - 0.085353) / (s + 0.454444);\n" +
                "  return vec4(pow(clamp(l * (m / s), 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);\n" +
                "}\n"
            // HDR10 and Dolby Vision 8.1 (PQ): PQ to light
            const val TONED = HEAD + TONE +
                "void main() {\n" +
                "  vec3 e = clamp(texture2D(sTex, vTex).rgb, 0.0, 1.0);\n" +
                "  vec3 p = pow(e, vec3(1.0 / 78.84375));\n" +
                "  gl_FragColor = tone(pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * 100.0);\n" +
                "}"
            // HLG: to scene light, then the display light of a 1000-nit screen (system gamma 1.2)
            const val HLG = HEAD + TONE +
                "vec3 scene(vec3 e) {\n" +
                "  vec3 lo = e * e / 3.0;\n" +
                "  vec3 hi = (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;\n" +
                "  return mix(lo, hi, step(0.5, e));\n" +
                "}\n" +
                "void main() {\n" +
                "  vec3 s = scene(clamp(texture2D(sTex, vTex).rgb, 0.0, 1.0));\n" +
                "  float y = max(dot(s, vec3(0.2627, 0.6780, 0.0593)), 1e-6);\n" +
                "  gl_FragColor = tone(s * pow(y, 0.2) * 10.0);\n" +
                "}"
        }
    }

    companion object {
        /** The first read of a film: enough for an MKV's SeekHead, Info and Tracks, or to tell an MP4 */
        private const val HEAD = 16 shl 10
        /** The first keyframe read, before any size is known */
        private const val FIRST_BLOCK = 32 shl 10
        private const val MAX_BLOCK = 8 shl 20
        private const val WIDTH = 320
        private const val UNIT_MS = 10_000L
        private const val COARSE_MS = 60_000L
        private const val DV = "video/dolby-vision"
        /** Keyframes read at once while the maker has the line (paused, or playback's buffer full); one decoder takes them */
        /** Keyframes asked for in one request: several pictures a request, few requests */
        private const val BATCH = 4
        /** "made spot <n>" for each picture: debug builds, or log.tag.ScrubMaker DEBUG */
        private val DEBUG_SPOTS get() = com.notdxbi.dxbi.tv.BuildConfig.DEBUG || Log.isLoggable(SourceReads.TAG, Log.DEBUG)
        /** How often the pictures made so far go to the server */
        const val PART_EVERY_MS = 60_000L
    }
}
