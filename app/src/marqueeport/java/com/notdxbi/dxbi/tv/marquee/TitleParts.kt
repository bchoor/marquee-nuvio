package com.notdxbi.dxbi.tv.marquee

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import com.nuvio.tv.R
import org.json.JSONObject

private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private val FOCUSED = intArrayOf(android.R.attr.state_focused)

/** A card that is navy at rest and gets the white ring with the remote on it: the same for rows and sources */
private fun card(ctx: android.content.Context, rest: android.graphics.drawable.Drawable, focusedFill: Int, radius: Int, line: Int, restLine: Int = Color.TRANSPARENT) =
    StateListDrawable().apply {
        // OK held down: the ring turns the accent colour at once, so a press always shows
        addState(intArrayOf(android.R.attr.state_pressed), round(focusedFill, radius, ctx, line, Ui.ACCENT))
        addState(FOCUSED, round(focusedFill, radius, ctx, line, Color.WHITE))
        addState(intArrayOf(), rest.also { (it as? GradientDrawable)?.setStroke(ctx.dp(line), restLine) })
    }

/**
 * The sources list, one card each (mock: s-movie, s-filters):
 *   [ 4K  ]  ⚡ REMUX  IMAX                         58.2 GB
 *   [ DV  ]  Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX…
 *   [TrueHD · Atmos]  ⏱ 2h 46m   Group FraMeSToR   64 Mbps   TORRENTIO
 * Your own copy is a green card with IN YOUR LIBRARY.
 */
class SourcesAdapter(private val onPlay: (Source) -> Unit, private val onMore: () -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    /** The title's running time in minutes, for sources whose add-on gives none */
    var runtimeMin = 0
    var items: List<Source> = emptyList()
    /** Sources left out by Settings → Sources per resolution: a "More" line at the end shows them */
    var more = 0
    /** Listing releases to download: each card says where it comes from, the first is the best pick */
    var download = false
    /** A collection (mock A2): the source Resume plays carries WILL PLAY, a tag and never a ring (a ring means the remote) */
    var willPlay: String? = null
    /** Over the player: the source playing now, first in the list with PLAYING in the WILL PLAY chip's place */
    var playing: String? = null
    /** A collection's narrow panel (mock A2): the foot shows the running time and the add-on only, so the add-on fits */
    var compact = false

    init { setHasStableIds(true) }
    override fun getItemId(position: Int) = if (position >= items.size) -1L else items[position].key.hashCode().toLong()
    override fun getItemCount() = items.size + if (more > 0) 1 else 0

    /** Everything one card shows ([s] null: the "More" line), so [swapIn] redraws only the cards that changed */
    data class Card(val s: Source?, val more: Int, val first: Boolean, val willPlay: Boolean, val runtimeMin: Int, val download: Boolean, val compact: Boolean, val dead: Boolean = false, val playing: Boolean = false)

    /** The cards as they are now: take them before a change, then give both to [show] */
    fun cards(): List<Card> = items.mapIndexed { i, s -> Card(s, 0, download && i == 0, s.key == willPlay, runtimeMin, download, compact, !download && DeadSources.isDead(s.key), !download && s.key == playing) } +
        (if (more > 0) listOf(Card(null, more, false, false, 0, download, false)) else emptyList())

    /**
     * After the fields changed: only the cards whose content changed are drawn again. A card that moves (a
     * source from an add-on that answered late goes above it) slides to its place and keeps the remote's focus.
     */
    fun show(before: List<Card>) = swapIn(before, cards(), { it.s?.key ?: "\u0000more" }, moves = true)
    override fun getItemViewType(position: Int) = if (position >= items.size) 1 else 0

    private class MoreHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    private class Holder(view: View, val card: LinearLayout, val res: TextView, val pic: TextView, val snd: TextView, val bolt: ImageView,
                         val tags: LinearLayout, val size: TextView, val name: TextView, val runs: TextView, val runsIcon: ImageView,
                         val rate: TextView, val addon: TextView) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        if (viewType == 1) return MoreHolder(ctx.label("", 12f, Ui.MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(10), ctx.dp(9), ctx.dp(10), ctx.dp(9))
            isFocusable = true
            isClickable = true
            background = card(ctx, round(Ui.SURFACE, 7, ctx), Ui.SURFACE_2, 7, 1)
            layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = ctx.dp(7) }
        })
        val row = FrameLayout(ctx).apply { layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = ctx.dp(7) } }
        val main = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(8), ctx.dp(6))
            isFocusable = true
            isClickable = true
        }
        row.addView(main, FrameLayout.LayoutParams(MATCH, WRAP))
        // the tile: resolution, the picture as a pill, the sound
        val tile = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = round(Ui.BG, 5, ctx)
            // 2 dp at the sides so "TrueHD · Atmos" stays on one line (mock)
            setPadding(ctx.dp(2), ctx.dp(5), ctx.dp(2), ctx.dp(5))
        }
        val res = ctx.label("", 14f, bold = true).apply { gravity = Gravity.CENTER }
        val pic = ctx.label("", 7f, bold = true).apply { gravity = Gravity.CENTER; setPadding(ctx.dp(5), ctx.dp(2), ctx.dp(5), ctx.dp(2)) }
        val snd = ctx.label("", 9f, Ui.MUTED).apply { gravity = Gravity.CENTER; isSingleLine = true; ellipsize = null }
        tile.addView(res)
        tile.addView(pic, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = ctx.dp(2) })
        tile.addView(snd, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = ctx.dp(2) })
        main.addView(tile, LinearLayout.LayoutParams(ctx.dp(68), WRAP).apply { marginEnd = ctx.dp(10) })

        val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val bolt = ImageView(ctx).apply { setImageResource(R.drawable.ic_mq_bolt) }
        top.addView(bolt, LinearLayout.LayoutParams(ctx.dp(12), ctx.dp(12)).apply { marginEnd = ctx.dp(5) })
        val tags = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(tags, LinearLayout.LayoutParams(0, WRAP, 1f))
        val size = ctx.label("", 11f, Ui.TEXT).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        top.addView(size)
        words.addView(top, LinearLayout.LayoutParams(MATCH, WRAP))
        // the file name scrolls when the card is focused
        val name = ctx.label("", 12f, Ui.DESC).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            marqueeRepeatLimit = -1
        }
        words.addView(name, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(4) })
        // the foot: running time, bitrate, then the provider on the right (no release group: Bikram, 2026-11-28)
        val foot = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val runsIcon = ImageView(ctx).apply { setImageResource(R.drawable.ic_mq_timer); setColorFilter(Ui.PEACH) }
        foot.addView(runsIcon, LinearLayout.LayoutParams(ctx.dp(11), ctx.dp(11)).apply { marginEnd = ctx.dp(3) })
        val runs = ctx.label("", 11f, Ui.PEACH).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        foot.addView(runs, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = ctx.dp(12) })
        val rate = ctx.label("", 11f, Ui.MUTED)
        foot.addView(rate, LinearLayout.LayoutParams(0, WRAP, 1f))
        val addon = ctx.addonChip("")
        foot.addView(addon)
        words.addView(foot, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(5) })
        main.addView(words, LinearLayout.LayoutParams(0, WRAP, 1f))

        // "…" at rest (mock); with the remote on the card the whole name scrolls
        main.onFocusChangeListener = View.OnFocusChangeListener { _, has ->
            name.ellipsize = if (has) android.text.TextUtils.TruncateAt.MARQUEE else android.text.TextUtils.TruncateAt.END
            name.isSelected = has
        }
        return Holder(row, main, res, pic, snd, bolt, tags, size, name, runs, runsIcon, rate, addon)
    }

    override fun onBindViewHolder(vh: RecyclerView.ViewHolder, position: Int): Unit = vh.bound(
        // everything the card shows (Smooth lists check, debug builds)
        if (position >= items.size) listOf("more", more, download) else items[position].let { listOf(it, position == 0 && download, it.key == willPlay, runtimeMin, download, compact, DeadSources.isDead(it.key), it.key == playing) }) {
        if (vh is MoreHolder) {
            vh.text.text = if (download) "More  ·  $more hidden (uncached torrents, disc images)" else "More  ·  $more other source${if (more == 1) "" else "s"}"
            vh.text.setOnClickListener { onMore() }
            return
        }
        val h = vh as Holder
        val s = items[position]
        val ctx = h.itemView.context
        // your own copy: the green card (mock: .src.emby)
        val emby = { line: Int -> GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Ui.GO_BG, Ui.EMBY_CARD_END)).apply {
            cornerRadius = ctx.dp(7).toFloat(); setStroke(ctx.dp(1), line)
        } }
        h.card.background = if (s.local) StateListDrawable().apply {
            addState(FOCUSED, emby(Ui.GO))
            addState(intArrayOf(), emby(Ui.EMBY_CARD_LINE))
        } else card(ctx, round(Ui.SURFACE, 7, ctx), Ui.SURFACE_2, 7, 1)
        h.res.text = s.resLabel
        // the pill says DV, HDR or SDR (mock); a Blu-ray DV (profile 7) plays as HDR on this TV, so it says HDR
        h.pic.text = when { s.dv && !s.dv7 -> "DV"; s.hdr -> "HDR"; else -> "SDR" }
        val (pfg, pbg) = when {
            s.dv && !s.dv7 -> Ui.BG to Ui.WARN
            s.hdr -> Ui.BG to Ui.HDR
            else -> Ui.TEXT to Ui.SDR_PILL
        }
        h.pic.setTextColor(pfg)
        h.pic.background = round(pbg, 3, ctx)
        h.snd.text = s.soundLabel
        h.snd.visibility = if (s.soundLabel.isEmpty()) View.GONE else View.VISIBLE

        h.bolt.visibility = if (s.instant && !s.local) View.VISIBLE else View.GONE
        h.tags.removeAllViews()
        val gap = { LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = ctx.dp(5) } }
        if (download) {
            val k = Radarr.kind(s)
            if (position == 0 && !Radarr.disc(s) && k != Radarr.Kind.TORRENT) h.tags.addView(ctx.badge("BEST PICK", Badge.GOLD), gap())
            // a cached torrent shows only the bolt, as on Sources (Bikram, 2026-11-28: it already says instant)
            if (k != Radarr.Kind.CACHED) h.tags.addView(ctx.badge(k.label, if (k == Radarr.Kind.USENET) Badge.SOLID else Badge.WARN), gap())
            if (Radarr.disc(s)) h.tags.addView(ctx.badge("DISC IMAGE", Badge.WARN), gap())
        }
        if (!download && s.key == playing) h.tags.addView(ctx.badge("PLAYING", Badge.SOLID), gap())
        else if (!download && s.key == willPlay) h.tags.addView(ctx.badge("WILL PLAY", Badge.SOLID), gap())
        // a source that came back dead (a takedown, a fake): said on the card, the card dimmed, still pickable
        val dead = !download && DeadSources.isDead(s.key)
        if (dead) h.tags.addView(ctx.badge("DOWN", Badge.DOWN), gap())
        h.itemView.alpha = if (dead) 0.45f else 1f
        for ((text, kind) in s.badges()) h.tags.addView(ctx.badge(text, kind), gap())
        h.size.text = if (download) listOf(s.size, Radarr.estimate(s.sizeBytes)).filter { it.isNotEmpty() }.joinToString("  ·  ") else s.size
        h.name.text = s.fileName.ifEmpty { s.name }

        // the running time: the source's own, else the title's (marked ≈)
        val runs = s.duration.ifEmpty { if (runtimeMin > 0) "≈ ${TitleActivity.runtimeText(runtimeMin)}" else "" }
        h.runs.text = runs
        h.runs.visibility = if (runs.isEmpty()) View.GONE else View.VISIBLE
        h.runsIcon.visibility = h.runs.visibility
        // Mbps from the size over the running time: about what the connection must keep up
        val mbps = Source.mbps(s, runtimeMin)
        h.rate.text = if (mbps >= 1 && !compact) "%.0f Mbps".format(mbps) else ""

        // the provider that serves the file, never the add-on that found it (Bikram, 2026-11-30); Download keeps where the release is listed
        val from = if (download) (if (s.local) Emby.serverName else TitleActivity.short(s.addon.name)) else s.provider
        h.addon.text = if (download) from.uppercase() else Source.chipLabel(from)
        h.addon.background = round(if (download) Ui.addonColor("download") else s.providerColor, 4, ctx)
        h.card.contentDescription = "${s.resLabel} ${s.pictureLabel} ${s.audio} $from"
        h.card.setOnClickListener { onPlay(s) }
    }
}

/** One row of a show's season or a collection's films: what it is, its picture, and how far you are */
data class TitleRow(
    val id: String,
    val title: String,
    val sub: String,
    val thumb: String,
    /** A film's poster (36 x 54) instead of an episode's still (96 x 54) */
    val poster: Boolean,
    val progress: Float = 0f,
    val done: Boolean = false,
    val next: Boolean = false,
    /** A YouTube id: the row is a trailer */
    val trailer: String = "",
    val json: JSONObject? = null,
    /** An episode's plot, two lines at most (Bikram, 2026-11-28) */
    val desc: String = "",
    /** The episode's TMDB score ("8.4"), shown at the end of its date line (Bikram, 2026-11-29) */
    val score: String = "",
)

/**
 * The rows under a show's season pills, or a collection's header (mock: s-show, s-coll):
 *   [UP NEXT   ]  E7 · The Quiet Island                       ✓
 *   [ still ▬▬ ]  12 Mar 2024  ·  50m  ·  28m left
 *                 The plot, two lines at most…
 * Watched rows are dimmed with a green tick; the one to play next has UP NEXT on its picture; the remote's has the white ring.
 */
class TitleRows(private val onFocus: (TitleRow) -> Unit, private val onPick: (TitleRow) -> Unit,
                private val onHold: (TitleRow, View) -> Unit) : RecyclerView.Adapter<TitleRows.Holder>() {
    val items = mutableListOf<TitleRow>()
    private var chosen = ""

    fun set(list: List<TitleRow>) {
        val before = items.toList()
        items.clear()
        items.addAll(list)
        // only a row whose words or picture changed is drawn again; its add-on JSON is not shown, so it is left out
        swapIn(before, list, TitleRow::id) { a, b -> a.copy(json = null) == b.copy(json = null) }
    }

    /** Rows that go before the rest (a season's trailers) */
    fun addTop(list: List<TitleRow>) {
        items.addAll(0, list)
        notifyItemRangeInserted(0, list.size)
    }

    /** Plots that arrived later (from TMDB), by row id */
    fun describe(texts: Map<String, String>) {
        items.forEachIndexed { i, r ->
            val d = texts[r.id] ?: return@forEachIndexed
            if (r.desc.isNotEmpty()) return@forEachIndexed
            items[i] = r.copy(desc = d)
            notifyItemChanged(i)
        }
    }

    /** Episode scores that arrived later (from TMDB), by row id */
    fun score(scores: Map<String, String>) {
        items.forEachIndexed { i, r ->
            val sc = scores[r.id] ?: return@forEachIndexed
            if (r.score == sc) return@forEachIndexed
            items[i] = r.copy(score = sc)
            notifyItemChanged(i)
        }
    }

    /** The row whose sources are showing (no ring: rings mean the remote) */
    fun choose(id: String) { chosen = id }

    /** The row OK was pressed on, while its sources come in before the player opens: a spinner on its picture */
    private var startingId = ""
    fun starting(id: String) {
        if (id == startingId) return
        val was = startingId
        startingId = id
        items.forEachIndexed { i, r -> if (r.id == was || r.id == id) notifyItemChanged(i) }
    }

    class Holder(val row: LinearLayout, val thumb: FrameLayout, val image: ImageView, val track: View, val bar: View,
                 val title: TextView, val sub: TextView, val desc: TextView, val tick: TextView, val next: TextView,
                 val spin: android.widget.ProgressBar) : RecyclerView.ViewHolder(row)

    override fun getItemCount() = items.size
    override fun getItemViewType(position: Int) = if (items[position].poster) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val poster = viewType == 1
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
            isFocusable = true
            isClickable = true
            background = card(ctx, round(Ui.ROW, 8, ctx), Ui.SURFACE_2, 8, 2)
            layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = ctx.dp(6) }
        }
        val w = if (poster) 36 else 96
        val thumb = FrameLayout(ctx).apply {
            background = round(Ui.SURFACE_2, if (poster) 4 else 5, ctx)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        thumb.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        // the progress bar sits inside the picture: 4 in from each side, 3 up from the bottom
        val track = View(ctx).apply { background = round(Ui.TRACK_ON_PICTURE, 2, ctx) }
        thumb.addView(track, FrameLayout.LayoutParams(MATCH, ctx.dp(3), Gravity.BOTTOM).apply { setMargins(ctx.dp(4), 0, ctx.dp(4), ctx.dp(3)) })
        val bar = View(ctx).apply { background = round(Ui.ACCENT, 2, ctx) }
        thumb.addView(bar, FrameLayout.LayoutParams(0, ctx.dp(3), Gravity.BOTTOM or Gravity.START).apply { setMargins(ctx.dp(4), 0, 0, ctx.dp(3)) })
        val spin = android.widget.ProgressBar(ctx).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.PEACH)
            visibility = View.GONE
        }
        thumb.addView(spin, FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER))
        row.addView(thumb, LinearLayout.LayoutParams(ctx.dp(w), ctx.dp(54)).apply { marginEnd = ctx.dp(10) })
        val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val title = ctx.label("", 13f, bold = true)
        val sub = ctx.label("", 11f, Ui.MUTED)
        words.addView(title)
        words.addView(sub, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(3) })
        val desc = ctx.label("", 10.5f, Ui.MUTED, lines = 2)
        words.addView(desc, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(4) })
        row.addView(words, LinearLayout.LayoutParams(0, WRAP, 1f))
        val tick = ctx.label("✓", 12f, Ui.GO, bold = true).apply { setPadding(0, 0, ctx.dp(6), 0) }
        row.addView(tick)
        // UP NEXT sits on the picture's top left corner, so the plot keeps the row's full width (Bikram, 2026-11-29)
        val next = ctx.label("UP NEXT", 8f, Ui.BG, bold = true).apply {
            letterSpacing = 0.06f
            background = round(Ui.ACCENT, 3, ctx)
            setPadding(ctx.dp(4), ctx.dp(1), ctx.dp(4), ctx.dp(1))
        }
        thumb.addView(next, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(ctx.dp(4), ctx.dp(4), 0, 0) })
        return Holder(row, thumb, image, track, bar, title, sub, desc, tick, next, spin)
    }

    override fun onBindViewHolder(h: Holder, position: Int): Unit = h.bound(items[position].let { r ->
        // everything the row shows (Smooth lists check, debug builds)
        listOf(r.id, r.title, r.sub, r.thumb, r.poster, r.progress, r.done, r.next, r.trailer, r.desc, r.score, r.id == chosen, r.id == startingId) }) {
        val r = items[position]
        val ctx = h.row.context
        val trailer = r.trailer.isNotEmpty()
        if (h.title.text.toString() != r.title) h.title.text = r.title
        h.title.scrollOnce(h.row.hasFocus())
        h.title.setTextColor(if (trailer) Ui.PEACH else Ui.TEXT)
        // the date line, then the TMDB score: "TMDB" muted, the score white and bold, as on the info line
        h.sub.text = if (r.score.isEmpty() || trailer) r.sub else SpannableStringBuilder(r.sub).apply {
            if (isNotEmpty()) append("  ·  ")
            append("TMDB ")
            val a = length
            append(r.score)
            setSpan(android.text.style.ForegroundColorSpan(Ui.TEXT), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(android.graphics.Typeface.BOLD), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        h.sub.visibility = if (h.sub.text.isEmpty()) View.GONE else View.VISIBLE
        h.desc.text = r.desc
        h.desc.visibility = if (r.desc.isEmpty()) View.GONE else View.VISIBLE
        h.tick.visibility = if (r.done && !trailer) View.VISIBLE else View.GONE
        h.next.visibility = if (r.next && !trailer) View.VISIBLE else View.GONE
        h.row.alpha = if (r.done && !r.next) 0.55f else 1f
        val w = ctx.dp(if (r.poster) 36 else 96) - ctx.dp(8)
        val p = r.progress.coerceIn(0f, 1f)
        val shows = p > 0f && !r.done && !trailer
        h.track.visibility = if (shows) View.VISIBLE else View.GONE
        h.bar.visibility = h.track.visibility
        h.bar.layoutParams = (h.bar.layoutParams as FrameLayout.LayoutParams).apply { width = (w * p).toInt() }
        h.spin.visibility = if (r.id == startingId && !trailer) View.VISIBLE else View.GONE
        h.image.setImageDrawable(null)
        r.thumb.takeIf { it.startsWith("http") }?.let { h.image.load(it) }
        // read by the emulator checks (tools/screens/tests/show-episodes.txt): which row is up next, which is ticked
        h.row.contentDescription = r.title + (if (r.next && !trailer) " · up next" else "") + (if (r.done && !trailer) " · watched" else "")
        h.row.setOnFocusChangeListener { _, has -> h.title.scrollOnce(has); if (has) onFocus(r) }
        h.row.setOnClickListener { onPick(r) }
        h.row.setOnLongClickListener { v -> onHold(r, v); true }
    }
}

/** Each add-on's answer for a title, kept 10 minutes: coming back to a page lists its sources at once */
object SourceCache {
    private const val KEEP_MS = 10 * 60_000L
    private val map = object : LinkedHashMap<String, Pair<Long, List<Source>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<Source>>>) = size > 60
    }
    @Synchronized fun get(key: String): List<Source>? = map[key]?.takeIf { System.currentTimeMillis() - it.first < KEEP_MS }?.second
    @Synchronized fun put(key: String, list: List<Source>) { map[key] = System.currentTimeMillis() to list }
    @Synchronized fun drop(key: String) { map.remove(key) }
}

/** One film of a collection (mock A2): what the row shows; ratings, cast and plot come from the film's details */
data class FilmRow(
    val id: String,
    val title: String,
    val year: String,
    val poster: String,
    val imdb: String,
    val runtime: String,
    /** null: no source is tagged Extended; "": tagged, its length not measured; else the measured length */
    val ext: String?,
    val starring: String,
    val desc: String,
    val progress: Float,
    /** "1h 25m watched · 1h 12m left", or "" */
    val watched: String,
    val done: Boolean,
    /** "lib" in the library, "dl" downloading, "" neither (only what a source or the server said) */
    val lib: String,
    /** Its details aren't in yet: skeleton bars where they go, so the card keeps its size when they come */
    val loading: Boolean = false,
    /** "🍅 94%" and "Metacritic 92" as Settings shows them, or "" */
    val rt: String = "",
    val mc: String = "",
)

/**
 * A collection's films (mock A2):
 *   [poster]  The Two Towers                            IN LIBRARY
 *             2002  ·  IMDb 8.8  ·  🍅 95%  ·  Metacritic 87  ·  2h 59m  ·  EXT 3h 55m
 *             Starring Elijah Wood, Ian McKellen…           (the chosen film only)
 *             The plot, two lines (three on the chosen film)…
 *             [extras: the Plays line, the buttons, the library line] (the chosen film only)
 * The chosen film is bigger (a 104 x 156 poster) and hosts [extras], the page's own views, so the
 * buttons are the same ones whichever film is chosen. Rows are not focusable: the remote is on the buttons.
 */
class FilmRows(private val extras: View) : RecyclerView.Adapter<FilmRows.Holder>() {
    val items = mutableListOf<FilmRow>()
    var chosen = ""
        private set
    /** The remote is on the chosen film's buttons: its card gets the white ring */
    private var ring = false

    init { setHasStableIds(true) }
    override fun getItemId(position: Int) = items[position].id.hashCode().toLong()
    override fun getItemCount() = items.size

    fun set(list: List<FilmRow>) {
        val before = items.toList()
        items.clear()
        items.addAll(list)
        // only a card whose words changed is rebuilt (the trace, 2026-11-29: every card on each film's details)
        swapIn(before, list, FilmRow::id)
    }

    /** Another film is chosen: both rows repaint at once (not on the next layout), so the buttons move with it */
    fun choose(id: String, list: RecyclerView) {
        val old = chosen
        chosen = id
        for (k in listOf(old, id).distinct()) {
            val p = items.indexOfFirst { it.id == k }
            if (p < 0) continue
            val h = list.findViewHolderForAdapterPosition(p) as? Holder
            if (h != null) paint(h, items[p]) else notifyItemChanged(p)
        }
    }

    fun ring(on: Boolean, list: RecyclerView) {
        if (on == ring) return
        ring = on
        val p = items.indexOfFirst { it.id == chosen }
        if (p < 0) return
        // not laid out yet (the page has just opened): repaint it when it is
        (list.findViewHolderForAdapterPosition(p) as? Holder)?.let { paint(it, items[p]) } ?: notifyItemChanged(p)
    }

    class Holder(val row: LinearLayout, val thumb: FrameLayout, val image: ImageView, val title: TextView, val tag: FrameLayout,
                 val meta: MetaLine, val star: TextView, val desc: TextView, val prog: LinearLayout, val bar: View,
                 val watched: TextView, val slot: FrameLayout) : RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
            clipChildren = false
            clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { bottomMargin = ctx.dp(10) }
        }
        val thumb = FrameLayout(ctx).apply {
            background = round(Ui.SURFACE_2, 5, ctx)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        thumb.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        row.addView(thumb, LinearLayout.LayoutParams(ctx.dp(SMALL_W), ctx.dp(SMALL_H)).apply { marginEnd = ctx.dp(12) })
        val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        // the title, then (on the other films) the IN LIBRARY / DOWNLOADING tag by it
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = ctx.label("", 14f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        head.addView(title, LinearLayout.LayoutParams(WRAP, WRAP))
        val tag = FrameLayout(ctx)
        head.addView(tag, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(8) })
        words.addView(head, LinearLayout.LayoutParams(MATCH, WRAP))
        val meta = MetaLine(ctx, 11f)
        // one height whatever the line holds (chips, words or a skeleton), so the card never changes size
        words.addView(meta.view, LinearLayout.LayoutParams(WRAP, ctx.dp(18)).apply { topMargin = ctx.dp(3) })
        val star = ctx.label("", 11f, Ui.MUTED)
        words.addView(star, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(3) })
        val desc = ctx.label("", 12f, Ui.DESC, lines = 2, reserve = true).apply { setLineSpacing(0f, 1.25f) }
        words.addView(desc, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(3) })
        // how far you are, under the plot (the chosen film only)
        val track = FrameLayout(ctx).apply { background = round(Ui.TRACK, 2, ctx); clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND }
        val bar = View(ctx).apply { background = round(Ui.ACCENT, 2, ctx) }
        track.addView(bar, FrameLayout.LayoutParams(0, MATCH))
        val prog = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        prog.addView(track, LinearLayout.LayoutParams(ctx.dp(BAR_W), ctx.dp(3)))
        val watched = ctx.label("", 11f, Ui.MUTED)
        prog.addView(watched, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(8) })
        words.addView(prog, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(4) })
        val slot = FrameLayout(ctx).apply { clipChildren = false; clipToPadding = false }
        words.addView(slot, LinearLayout.LayoutParams(MATCH, WRAP))
        row.addView(words, LinearLayout.LayoutParams(0, WRAP, 1f))
        return Holder(row, thumb, image, title, tag, meta, star, desc, prog, bar, watched, slot)
    }

    override fun onBindViewHolder(h: Holder, position: Int): Unit = h.bound(items[position].let { listOf(it, it.id == chosen, ring) }) { traced("mq.bindFilm") { paint(h, items[position]) } }

    override fun onViewRecycled(h: Holder) {
        if (extras.parent === h.slot) h.slot.removeView(extras)
    }

    private fun paint(h: Holder, r: FilmRow) {
        val ctx = h.row.context
        val big = r.id == chosen
        h.row.background = round(if (big) Ui.SURFACE_2 else Ui.ROW, 8, ctx, 2, if (big && ring) Color.WHITE else Color.TRANSPARENT)
        h.row.alpha = if (r.done && !big) 0.55f else 1f
        val w = if (big) BIG_W else SMALL_W
        h.thumb.layoutParams = (h.thumb.layoutParams as LinearLayout.LayoutParams).apply { width = ctx.dp(w); height = ctx.dp(if (big) BIG_H else SMALL_H) }
        // the title alone (cut short with "…"), a ✓ when watched, and the library tag; the year leads the next line
        h.title.text = SpannableStringBuilder(r.title).apply {
            if (r.done) {
                append("  ")
                val a = length
                append("✓")
                setSpan(android.text.style.ForegroundColorSpan(Ui.GO), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        h.title.textSize = if (big) 17f else 14f
        // the chosen card's title is held to the card's width, so a long one scrolls instead of running past it
        // (the other cards keep their tag right after the title)
        (h.title.layoutParams as LinearLayout.LayoutParams).let { lp ->
            val w = if (big) 0 else WRAP
            if (lp.width != w) { lp.width = w; lp.weight = if (big) 1f else 0f; h.title.layoutParams = lp }
        }
        h.title.scrollOnce(big)
        // the ratings line: the year, IMDb, RT and Metacritic (the server's OMDb), the running time, then EXT
        // only when a source says Extended
        h.meta.set(listOf(r.year, r.rt, r.mc, r.runtime), lead = false)
        // IMDb as the mock's yellow chip and its score, just after the year
        r.imdb.takeIf { it.isNotEmpty() }?.let { score ->
            val at = if (r.year.isNotEmpty()) 1 else 0
            (h.meta.view.getChildAt(at)?.layoutParams as? LinearLayout.LayoutParams)?.marginStart = ctx.dp(9)
            val imdb = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            imdb.addView(ctx.badge("IMDb", Badge.IMDB))
            imdb.addView(ctx.label(score, 11f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(4) })
            h.meta.view.addView(imdb, at, LinearLayout.LayoutParams(WRAP, WRAP).apply { if (at > 0) marginStart = ctx.dp(9) })
        }
        // still loading: a bar where the ratings go
        if (r.loading) h.meta.view.addView(View(ctx).apply { background = Skeleton(1, ctx.dp(14).toFloat(), ctx.dp(3).toFloat()); contentDescription = "skeleton" },
            LinearLayout.LayoutParams(ctx.dp(120), ctx.dp(14)).apply { if (h.meta.view.childCount > 0) marginStart = ctx.dp(9) })
        r.ext?.let { h.meta.view.addView(ctx.badge(if (it.isEmpty()) "EXT" else "EXT $it", Badge.EXTENDED), LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(9) }) }
        // the other films carry a small library tag by the title; the chosen one has its own library line
        h.tag.removeAllViews()
        if (!big) when (r.lib) {
            "lib" -> h.tag.addView(ctx.badge("IN LIBRARY", Badge.LIB))
            "dl" -> h.tag.addView(ctx.badge("DOWNLOADING", Badge.GOLD))
        }
        h.tag.visibility = if (h.tag.childCount > 0) View.VISIBLE else View.GONE
        h.star.text = if (r.starring.isEmpty()) "" else SpannableStringBuilder("Starring ").apply {
            val a = length
            append(r.starring)
            setSpan(android.text.style.ForegroundColorSpan(Ui.DESC), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // the chosen card always has its Starring line, so it doesn't grow when the cast comes in
        h.star.visibility = if (big) View.VISIBLE else View.GONE
        h.star.skeleton(big && r.loading, 1)
        h.desc.text = r.desc
        h.desc.setLines(if (big) 3 else 2)
        h.desc.maxLines = if (big) 3 else 2
        h.desc.skeleton(r.loading && r.desc.isEmpty(), if (big) 3 else 2)
        // how far you are, under the plot of the chosen film
        val p = r.progress.coerceIn(0f, 1f)
        h.prog.visibility = if (big && p > 0f && !r.done) View.VISIBLE else View.GONE
        // the time beside the bar: what you've watched (bold) and what is left
        h.watched.text = SpannableStringBuilder(r.watched).apply {
            val cut = r.watched.indexOf(" · ")
            if (cut > 0) {
                setSpan(android.text.style.ForegroundColorSpan(Ui.TEXT), 0, cut, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, cut, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // the chosen card breathes a little more (mock A3): more padding, more room between its lines
        val pad = ctx.dp(if (big) 10 else 6)
        h.row.setPadding(pad, pad, pad, pad)
        val gap = ctx.dp(if (big) 6 else 3)
        for (v in listOf(h.meta.view, h.star, h.desc, h.prog)) v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply { topMargin = gap }
        h.bar.layoutParams = (h.bar.layoutParams as FrameLayout.LayoutParams).apply { width = (ctx.dp(BAR_W) * p).toInt() }
        if (h.image.tag != r.poster) {
            h.image.tag = r.poster
            h.image.setImageDrawable(null)
            r.poster.takeIf { it.startsWith("http") }?.let { h.image.load(it) }
        }
        h.row.contentDescription = r.title
        // the chosen film carries the page's buttons
        if (big) {
            (extras.parent as? ViewGroup)?.takeIf { it !== h.slot }?.removeView(extras)
            if (extras.parent == null) h.slot.addView(extras, FrameLayout.LayoutParams(MATCH, WRAP))
        } else if (extras.parent === h.slot) h.slot.removeView(extras)
    }

    companion object {
        const val SMALL_W = 64
        const val SMALL_H = 96
        const val BIG_W = 104
        const val BIG_H = 156
        /** The progress bar under the chosen film's plot (mock A2) */
        const val BAR_W = 120
    }
}
