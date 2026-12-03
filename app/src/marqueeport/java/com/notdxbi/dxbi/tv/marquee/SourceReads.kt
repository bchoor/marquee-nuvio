package com.notdxbi.dxbi.tv.marquee

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The one place every read of a film goes through, so playback and scrub pictures never fight over the source
 * (Bikram, 2026-12-01: a server making pictures on its own connections clogged the link when the film was moved).
 * - [playback] is the player's own way in: never held back.
 * - [scrub] is the picture maker's: one read at a time, and only while playback has what it needs ([clear]).
 *   At most one request starts every [GAP_MS] (3 a second), and a source that refuses the maker once ([Refused])
 *   is never asked by it again in this play: a CDN that blocks the home's address would block playback too.
 *   The moment playback needs the line ([hold]: a seek, a stall, the buffer running low) the read in flight is
 *   cut ([cut]) and nothing more starts until [free].
 */
@OptIn(UnstableApi::class)
class SourceReads(
    /** The player's data source */
    val playback: DataSource.Factory,
    /** The same source for the maker, on connections of its own */
    scrubUp: DataSource.Factory,
    /** Cuts the maker's read in flight (cancels its calls, closes its idle connection); safe from any thread */
    private val cut: () -> Unit,
    /** Ends the maker's connections for good (the player closed) */
    private val shut: () -> Unit = {},
) {
    @Volatile var clear = false
        private set
    @Volatile private var heldAt = 0L
    @Volatile private var closed = false
    private val lock = Object()

    /** Bytes the maker read, and how many times it opened the source */
    val scrubBytes = AtomicLong()
    val scrubOpens = AtomicInteger()

    /** Counts every hold: a read that began before a hold and ended after it is a cut read, even if the line is clear again */
    val holds = AtomicInteger()

    /** The source answered a range request with the whole file: no pictures can be made from it */
    @Volatile var noRanges = false
        private set

    /** The host that refused the maker (a refused connection, or 401, 403, 429, 451, 503, 509); null while none has */
    @Volatile var refused: String? = null
        private set
    private var lastOpen = 0L
    private val gap = Object()

    /** Thrown to the maker once the source refused it: nothing more is read for pictures in this play */
    class Refused(host: String) : IOException("$host refused")

    /** Thrown to the maker when playback took the line back */
    class Held(val afterMs: Long) : IOException("playback needs the line")

    /** Playback needs the line: [why] is for the log */
    fun hold(why: String) {
        if (!clear) return
        clear = false
        holds.incrementAndGet()
        heldAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "held: $why")
        cut()
    }

    /** Playback has what it needs again */
    fun free(why: String) {
        if (clear || closed) return
        Log.i(TAG, "free: $why")
        synchronized(lock) { clear = true; lock.notifyAll() }
    }

    fun close() {
        closed = true
        clear = false
        cut()
        shut()
        synchronized(lock) { lock.notifyAll() }
    }

    /** Waits until the maker may read; false when the player closed */
    fun await(): Boolean {
        synchronized(lock) { while (!clear && !closed) lock.wait(1_000) }
        return !closed
    }

    private fun held() = Held(SystemClock.elapsedRealtime() - heldAt)

    val scrub: DataSource.Factory = DataSource.Factory {
        val d = scrubUp.createDataSource()
        object : DataSource by d {
            override fun open(dataSpec: DataSpec): Long {
                refused?.let { throw Refused(it) }
                if (!clear) throw held()
                // never more than 3 requests a second to the film's host
                synchronized(gap) {
                    val wait = lastOpen + GAP_MS - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                    lastOpen = SystemClock.elapsedRealtime()
                }
                if (!clear) throw held()
                scrubOpens.incrementAndGet()
                // (for the emulator test: `setprop log.tag.ScrubMaker DEBUG`; where in the file, never its address)
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "read ${dataSpec.position}+${dataSpec.length}")
                val length = try { d.open(dataSpec) } catch (e: IOException) {
                    if (!clear) throw held()
                    if (refusal(e)) {
                        val host = (e as? HttpDataSource.HttpDataSourceException)?.dataSpec?.uri?.host ?: dataSpec.uri.host ?: "the source"
                        stop(host)
                        throw Refused(host)
                    }
                    throw e
                }
                // a hold that came while the request was being made: the answer is dropped at once
                if (!clear) { try { d.close() } catch (_: IOException) {}; throw held() }
                // a server that ignores Range sends the whole file from its start: reading a spot would read everything before it
                if (dataSpec.position > 0 && d.responseHeaders.keys.none { it.equals("Content-Range", ignoreCase = true) }) {
                    noRanges = true
                    try { d.close() } catch (_: IOException) {}
                    throw IOException("the source does not serve ranges")
                }
                return length
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!clear) throw held()
                val n = try { d.read(buffer, offset, length) } catch (e: IOException) { if (!clear) throw held(); throw e }
                if (n > 0) scrubBytes.addAndGet(n.toLong())
                return n
            }
        }
    }

    /** The source said no to the maker: logged once (the host only, never the address), and no request follows */
    private fun stop(host: String) {
        synchronized(gap) {
            if (refused != null) return
            refused = host
        }
        Log.i(TAG, "stopped reading: $host refused")
    }

    companion object {
        const val TAG = "ScrubMaker"
        /** The least time between two of the maker's requests: 3 a second at most */
        const val GAP_MS = 350L
        private val REFUSING = setOf(401, 403, 429, 451, 503, 509)

        /** A refused connection, or an answer that says the host does not want these requests */
        fun refusal(e: Throwable): Boolean {
            if (e is HttpDataSource.InvalidResponseCodeException && e.responseCode in REFUSING) return true
            var c: Throwable? = e
            while (c != null) {
                if (c is java.net.ConnectException || c is java.net.NoRouteToHostException) return true
                c = c.cause
            }
            return false
        }
    }
}
