package com.notdxbi.dxbi.tv

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.SubtitleView

/**
 * A subtitle found after the video started ("Find subtitles"), shown over the picture by us.
 *
 * Media3 can only add a subtitle file to a video by loading the video again, which froze the
 * picture and started it again from where it was. Instead the file is downloaded and read here,
 * and its lines are put on the subtitle view at the player's position (with the subtitle timing),
 * while the player shows none of its own.
 */
@OptIn(UnstableApi::class)
class SubOverlay(private val player: Player, private val view: SubtitleView, private val delayMs: () -> Long) {
    /** One parsed file: its lines in order of start */
    class Parsed(val lines: List<CuesWithTiming>)

    private val handler = Handler(Looper.getMainLooper())
    private var showing: Parsed? = null
    private var shown: List<Cue> = emptyList()

    /** The address of the file on screen, or null when none of ours is */
    var url: String? = null
        private set

    private val tick = object : Runnable {
        override fun run() {
            val lines = showing?.lines ?: return
            val at = (player.currentPosition - delayMs()) * 1000
            val now = ArrayList<Cue>()
            for (i in lines.indices) {
                val l = lines[i]
                if (l.startTimeUs > at) break
                val end = if (l.durationUs != C.TIME_UNSET) l.endTimeUs else lines.getOrNull(i + 1)?.startTimeUs ?: Long.MAX_VALUE
                if (at < end) now += l.cues
            }
            if (now != shown) { shown = now; view.setCues(now) }
            handler.postDelayed(this, 100)
        }
    }

    // the player clears the subtitle view when its own subtitles go off: ours go back on
    private val listener = object : Player.Listener {
        override fun onCues(cueGroup: CueGroup) { if (showing != null) handler.post { if (showing != null) view.setCues(shown) } }
    }

    init { player.addListener(listener) }

    fun show(url: String, parsed: Parsed) {
        this.url = url
        showing = parsed
        shown = emptyList()
        handler.removeCallbacks(tick)
        tick.run()
    }

    fun hide() {
        if (showing == null) return
        showing = null
        url = null
        handler.removeCallbacks(tick)
        shown = emptyList()
        view.setCues(emptyList())
    }

    fun release() {
        hide()
        player.removeListener(listener)
    }

    companion object {
        /** Downloads and reads a subtitle file (off the main thread); null when it can't be read */
        fun load(source: DataSource.Factory, url: String, mime: String): Parsed? = try {
            val ds = source.createDataSource()
            val bytes = try { ds.open(DataSpec(Uri.parse(url))); DataSourceUtil.readToEnd(ds) } finally { DataSourceUtil.closeQuietly(ds) }
            val format = Format.Builder().setSampleMimeType(mime).build()
            val factory = DefaultSubtitleParserFactory()
            if (!factory.supportsFormat(format)) null else {
                val lines = ArrayList<CuesWithTiming>()
                factory.create(format).parse(bytes, SubtitleParser.OutputOptions.allCues()) { lines += it }
                lines.sortBy { it.startTimeUs }
                Parsed(lines).takeIf { lines.isNotEmpty() }
            }
        } catch (_: Exception) { null }
    }
}
