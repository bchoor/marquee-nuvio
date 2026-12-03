package com.notdxbi.dxbi.tv

import com.nuvio.tv.R
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.notdxbi.dxbi.tv.marquee.Prefs
import com.notdxbi.dxbi.tv.marquee.label
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/** What the player needs from its controls: the remote's ([PlayerControls]) or a phone's ([PhoneControls]) */
interface Controls {
    val visible: Boolean
    val panelOpen: Boolean
    fun show()
    /** Shows the timeline with the remote on it, to move along it */
    fun scrub() = show()
    fun hide()
    /** When they last hid on their own (uptime ms), for Back's grace window */
    val hiddenAt: Long get() = 0L
    /** Pressing anything keeps them up a while longer */
    fun poke()
    fun release()
    /** Closes an open menu (true if one was open) */
    fun closePanel(): Boolean
    /** The remote inside an open menu (true if it took the key) */
    fun panelKey(code: Int): Boolean
    fun party(on: Boolean, code: String, people: List<String>)
    fun fit(widthDp: Int, upright: Boolean)
}

/**
 * dx.bi's player controls: the same layout as on a computer (back at the top, then the times and
 * seek bar, playback on the left, the title in the middle, options on the right), worked by remote.
 */
@OptIn(UnstableApi::class)
class PlayerControls(
    private val activity: PlayerActivity,
    private val playerView: PlayerView,
    private val exo: ExoPlayer,
    private val sound: SoundMode,
    private val zoom: PictureZoom,
    private val subtitleDelay: (Long) -> Long,
    accent: Int,
    private val clock: View?,
    hasNext: Boolean,
    private val seek: (Int) -> Unit,
    private val leaveParty: () -> Unit,
    private val leave: (Boolean) -> Unit,
) : Controls {
    private val root: View = activity.findViewById(R.id.controls)
    private val panel: View = activity.findViewById(R.id.panel)
    private val panelTitle: TextView = activity.findViewById(R.id.panel_title)
    private val panelRows: LinearLayout = activity.findViewById(R.id.panel_rows)
    private val line: SeekLine = activity.findViewById(R.id.seek_line)
    private val play: ImageButton = activity.findViewById(R.id.ctl_play)
    private val timeNow: TextView = activity.findViewById(R.id.time_now)
    private val timeLeft: TextView = activity.findViewById(R.id.time_left)
    private val handler = Handler(Looper.getMainLooper())
    /** Live TV: how far behind live (the time on the right reads LIVE or -m:ss) */
    var liveBehind: (() -> Long)? = null
    /** Pictures for the timeline while scrubbing (Emby's preview file), when the film has them */
    var thumbs: com.notdxbi.dxbi.tv.marquee.ScrubThumbs? = null
    /** How far this TV is with its own scrub pictures (ScrubMaker), for the stats line */
    var makerProgress: (() -> com.notdxbi.dxbi.tv.marquee.ScrubMaker.Progress)? = null
    /** Why this TV makes no scrub pictures for this film ("Not made: live TV", "Failed: no length"), for the stats line */
    var makerNote: String? = null
    /** True while the timeline is being moved (a spot chosen, not yet played) */
    val scrubbing get() = scrubTo != null
    /** Called when the timeline starts being moved */
    var onScrub: (() -> Unit)? = null
    // the card above the timeline while scrubbing: the picture at the head's time (just the time when there's no picture)
    private val scrubLane: View = activity.findViewById(R.id.scrub_lane)
    private val scrubCard: View = activity.findViewById(R.id.scrub_card)
    private val scrubPic: android.widget.ImageView = activity.findViewById(R.id.scrub_pic)
    private val scrubTime: TextView = activity.findViewById(R.id.scrub_time)
    private var opener: View? = null
    private var lastFocus: View = play
    private var statsPanel: StatsPanel? = null
    // what the stats panel reports that the player only tells as it happens
    private var videoDecoder = ""
    private var audioDecoder = ""
    private var audioOut = ""
    private var bandwidth = 0L
    // the app's real download speed, from Android's count of bytes this app received (idle time included),
    // so a line slower than the stream shows as it is
    private val rxTimes = ArrayDeque<Long>()
    private val rxBytes = ArrayDeque<Long>()
    private var rxPeak = 0L
    private fun sampleRx() {
        val b = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid()).takeIf { it >= 0 } ?: return
        val t = android.os.SystemClock.elapsedRealtime()
        rxTimes.addLast(t); rxBytes.addLast(b)
        while (rxTimes.size > 2 && t - rxTimes.first() > 10_000) { rxTimes.removeFirst(); rxBytes.removeFirst() }
        rateOver(2_000)?.let { if (it > rxPeak) rxPeak = it }
    }
    /** Bits a second received over the last [ms], or null before there's that much */
    private fun rateOver(ms: Long): Long? {
        if (rxTimes.size < 2) return null
        val t = rxTimes.last(); val b = rxBytes.last()
        var i = rxTimes.size - 1
        while (i > 0 && t - rxTimes[i] < ms) i--
        val span = t - rxTimes[i]
        return if (span < ms / 2) null else (b - rxBytes[i]) * 8 * 1000 / span
    }
    private var stalls = 0
    private var wasReady = false
    private val opened = android.os.SystemClock.elapsedRealtime()
    private var firstFrameMs = -1L

    // counts all the time, not only while the stats are up, so "Fastest seen" covers the whole film
    private val rxTick = object : Runnable {
        override fun run() {
            if (activity.isDestroyed) return
            sampleRx()
            sampleBufferRate()
            handler.postDelayed(this, 1_000)
        }
    }

    // Bytes the buffer holds per second of video (video + audio), a running average (about the last 30 s)
    // so the target below settles instead of jumping with each scene's bitrate
    private var bufferBytesPerSec = 0f
    private fun sampleBufferRate() {
        val ahead = exo.totalBufferedDuration / 1000f
        val used = StreamBuffer.usedBytes()
        if (ahead < 2f || used <= 0) return
        val now = used / ahead
        bufferBytesPerSec = if (bufferBytesPerSec == 0f) now else bufferBytesPerSec + (now - bufferBytesPerSec) / 30f
    }

    private val hide = Runnable { if (!panelOpen) { hiddenAt = android.os.SystemClock.uptimeMillis(); hide() } }
    private val tick = object : Runnable {
        override fun run() {
            paint()
            handler.postDelayed(this, 500)
        }
    }

    private val buttons = listOf(R.id.ctl_play, R.id.ctl_restart, R.id.ctl_rewind, R.id.ctl_forward, R.id.ctl_next, R.id.ctl_stats, R.id.ctl_picture, R.id.ctl_speed, R.id.ctl_subtitles, R.id.ctl_audio, R.id.ctl_sources, R.id.ctl_external, R.id.ctl_party)
        .map { activity.findViewById<View>(it) }

    override val visible get() = root.visibility == View.VISIBLE
    override val panelOpen get() = panel.visibility == View.VISIBLE || statsPanel != null

    init {
        exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { videoDecoder = decoderName }
            override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoder = decoderName }
            override fun onAudioTrackInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                val enc = when (audioTrackConfig.encoding) {
                    C.ENCODING_AC3 -> "Dolby Digital (passthrough)"
                    C.ENCODING_E_AC3 -> "Dolby Digital+ (passthrough)"
                    C.ENCODING_E_AC3_JOC -> "Dolby Digital+ Atmos (passthrough)"
                    C.ENCODING_DTS -> "DTS (passthrough)"
                    C.ENCODING_DTS_HD -> "DTS-HD (passthrough)"
                    C.ENCODING_DOLBY_TRUEHD -> "TrueHD (passthrough)"
                    C.ENCODING_PCM_16BIT -> "PCM 16-bit (decoded)"
                    C.ENCODING_PCM_FLOAT -> "PCM float (decoded)"
                    else -> "encoding ${audioTrackConfig.encoding}"
                }
                val ch = Integer.bitCount(audioTrackConfig.channelConfig)
                audioOut = "$enc · ${channelName(ch)} · ${audioTrackConfig.sampleRate / 1000} kHz" + (if (audioTrackConfig.tunneling) " · tunneled" else "")
            }
            override fun onBandwidthEstimate(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) { bandwidth = bitrateEstimate }
            override fun onRenderedFirstFrame(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (firstFrameMs < 0) firstFrameMs = android.os.SystemClock.elapsedRealtime() - opened
            }
            override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, state: Int) {
                if (state == androidx.media3.common.Player.STATE_READY) wasReady = true
                else if (state == androidx.media3.common.Player.STATE_BUFFERING && wasReady) stalls++
            }
        })
        line.accent = accent
        // scrub card: square corners (Bikram) with a 2 dp edge around the picture; the time on a surface chip
        scrubPic.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(com.notdxbi.dxbi.tv.marquee.Ui.BG); setStroke(dp(2), com.notdxbi.dxbi.tv.marquee.Ui.TEXT)
        }
        scrubPic.clipToOutline = true
        // (the picture stays inside the 2 dp edge; without this, centerCrop paints over the edge)
        scrubPic.cropToPadding = true
        scrubPic.elevation = dp(8).toFloat()
        // the picture's shadow may fall outside the card and the lane
        (scrubCard as ViewGroup).clipChildren = false
        (scrubLane as ViewGroup).clipChildren = false
        scrubTime.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(999).toFloat(); setColor(com.notdxbi.dxbi.tv.marquee.Ui.SURFACE)
        }
        scrubTime.setTextColor(com.notdxbi.dxbi.tv.marquee.Ui.TEXT)
        scrubTime.typeface = androidx.core.content.res.ResourcesCompat.getFont(activity, R.font.space_grotesk_bold) ?: android.graphics.Typeface.DEFAULT_BOLD
        handler.post(rxTick)
        click(R.id.ctl_back) { leave(false) }
        click(R.id.ctl_play) { exo.playWhenReady = !exo.playWhenReady; paint() }
        click(R.id.ctl_restart) { exo.seekTo(0L); exo.play(); paint() }
        click(R.id.ctl_rewind) { seek(-1); paint() }
        click(R.id.ctl_forward) { seek(+1); paint() }
        click(R.id.ctl_next) { leave(true) }
        activity.findViewById<View>(R.id.ctl_next).visibility = if (hasNext) View.VISIBLE else View.GONE
        click(R.id.ctl_stats) { showStats(it) }
        click(R.id.ctl_picture) { showPicture(it) }
        click(R.id.ctl_speed) { showSpeed(it) }
        click(R.id.ctl_subtitles) { showTracks(it, C.TRACK_TYPE_TEXT, "Subtitles") }
        click(R.id.ctl_audio) { showTracks(it, C.TRACK_TYPE_AUDIO, "Audio") }
        // Sources: the controls go away (as with the stats) and the title page's Sources panel opens over the video
        click(R.id.ctl_sources) { hide(); activity.openSources() }
        click(R.id.ctl_party) { showParty(it) }
        click(R.id.ctl_external) { showPlayers(it) }
        // Phones: a tap shows or hides them, and the bar can be touched
        playerView.setOnClickListener { if (visible) hide() else show() }
        root.setOnClickListener { hide() }
        line.setOnTouchListener { view, event ->
            val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return@setOnTouchListener false
            exo.seekTo((duration * (event.x / view.width).coerceIn(0f, 1f)).toLong())
            paint()
            poke()
            true
        }
        // Left/Right on the timeline: a press moves the smallest step chosen in Settings > Playback > Scrub steps
        // (default 5 s and 30 s); held, it moves up to the next step every 1.5 s. Only the head and its picture move while
        // the remote is moving: the video jumps there once no Left/Right came for SCRUB_SETTLE_MS, or at once on OK
        line.setOnKeyListener { _, code, event ->
            val direction = when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_RIGHT -> +1
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (scrubTo == null) return@setOnKeyListener false
                    // OK commits the seek and plays on, even when the scrub started from pause
                    if (event.action == KeyEvent.ACTION_UP) { commitScrub(); exo.play(); paint(); poke() }
                    return@setOnKeyListener true
                }
                else -> return@setOnKeyListener false
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(settle)
                    val held = event.eventTime - event.downTime
                    val steps = Prefs.scrubSteps
                    val step = steps[(held / 1_500).toInt().coerceAtMost(steps.size - 1)] * 1_000L
                    val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                    var target = ((scrubTo ?: exo.currentPosition) + direction * step).coerceAtLeast(0L)
                    if (duration != null) target = target.coerceAtMost((duration - 1_000L).coerceAtLeast(0L))
                    if (scrubTo == null) onScrub?.invoke()
                    scrubTo = target
                    android.util.Log.i("MarqueeScrub", "head $target")
                }
                KeyEvent.ACTION_UP -> {
                    handler.removeCallbacks(settle)
                    handler.postDelayed(settle, SCRUB_SETTLE_MS)
                    cardUntil = android.os.SystemClock.uptimeMillis() + SCRUB_SETTLE_MS + CARD_LINGER_MS
                }
            }
            paint()
            poke()
            true
        }
    }

    /** Upright on a phone: the title moves above the buttons, and they share the width */
    override fun fit(widthDp: Int, upright: Boolean) {
        val shown = buttons.count { it.visibility != View.GONE }
        val size = dp(minOf(52, (widthDp - 16) / shown - 2))
        for (button in buttons) {
            button.layoutParams = (button.layoutParams as ViewGroup.MarginLayoutParams).apply { width = size; height = size; marginEnd = dp(if (upright) 2 else 4) }
            button.setPadding(size / 4, size / 4, size / 4, size / 4)
        }
        val row = activity.findViewById<ViewGroup>(R.id.controls_row)
        val titles = activity.findViewById<View>(R.id.controls_title)
        row.setPadding(0, if (upright) dp(46) else 0, 0, 0)
        titles.layoutParams = (titles.layoutParams as android.widget.FrameLayout.LayoutParams).apply { gravity = if (upright) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER; topMargin = if (upright) dp(-44) else 0 }
        val side = dp(if (upright) 12 else 56)
        // (the seek bar gets the room when it's narrow)
        for (id in listOf(R.id.time_now, R.id.time_left)) activity.findViewById<TextView>(id).minWidth = dp(if (upright) 44 else 72)
        activity.findViewById<View>(R.id.controls_bottom).setPadding(side, 0, side, dp(26))
        panel.layoutParams = (panel.layoutParams as android.widget.FrameLayout.LayoutParams).apply { width = minOf(dp(340), dp(widthDp - 24)); marginEnd = if (upright) dp(12) else dp(56); bottomMargin = dp(if (upright) 170 else 104) }
    }

    private fun click(id: Int, action: (View) -> Unit) {
        activity.findViewById<View>(id).apply {
            setOnClickListener { action(it) }
            setOnFocusChangeListener { view, has ->
                if (has) lastFocus = view
                // (each icon's name shows while it has focus)
                activity.findViewById<TextView>(R.id.ctl_hint)?.takeIf { it.tag != "plain" }?.apply {
                    text = if (has) view.contentDescription else ""
                    visibility = if (has && !view.contentDescription.isNullOrEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    /** Where the timeline is being moved to (the video jumps there once the remote settles, see [settle]) */
    private var scrubTo: Long? = null

    /** The one seek of a scrub: the video goes to the head's spot and buffers only now, not on every press */
    private fun commitScrub() {
        handler.removeCallbacks(settle)
        val to = scrubTo ?: return
        scrubTo = null
        android.util.Log.i("MarqueeScrub", "seek $to")
        exo.seekTo(to)
        cardUntil = android.os.SystemClock.uptimeMillis() + CARD_LINGER_MS
    }
    private val settle = Runnable { commitScrub(); exo.play(); paint() }

    private var lastPicture: android.graphics.Bitmap? = null

    /** The scrub card stays up a moment after the key is let go, so a single tap shows its picture too */
    private var cardUntil = 0L

    override fun scrub() {
        show()
        line.isFocusable = true
        line.requestFocus()
    }

    override fun show() {
        if (!visible) {
            root.visibility = View.VISIBLE
            if (clock != null) clock.visibility = View.VISIBLE
            // Subtitles sit above the controls while they're up
            playerView.subtitleView?.translationY = -dp(if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) 0 else 110).toFloat()
            handler.post(tick)
            (if (lastFocus.isShown) lastFocus else play).requestFocus()
        }
        poke()
    }

    /** Pressing anything keeps them up a while longer */
    override fun poke() {
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, HIDE_AFTER_MS)
    }

    override var hiddenAt = 0L
        private set

    override fun hide() {
        // (a spot chosen but not yet settled is not lost)
        commitScrub()
        closePanel()
        // INVISIBLE, not GONE: the controls stay laid out, so the first Left/Right after a video opens reaches the
        // timeline (a key only goes to a focused view that has bounds; before, it fell to the full-screen player view)
        root.visibility = View.INVISIBLE
        clock?.visibility = View.GONE
        playerView.subtitleView?.translationY = 0f
        handler.removeCallbacks(tick)
        handler.removeCallbacks(hide)
        playerView.requestFocus()
    }

    override fun release() = handler.removeCallbacksAndMessages(null)

    fun paint() {
        play.setImageResource(if (exo.playWhenReady) R.drawable.ic_pause else R.drawable.ic_play)
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        val at = scrubTo ?: exo.currentPosition
        timeNow.text = time(at)
        val behind = liveBehind?.invoke()
        timeLeft.text = if (behind != null) (if (behind < 15_000L) "LIVE" else "-" + time(behind)) else if (duration > 0) "-" + time(duration - at) else "--:--"
        line.played = if (duration > 0) at.toFloat() / duration else 0f
        line.loaded = if (duration > 0) exo.bufferedPosition.toFloat() / duration else 0f
        paintScrubCard(at, duration)
        statsPanel?.show(statsColumns())
    }

    /**
     * While the timeline is being moved: a card over the head with the picture at that time (when the film has
     * pictures) and the time under it. It follows the head and stays inside the screen edges.
     */
    private fun paintScrubCard(at: Long, duration: Long) {
        val lingering = android.os.SystemClock.uptimeMillis() < cardUntil
        if ((scrubTo == null && !lingering) || duration <= 0 || liveBehind != null) {
            if (scrubLane.visibility != View.GONE) { scrubLane.visibility = View.GONE; scrubPic.setImageDrawable(null) }
            return
        }
        val picture = thumbs?.at(at)
        // (one line each time the card's picture changes, so a test can see it follow the head)
        if (picture != null && picture !== lastPicture) android.util.Log.i("MarqueeScrub", "picture at $at")
        lastPicture = picture
        scrubPic.setImageBitmap(picture)
        scrubPic.visibility = if (picture != null) View.VISIBLE else View.GONE
        if (picture != null) fitScrubPic(picture.width, picture.height)
        // the picture says where you are (the clock sits under the timeline); the time only stands in for a missing picture
        scrubTime.visibility = if (picture != null) View.GONE else View.VISIBLE
        scrubTime.text = time(at)
        scrubLane.visibility = View.VISIBLE
        // (the timeline's row is laid out even before the lane, so its sizes are always there)
        val row = line.parent as View
        val cardW = dp(320)
        val headX = line.left + line.width * (at.toFloat() / duration)
        scrubCard.translationX = (headX - cardW / 2f).coerceIn(0f, (row.width - cardW).coerceAtLeast(0).toFloat())
    }

    /**
     * The scrub picture keeps the film's own shape: at most 316 x 176 dp inside its 2 dp edge, a wide film gets a
     * shorter box (a narrow one a slimmer box), never a stretch or a crop. Every picture of a film is the same size,
     * so the box is set once and stays put while scrubbing.
     */
    private fun fitScrubPic(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val fit = minOf(dp(316).toFloat() / w, dp(176).toFloat() / h)
        val lp = scrubPic.layoutParams
        val bw = Math.round(w * fit) + dp(4)
        val bh = Math.round(h * fit) + dp(4)
        if (lp.width != bw || lp.height != bh) { lp.width = bw; lp.height = bh; scrubPic.layoutParams = lp }
    }

    /**
     * Stats > Connection > Thumbnail Scrubbing (Bikram, 2026-12-02). Status is what scrubbing can use now: "Not available"
     * (no frame yet), "Partial" (some), "Active" (every frame ready). Progress is how far: "221/699 · 32%", with
     * "· waiting for buffer" while making waits for playback, or why none are made ("Not made: …", "Failed: …").
     */
    fun scrubbingRows(): Pair<String, String?> {
        val p = makerProgress?.invoke()
        val shown = thumbs?.count ?: 0
        val total = p?.total?.takeIf { it > 0 }
        val have = maxOf(p?.done ?: 0, shown)
        // every frame ready: the maker finished, or a whole set came from the server or the library with no maker at work
        val complete = shown > 0 && (p?.final == true || (total != null && have >= total) || (makerProgress == null && makerNote == null))
        val status = when {
            have == 0 -> "Not available"
            complete -> "Active"
            else -> "Partial"
        }
        val progress = when {
            complete -> "$shown/$shown · 100%"
            makerNote != null -> makerNote
            p != null && total != null -> "$have/$total · ${(have * 100 / total).coerceIn(0, 99)}%" + if (p.waiting) " · waiting for buffer" else ""
            p != null && p.reading -> "Reading the film's index"
            // before the film's length is known: the same shape, with no total yet
            p != null && !p.final -> "0 · 0% · waiting for buffer"
            else -> null
        }
        return status to progress
    }

    private fun time(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000).toInt()
        val h = total / 3600
        val m = total / 60 % 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** The remote stays inside an open menu: up and down move through it, sideways does nothing */
    override fun panelKey(code: Int): Boolean {
        statsPanel?.let { p ->
            // the stats take the remote: OK shows or hides the raw details, Back closes
            when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { p.toggleDetails(); paint() }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {}
                else -> return false
            }
            return true
        }
        if (!panelOpen) return false
        val rows = (0 until panelRows.childCount).map { panelRows.getChildAt(it) }.filter { it.isFocusable }
        val at = rows.indexOf(panelRows.findFocus())
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> rows.getOrNull(at - 1)?.requestFocus()
            KeyEvent.KEYCODE_DPAD_DOWN -> rows.getOrNull(at + 1)?.requestFocus()
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {}
            else -> return false
        }
        return true
    }

    override fun closePanel(): Boolean {
        statsPanel?.let {
            it.remove(); statsPanel = null
            handler.removeCallbacks(tick) // (show() starts it again)
            show(); opener?.requestFocus(); poke()
            return true
        }
        if (!panelOpen) return false
        panel.visibility = View.GONE
        panelRows.removeAllViews()
        opener?.requestFocus()
        poke()
        return true
    }

    private fun openPanel(from: View, title: String) {
        opener = from
        panelTitle.text = title
        panelRows.removeAllViews()
        panel.visibility = View.VISIBLE
    }

    private fun heading(text: String) = TextView(activity).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.argb(153, 255, 255, 255))
        setPadding(dp(12), dp(12), dp(12), dp(4))
        panelRows.addView(this)
    }

    /** Track rows: picking one switches straight away and the menu stays open, to try the next */
    private val pickRows = mutableListOf<TextView>()

    private fun row(text: String, on: Boolean, keepOpen: Boolean = false, pick: Boolean = false, action: () -> Unit): TextView = TextView(activity).apply {
        this.text = if (on) "✓  $text" else text
        if (pick) { contentDescription = text; pickRows.add(this) }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(42)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setBackgroundResource(R.drawable.panel_row)
        setTextColor(if (on) Color.WHITE else Color.argb(204, 255, 255, 255))
        isFocusable = true
        setOnFocusChangeListener { view, has ->
            (view as TextView).setTextColor(if (has) Color.BLACK else if (on) Color.WHITE else Color.argb(204, 255, 255, 255))
        }
        setOnClickListener {
            action()
            if (pick) for (r in pickRows) r.text = if (r === this) "✓  ${r.contentDescription}" else r.contentDescription
            else if (!keepOpen) closePanel()
            poke()
        }
        panelRows.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        tag = if (on) "on" else null
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun focusFirst() {
        val rows = (0 until panelRows.childCount).map { panelRows.getChildAt(it) }.filter { it.isFocusable }
        (rows.firstOrNull { it.tag == "on" } ?: rows.firstOrNull())?.requestFocus()
    }

    private var partyCode = ""
    private var partyPeople = emptyList<String>()

    /** The Party button shows while this viewer is in a watch party */
    override fun party(on: Boolean, code: String, people: List<String>) {
        partyCode = code
        partyPeople = people
        val button = activity.findViewById<View>(R.id.ctl_party)
        val shown = if (on) View.VISIBLE else View.GONE
        if (button.visibility != shown) {
            button.visibility = shown
            activity.refit()
        }
    }

    private fun showParty(from: View) {
        openPanel(from, "Watch party · $partyCode")
        heading(if (partyPeople.isEmpty()) "Waiting for friends" else "Watching with")
        for (name in partyPeople) row(name, false, keepOpen = true) {}
        row("Leave the party", false) { leaveParty() }
        focusFirst()
    }

    private fun showSpeed(from: View) {
        openPanel(from, "Playback speed")
        for (speed in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)) {
            row(if (speed == 1f) "Normal" else "${speed}x", exo.playbackParameters.speed == speed) { exo.setPlaybackSpeed(speed) }
        }
        focusFirst()
    }

    private fun showPicture(from: View) {
        openPanel(from, "Picture & sound")
        heading("Picture")
        val modes = listOf(
            "Fit" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
            "Crop" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            "Stretch" to AspectRatioFrameLayout.RESIZE_MODE_FILL,
        )
        for ((name, mode) in modes) row(name, playerView.resizeMode == mode) { playerView.resizeMode = mode }
        heading("Zoom")
        val zooms = listOfNotNull("off" to "Off", ("auto" to "Remove black bars").takeIf { zoom.canMeasure }, "1.1" to "110%", "1.25" to "125%", "1.33" to "133%")
        for ((value, name) in zooms) row(name, zoom.mode == value) { zoom.set(value) }
        heading("Sound")
        for (mode in SoundMode.MODES) row(mode.label, sound.mode === mode) { sound.mode = mode }
        focusFirst()
    }

    private fun showTracks(from: View, type: Int, title: String) {
        openPanel(from, title)
        pickRows.clear()
        val groups = exo.currentTracks.groups.filter { it.type == type }
        // a subtitle found later shows over the picture, not as one of the player's tracks
        val own = if (type == C.TRACK_TYPE_TEXT) activity.ownSubtitle() else null
        val anySelected = groups.any { it.isSelected } || own != null
        if (type == C.TRACK_TYPE_TEXT && anySelected) {
            heading("Timing")
            val shown = { ms: Long -> panelTitle.text = if (ms == 0L) "Subtitles" else "Subtitles · %+.2f s".format(ms / 1000f) }
            shown(subtitleDelay(0))
            row("Show 0.25 s earlier", false, keepOpen = true) { shown(subtitleDelay(-250)) }
            row("Show 0.25 s later", false, keepOpen = true) { shown(subtitleDelay(+250)) }
        }
        if (type == C.TRACK_TYPE_TEXT) {
            if (anySelected) heading("Track")
            row("Off", !anySelected, pick = true) {
                activity.ownSubtitleOff()
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(type).setTrackTypeDisabled(type, true).build()
            }
        }
        var number = 0
        for (group in groups) for (i in 0 until group.length) {
            val supported = group.isTrackSupported(i)
            // (a sound track that can't play stays listed, so it's clear why there's no sound)
            if (!supported && type != C.TRACK_TYPE_AUDIO) continue
            number++
            val format = group.getTrackFormat(i)
            val name = format.label ?: format.language?.let { java.util.Locale.forLanguageTag(it).displayLanguage }?.takeIf { it.isNotEmpty() } ?: "Track $number"
            val channels = if (type == C.TRACK_TYPE_AUDIO && format.channelCount > 0) " · ${channelName(format.channelCount)}" else ""
            val kind = if (type == C.TRACK_TYPE_AUDIO) audioKind(format.sampleMimeType) else ""
            if (!supported) {
                row("$name$channels$kind · can't play here", false) {}
                continue
            }
            row(name + channels + kind, own == null && group.isTrackSelected(i), pick = true) {
                if (type == C.TRACK_TYPE_TEXT) activity.ownSubtitleOff()
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(type, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    .build()
                if (type == C.TRACK_TYPE_AUDIO) AudioMemory.save(activity, activity.sourceKey, format)
            }
        }
        if (type == C.TRACK_TYPE_TEXT) for (sub in activity.addedSubs) {
            row("${com.notdxbi.dxbi.tv.marquee.Play.language(sub.lang).ifEmpty { "Subtitle" }} · ${sub.addon}", sub.url == own, pick = true) { activity.useSubtitle(sub) }
        }
        if (number == 0 && type == C.TRACK_TYPE_AUDIO) row("No other audio", false) {}
        // every subtitle the add-ons offer, in a list to filter by language and pick from
        if (type == C.TRACK_TYPE_TEXT && activity.canFindSubtitles()) {
            heading("More")
            row("Find subtitles…", false, keepOpen = true) { showSubtitleSearch(from) }
        }
        focusFirst()
    }

    private var foundSubs: List<PlayerActivity.FoundSub>? = null
    private var subLanguage: String? = null

    /** "Find subtitles": the add-ons' subtitles by language (the languages first, as a filter), then pick one */
    private fun showSubtitleSearch(from: View, refresh: Boolean = true) {
        openPanel(from, "Find subtitles")
        pickRows.clear()
        val list = foundSubs
        if (refresh || list == null) {
            row("Searching your subtitle add-ons…", false, keepOpen = true) {}
            focusFirst()
            activity.searchSubtitles { found ->
                foundSubs = found
                if (panel.visibility == View.VISIBLE && panelTitle.text.toString() == "Find subtitles") showSubtitleSearch(from, refresh = false)
            }
            return
        }
        if (list.isEmpty()) {
            row("Your subtitle add-ons have none for this video · try again", false, keepOpen = true) { showSubtitleSearch(from) }
            focusFirst()
            return
        }
        val first = listOf("eng", "en", "hin", "hi")
        val langs = list.groupBy { it.lang.lowercase() }.entries
            .sortedWith(compareBy({ first.indexOf(it.key).let { i -> if (i < 0) 99 else i } }, { -it.value.size }))
        val chosen = subLanguage?.takeIf { l -> langs.any { it.key == l } } ?: langs.first().key
        heading("Language")
        for ((lang, subs) in langs) {
            row("${com.notdxbi.dxbi.tv.marquee.Play.language(lang).ifEmpty { "Unknown" }} · ${subs.size}", lang == chosen, keepOpen = true) {
                subLanguage = lang
                showSubtitleSearch(from, refresh = false)
            }
        }
        val selected = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.mapNotNull { g.getTrackFormat(it).id } }
        val subs = langs.first { it.key == chosen }.value
        heading("${com.notdxbi.dxbi.tv.marquee.Play.language(chosen).ifEmpty { "Unknown" }} · ${subs.size} found")
        subs.forEachIndexed { i, sub ->
            val tags = listOfNotNull(sub.addon, "matches this file".takeIf { sub.matched }, "loaded".takeIf { sub.loaded }).joinToString(" · ")
            val on = activity.ownSubtitle() == sub.url ||
                activity.ownSubtitle() == null && activity.subtitleIdOf(sub.url)?.let { id -> selected.any { it == id || it.endsWith(":$id") } } == true
            row("${com.notdxbi.dxbi.tv.marquee.Play.language(sub.lang).ifEmpty { "Subtitle" }} ${i + 1} · $tags", on) {
                activity.useSubtitle(sub)
            }
        }
        focusFirst()
    }

    /** Hands the video, and where it is, to another player (VLC or whichever you pick) */
    /** The video, for another player: from where it is now (VLC and MX Player start from "position") */
    private fun elsewhereIntent(): android.content.Intent? {
        val stream = org.json.JSONObject(activity.intent.getStringExtra(PlayerActivity.EXTRA_STREAM) ?: "{}")
        val url = stream.optString("url")
        if (url.isEmpty()) return null
        return android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(android.net.Uri.parse(url), "video/*")
            .putExtra("title", stream.optString("title"))
            .putExtra("position", exo.currentPosition)
            .putExtra("from_start", false)
    }

    /** The players on this TV that can take the video, in the same panel as subtitles and audio */
    private fun showPlayers(from: View) {
        val intent = elsewhereIntent() ?: return
        val pm = activity.packageManager
        val players = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != activity.packageName }
            .distinctBy { it.activityInfo.packageName }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
        openPanel(from, "Play in another player")
        if (players.isEmpty()) row("No other video player is installed", false) {}
        for (p in players) {
            row(p.loadLabel(pm).toString(), false) {
                exo.playWhenReady = false
                paint()
                val go = elsewhereIntent() ?: return@row
                go.setClassName(p.activityInfo.packageName, p.activityInfo.name)
                try { activity.startActivity(go) }
                catch (_: Exception) { android.widget.Toast.makeText(activity, "That player couldn't open it", android.widget.Toast.LENGTH_LONG).show() }
            }
        }
        focusFirst()
    }

    private fun audioKind(mime: String?) = when (mime) {
        MimeTypes.AUDIO_AC3 -> " · Dolby Digital"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> " · Dolby Digital+"
        MimeTypes.AUDIO_TRUEHD -> " · TrueHD"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> " · DTS"
        else -> ""
    }

    private fun channelName(count: Int) = when (count) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$count channels"
    }

    /** Stream stats, design A "Panel": across the top, so the timeline and buttons stay visible below */
    private fun showStats(from: View) {
        closePanel()
        opener = from
        statsPanel = StatsPanel(activity, panel.parent as android.widget.FrameLayout)
        // the stats have the screen to themselves: the controls go away (the stats keep updating), Back brings them back
        root.visibility = View.INVISIBLE
        clock?.visibility = View.GONE
        playerView.subtitleView?.translationY = 0f
        handler.removeCallbacks(hide)
        paint()
    }

    private fun statsColumns() = listOf(pictureColumn(), soundColumn(), connectionColumn(), tvColumn())

    // frames shown per second, measured from the decoder's count (the file only says what it should be)
    private var fpsCount = -1
    private var fpsAt = 0L
    private var fpsNow = 0f

    private fun codecName(mime: String?) = when (mime) {
        null -> null
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_DOLBY_VISION -> "HEVC"
        else -> mime.substringAfter('/').removePrefix("x-").uppercase()
    }

    private fun mbps(bits: Int) = "%.1f Mbps".format(bits / 1_000_000f)
    private fun trim(v: Float, unit: String) = "%.3f".format(v).trimEnd('0').trimEnd('.') + " $unit"

    private fun scrubbingSection() = scrubbingRows().let { (status, progress) -> StatsPanel.Section("Thumbnail Scrubbing", listOf("Status" to status, "Progress" to progress)) }

    private fun pictureColumn(): StatsPanel.Column {
        val video = exo.videoFormat
        val raw = mutableListOf<String>()
        if (video == null) return StatsPanel.Column("Picture", R.drawable.ic_picture, "Waiting for video", section = scrubbingSection())
        val c = video.colorInfo
        val dv = video.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || video.codecs?.startsWith("dv") == true
        val profile = video.codecs?.let { Regex("""dv\w{2}\.(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val picture = when {
            dv -> "Dolby Vision"
            c?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
            c?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
        val pictureColor = when (picture) { "Dolby Vision" -> 0xFFF5C46A.toInt(); "SDR" -> 0xFF9AA0AA.toInt(); else -> 0xFF7DB7FF.toInt() }
        val res = when { video.height >= 2000 || video.width >= 3500 -> "4K"; video.height > 0 -> "${maxOf(video.height, video.width * 9 / 16)}p"; else -> null }
        val chips = listOfNotNull(
            res?.let { StatsPanel.Chip(it, com.notdxbi.dxbi.tv.marquee.Ui.PEACH, true) },
            StatsPanel.Chip(picture + (if (dv && profile != null) " · P$profile" else ""), pictureColor, false),
            codecName(video.sampleMimeType)?.let { StatsPanel.Chip(it, 0xFFB8BDC7.toInt(), false) },
        )
        val space = when (c?.colorSpace) { C.COLOR_SPACE_BT2020 -> "BT.2020"; C.COLOR_SPACE_BT709 -> "BT.709"; C.COLOR_SPACE_BT601 -> "BT.601"; else -> null }
        val depth = c?.lumaBitdepth?.takeIf { it > 0 }?.let { "$it-bit" }
        val counters = exo.videoDecoderCounters?.also { it.ensureUpdated() }
        counters?.let { d ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (fpsCount < 0 || !exo.isPlaying) { fpsCount = d.renderedOutputBufferCount; fpsAt = now; if (!exo.isPlaying) fpsNow = 0f }
            else if (now - fpsAt >= 1000) { fpsNow = (d.renderedOutputBufferCount - fpsCount) * 1000f / (now - fpsAt); fpsCount = d.renderedOutputBufferCount; fpsAt = now }
        }
        val fileFps = video.frameRate.takeIf { it > 0 }
        val fps = listOfNotNull(fileFps?.let { trim(it, "fps") }, fpsNow.takeIf { it > 0 }?.let { "playing %.1f".format(it) }).joinToString(" · ")
        // what the file says, else what's measured as it's read (most MKVs don't say)
        val bitrate = (video.averageBitrate.takeIf { it > 0 } ?: video.bitrate.takeIf { it > 0 })?.let { mbps(it) }
            ?: Bitrates.of(video.id).takeIf { it > 0 }?.let { mbps(it.toInt()) }
        var tvMode: String? = null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) activity.display?.let { d ->
            val m = d.mode
            tvMode = trim(m.refreshRate, "Hz")
            val hdr = d.hdrCapabilities?.supportedHdrTypes?.map { when (it) { 1 -> "DV"; 2 -> "HDR10"; 3 -> "HLG"; 4 -> "HDR10+"; else -> "type $it" } }.orEmpty()
            raw += "Display ${m.physicalWidth}×${m.physicalHeight} @ %.3f Hz".format(m.refreshRate) + (if (hdr.isNotEmpty()) " · " + hdr.joinToString(", ") else "")
        }
        raw.add(0, listOfNotNull(video.sampleMimeType, video.codecs).joinToString(" · "))
        if (videoDecoder.isNotEmpty()) raw.add(1, videoDecoder + (if (videoDecoder.startsWith("c2.android") || videoDecoder.startsWith("OMX.google")) " · software" else " · hardware"))
        video.peakBitrate.takeIf { it > 0 }?.let { raw += "Peak ${mbps(it)}" }
        counters?.let { raw += "Frames ${it.renderedOutputBufferCount} shown" + (if (it.skippedOutputBufferCount > 0) " · ${it.skippedOutputBufferCount} skipped" else "") }
        return StatsPanel.Column(
            "Picture", R.drawable.ic_picture,
            listOfNotNull(res, picture).joinToString(" · "),
            chips = chips,
            rows = listOf(
                "Size" to (if (video.width > 0) "${video.width} × ${video.height}" else null),
                "Colour" to listOfNotNull(space, depth).joinToString(" · "),
                "Frame rate" to fps,
                "Bitrate" to bitrate,
                "Frames" to counters?.droppedBufferCount?.let { if (it == 0) "none dropped" else "$it dropped" },
                "TV mode" to tvMode,
            ),
            // the scrub pictures sit under the picture they are made from
            section = scrubbingSection(),
            raw = raw,
        )
    }

    private fun soundName(f: androidx.media3.common.Format): String {
        val atmos = listOfNotNull(f.label, f.codecs).any { it.contains("atmos", true) }
        return when (f.sampleMimeType) {
            MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital+ Atmos"
            MimeTypes.AUDIO_E_AC3 -> if (atmos) "Dolby Digital+ Atmos" else "Dolby Digital+"
            MimeTypes.AUDIO_AC3 -> "Dolby Digital"
            MimeTypes.AUDIO_TRUEHD -> if (atmos) "TrueHD Atmos" else "TrueHD"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_OPUS -> "Opus"
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_MPEG -> "MP3"
            MimeTypes.AUDIO_RAW -> "PCM"
            else -> f.sampleMimeType?.substringAfter('/')?.removePrefix("x-")?.uppercase() ?: "Sound"
        }
    }

    private fun languageName(code: String?) = code?.takeIf { it.isNotEmpty() && it != "und" }?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale.ENGLISH).ifEmpty { it } }

    private fun soundColumn(): StatsPanel.Column {
        val audio = exo.audioFormat ?: return StatsPanel.Column("Sound", R.drawable.ic_audio, "Waiting for sound")
        val name = soundName(audio)
        val channels = audio.channelCount.takeIf { it > 0 }?.let { channelName(it) }
        val live = TvAudioSink.live
        val chips = listOfNotNull(
            channels?.let { StatsPanel.Chip(it, com.notdxbi.dxbi.tv.marquee.Ui.PEACH, true) },
            when {
                live.isNotEmpty() -> StatsPanel.Chip("Live encode", com.notdxbi.dxbi.tv.marquee.Ui.ACCENT, true)
                audioOut.contains("passthrough") -> StatsPanel.Chip("Passthrough", com.notdxbi.dxbi.tv.marquee.Ui.GO, false)
                audioOut.isNotEmpty() -> StatsPanel.Chip("Decoded", 0xFFB8BDC7.toInt(), false)
                else -> null
            },
        )
        val toTv = if (live.isNotEmpty()) live.substringBefore(" (encoded live") else audioOut.replace(" (passthrough)", "").replace(" (decoded)", "")
        val audioTracks = exo.currentTracks.groups.count { it.type == C.TRACK_TYPE_AUDIO }
        val textTracks = exo.currentTracks.groups.count { it.type == C.TRACK_TYPE_TEXT }
        val sub = exo.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected }?.let { g ->
            (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) }
        }
        val raw = listOfNotNull(
            audioDecoder.takeIf { it.isNotEmpty() }?.let { "Decoder $it" },
            "${audio.sampleMimeType} → " + (if (live.isNotEmpty()) "audio/ac3 · live" else audioOut.ifEmpty { "…" }),
            listOfNotNull(audio.sampleRate.takeIf { it > 0 }?.let { "${it / 1000} kHz" }, audio.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" }).joinToString(" · ").ifEmpty { null },
        )
        return StatsPanel.Column(
            "Sound", R.drawable.ic_audio, name,
            chips = chips,
            rows = listOf(
                "From file" to listOfNotNull(name, channels).joinToString(" "),
                "To the TV" to toTv,
                "Bitrate" to ((audio.averageBitrate.takeIf { it > 0 } ?: audio.bitrate.takeIf { it > 0 })?.let { "${it / 1000} kbps" }
                    ?: Bitrates.of(audio.id).takeIf { it > 0 }?.let { "${it / 1000} kbps (measured)" }),
                "Language" to listOfNotNull(languageName(audio.language), audio.label?.takeIf { it.isNotEmpty() }).joinToString(" · "),
                "Tracks" to "$audioTracks audio · $textTracks subs",
                "Subtitles" to (sub?.let { listOfNotNull(languageName(it.language), it.label?.takeIf { l -> l.isNotEmpty() }).joinToString(" · ").ifEmpty { "On" } } ?: "Off"),
            ),
            raw = raw,
        )
    }

    private fun connectionColumn(): StatsPanel.Column {
        val ahead = exo.totalBufferedDuration / 1000f
        // What it fills up to: Load ahead, or the seconds the memory cap holds of this stream, whichever is
        // less (a 100 Mbps remux fits about 15 s in 192 MB). Bytes per second: the buffer's running average.
        val fits = if (bufferBytesPerSec > 0f && StreamBuffer.capBytes > 0) StreamBuffer.capBytes / bufferBytesPerSec else Float.MAX_VALUE
        val target = minOf(StreamBuffer.maxMs / 1000f, fits).coerceAtLeast(ahead)
        val now = rateOver(5_000)
        val needs = exo.videoFormat?.let { v -> (v.averageBitrate.takeIf { it > 0 } ?: v.bitrate.takeIf { it > 0 })?.toLong()
            ?: Bitrates.of(v.id).takeIf { it > 0 } }
        // Buffering: stalled waiting for data. Slow connection: playing, but data arrives slower than the
        // video needs and under 15 s is buffered. Smooth: everything else (past stalls stay in the Stalls row).
        val status = when {
            exo.playbackState == androidx.media3.common.Player.STATE_BUFFERING && exo.playWhenReady -> "Buffering"
            now != null && needs != null && now < needs && ahead < 15f -> "Slow connection"
            else -> "Smooth"
        }
        val color = if (status == "Smooth") com.notdxbi.dxbi.tv.marquee.Ui.GO else com.notdxbi.dxbi.tv.marquee.Ui.WARN
        val stream = org.json.JSONObject(activity.intent.getStringExtra(PlayerActivity.EXTRA_STREAM) ?: "{}")
        val host = android.net.Uri.parse(stream.optString("url")).host.orEmpty()
        val from = statsFrom(stream)
        return StatsPanel.Column(
            "Connection", R.drawable.ic_stats,
            status, color,
            bar = StatsPanel.Bar(listOf((ahead / target) to color)),
            rows = listOf(
                "Buffered" to "%.0f of %.0f s".format(ahead, target),
                // what really arrives (Android's byte count for this app), against what the video needs
                "Now" to now?.let { "%.0f Mbps".format(it / 1_000_000f) },
                "Fastest seen" to rxPeak.takeIf { it > 0 }?.let { "%.0f Mbps".format(it / 1_000_000f) },
                "Stream needs" to needs?.let { "%.0f Mbps".format(it / 1_000_000f) },
                "While loading" to bandwidth.takeIf { it > 0 }?.let { "%.0f Mbps".format(it / 1_000_000f) },
                "Stalls" to (if (stalls == 0) "none" else "$stalls"),
                "Started in" to firstFrameMs.takeIf { it >= 0 }?.let { "%.1f s".format(it / 1000f) },
                "From" to from,
            ),
            raw = listOfNotNull(
                host.takeIf { it.isNotEmpty() },
                exo.videoFormat?.containerMimeType,
                "Buffer memory %,d of %,d MB".format(StreamBuffer.usedBytes() / 1_048_576, StreamBuffer.capBytes / 1_048_576),
                // only when Load ahead doesn't fit in the memory cap for this file
                if (fits < StreamBuffer.maxMs / 1000f) "Limited to %.0f s by the %d MB memory cap, see Settings".format(fits, StreamBuffer.capBytes / 1_048_576) else null,
            ),
        )
    }

    // ---- What Marquee costs the TV: memory and CPU (the TV keeps the GPU's load private) ----
    private var cpuTicks = -1L
    private var cpuText: String? = null
    private var pss = 0L
    private var pssAt = 0L
    private var cpuAt = 0L

    private fun tvColumn(): StatsPanel.Column {
        val am = activity.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val t = android.os.SystemClock.elapsedRealtime()
        if (t - pssAt > 3000) { pss = android.os.Debug.getPss() * 1024L; pssAt = t } // (slow to read: every 3 s)
        val mine = pss // this app's own share (PSS)
        val total = mi.totalMem.coerceAtLeast(1)
        val free = mi.availMem
        val others = (total - free - mine).coerceAtLeast(0)
        fun mb(b: Long) = "%,d MB".format(b / 1_048_576)
        // CPU: this app's share of all cores since the last look (the TV keeps other apps' figures private)
        try {
            val f = java.io.File("/proc/self/stat").readText().substringAfterLast(')').trim().split(' ')
            val ticks = f[11].toLong() + f[12].toLong() // utime + stime
            if (cpuTicks >= 0 && t - cpuAt >= 1000) {
                val hz = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).coerceAtLeast(1)
                val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                val pct = (ticks - cpuTicks) * 1000.0 / hz / (t - cpuAt) * 100 / cores
                cpuText = "%.0f%% of %d cores".format(pct, cores)
            }
            if (cpuTicks < 0 || t - cpuAt >= 1000) { cpuTicks = ticks; cpuAt = t }
        } catch (_: Exception) { cpuText = null }
        val slate = 0xFF5A6478.toInt()
        return StatsPanel.Column(
            "This TV", R.drawable.ic_mq_tv,
            "${mb(free)} free",
            bar = StatsPanel.Bar(
                listOf(mine.toFloat() / total to com.notdxbi.dxbi.tv.marquee.Ui.ACCENT, others.toFloat() / total to slate),
                listOf("Marquee ${mb(mine)}" to com.notdxbi.dxbi.tv.marquee.Ui.ACCENT, "Other apps ${mb(others)}" to slate),
            ),
            rows = listOf(
                "CPU" to cpuText,
                "Memory" to "${mb(total)} total",
            ),
            raw = listOf("PSS ${mb(mine)} · availMem ${mb(free)}"),
        )
    }

    private companion object {
        const val HIDE_AFTER_MS = 6000L
        /** How long the scrub card stays after the last Left or Right is let go */
        const val CARD_LINGER_MS = 1500L
        /** How long after the last Left/Right the video seeks (Android TV and YouTube use about a second) */
        const val SCRUB_SETTLE_MS = 1000L
    }
}

/**
 * Stats for nerds > Connection > From: the provider that serves the file (Bikram, 2026-11-28 and 2026-11-30),
 * never the add-on that found it nor a host name. The card's provider ("TorBox" for Torrentio's [TB+]) first;
 * when it is only an add-on's name, the provider the link's host gives; else that name.
 */
fun statsFrom(stream: org.json.JSONObject): String {
    val host = android.net.Uri.parse(stream.optString("url")).host.orEmpty()
    val service = when {
        host.contains("real-debrid") || host.contains("rdeb") -> "Real-Debrid"
        host.contains("alldebrid") -> "AllDebrid"
        host.contains("premiumize") -> "Premiumize"
        host.contains("torbox") -> "TorBox"
        host.contains("easynews") -> "Easynews"
        else -> null
    }
    val aggregators = setOf("torrentio", "aiostreams", "elfhosted", "comet", "mediafusion")
    val named = stream.optString("provider").substringAfterLast(" · ").trim()
    val provider = named.takeUnless { it.isEmpty() || it.lowercase() in aggregators }
    return provider ?: service ?: named.ifEmpty { host }
}
