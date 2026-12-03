package com.notdxbi.dxbi.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput

/**
 * Measured bitrates for the stats panel. Most files (MKV above all) don't record a bitrate per track,
 * so this counts the bytes of every video and audio sample as the player reads it from the file, per
 * track, over the last 10 s of the film. The real files are wrapped, not changed: every call goes on
 * to the player's own extractor and track as before.
 */
@UnstableApi
object Bitrates {
    private class Meter {
        val times = ArrayDeque<Long>()
        val sizes = ArrayDeque<Int>()
        var sum = 0L
    }

    private val meters = HashMap<String, Meter>()

    fun reset() = synchronized(meters) { meters.clear() }

    private fun add(key: String, timeUs: Long, size: Int) = synchronized(meters) {
        val m = meters.getOrPut(key) { Meter() }
        // a jump back of more than 2 s is a seek: start over (frames out of order are only a little back)
        if (m.times.isNotEmpty() && timeUs < m.times.last() - 2_000_000) { m.times.clear(); m.sizes.clear(); m.sum = 0 }
        m.times.addLast(timeUs); m.sizes.addLast(size); m.sum += size
        while (m.times.size > 2 && timeUs - m.times.first() > 10_000_000) { m.times.removeFirst(); m.sum -= m.sizes.removeFirst() }
    }

    /** Bits a second of this track (its Format id) over what was read lately, or 0 before there's a second of it */
    fun of(formatId: String?): Long = synchronized(meters) {
        val m = meters[formatId ?: return 0] ?: return 0
        if (m.times.size < 2) return 0
        val span = m.times.maxOrNull()!! - m.times.minOrNull()!!
        if (span < 1_000_000) 0 else m.sum * 8 * 1_000_000 / span
    }

    fun factory(inner: ExtractorsFactory): ExtractorsFactory = object : ExtractorsFactory by inner {
        override fun createExtractors(): Array<Extractor> = inner.createExtractors().map { Counting(it) }.toTypedArray()
        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            inner.createExtractors(uri, responseHeaders).map { Counting(it) }.toTypedArray()
    }

    private class Counting(private val inner: Extractor) : Extractor by inner {
        override fun init(output: ExtractorOutput) = inner.init(Output(output))
    }

    private class Output(private val inner: ExtractorOutput) : ExtractorOutput by inner {
        override fun track(id: Int, type: Int): TrackOutput {
            val t = inner.track(id, type)
            return if (type == C.TRACK_TYPE_VIDEO || type == C.TRACK_TYPE_AUDIO) Track(t, id.toString()) else t
        }
    }

    private class Track(private val inner: TrackOutput, private var key: String) : TrackOutput by inner {
        override fun format(format: Format) { format.id?.let { key = it }; inner.format(format) }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            add(key, timeUs, size)
            inner.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }
}
