package com.notdxbi.dxbi.tv.marquee

import com.nuvio.tv.R
import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** What every screen shares while the app runs */
object Session {
    var addons: List<Addon> = emptyList()
        // debug builds: tools/screens/tests/addon-order.sh's stand-in add-ons (the emulator has no Stremio account)
        get() = if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG && Prefs.ready && Prefs.on("test_addons", false)) testAddons else field

    private val testAddons by lazy {
        fun one(id: String, name: String, vararg res: String) =
            Addon("http://10.0.2.2:8096/$id/manifest.json", JSONObject().put("id", "test.$id").put("name", name).put("resources", org.json.JSONArray(res.toList())))
        listOf(one("torrentio", "Torrentio", "stream"), one("aio", "AIOStreams", "stream"), one("cinemeta", "Cinemeta", "catalog", "meta"))
    }

    /** The account's add-ons, fetched again when the app was restarted on a later screen */
    suspend fun ensureAddons(): List<Addon> {
        if (addons.isEmpty()) addons = try { Api.addons() } catch (_: Exception) { emptyList() }
        if (Play.library.isEmpty()) try { Play.library = Api.library().associateBy { it.optString("_id") }.toMutableMap() } catch (_: Exception) { }
        return addons
    }

    // ---- The year and IMDb rating under every poster and in the hero ----
    /** id to (year, rating), read once from the title's details when a catalog or the library left them out */
    private val captions = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private val asking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val captionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val captionLimit = Semaphore(4)

    fun yearOf(item: Item) = item.year.ifEmpty { captions[item.id]?.first.orEmpty() }
    fun ratingOf(item: Item) = item.rating.ifEmpty { captions[item.id]?.second.orEmpty() }

    /** Calls [done] once the year and rating are known (at once when they already are) */
    fun caption(item: Item, done: () -> Unit) {
        if ((item.year.isNotEmpty() && item.rating.isNotEmpty()) || captions.containsKey(item.id) || item.id.isEmpty()) return
        if (!asking.add(item.id)) return
        captionScope.launch {
            val m = captionLimit.withPermit { withTimeoutOrNull(8_000) { withContext(Dispatchers.IO) { meta(item.type, item.id) } } }
            asking.remove(item.id)
            if (m == null) return@launch
            val full = Item.from(m)
            captions[item.id] = full.year to full.rating
            done()
        }
    }

    /** A title's details, from the first add-on that has them (Cinemeta) */
    suspend fun meta(type: String, id: String): JSONObject? {
        val key = "$type/$id"
        metas.get(key)?.let { return it }
        for (a in ensureAddons().filter { it.supports("meta", type, id) }) {
            try { Api.read(a.url("meta", type, id), 10_000) { it.optJSONObject("meta") }?.let { metas.put(key, it); return it } } catch (_: Exception) { }
        }
        return null
    }

    /** The last 150 titles' details, kept while the app runs (the disk cache keeps them a day) */
    private val metas = android.util.LruCache<String, JSONObject>(150)

    /** Under a poster: one score, the IMDb rating or the Rotten Tomatoes score as chosen in Settings (Bikram, 2026-11-30: one, IMDb) */
    fun scoresLine(item: Item): String =
        if (Prefs.underPosters == 1) Omdb.known(item.id)?.rt?.takeIf { it.isNotEmpty() && Prefs.showRt }?.let { "🍅 $it" }.orEmpty()
        else ratingOf(item).takeIf { it.isNotEmpty() && Prefs.showImdb }?.let { "★ $it" }.orEmpty()

    fun trailerId(meta: JSONObject?): String? {
        meta ?: return null
        meta.optJSONArray("trailerStreams").objects().firstOrNull()?.optString("ytId")?.ifEmpty { null }?.let { return it }
        return meta.optJSONArray("trailers").objects().firstOrNull { it.optString("type", "Trailer") == "Trailer" }?.optString("source")?.ifEmpty { null }
    }

    fun open(activity: Activity, item: Item, autoplay: Boolean = false) {
        activity.startActivity(Intent(activity, TitleActivity::class.java)
            .putExtra("id", item.id).putExtra("type", item.type).putExtra("name", item.name)
            .putExtra("poster", item.poster).putExtra("background", item.background.ifEmpty { item.poster })
            .putExtra("description", item.description).putExtra("year", item.year)
            .putExtra("videoId", item.videoId).putExtra("autoplay", autoplay))
    }

    /**
     * A library entry's kind. A show left part-way keeps an episode id ("tt0121955:3:5") as its spot, and that is
     * what makes it a show: the entry's own "type" is whatever wrote it first (another Stremio app, an older
     * build), and a show whose entry was not typed "series" opened on the movie page from Continue watching.
     */
    fun typeOf(e: JSONObject): String {
        val video = e.optJSONObject("state")?.optString("video_id").orEmpty()
        return if (Regex("""tt\d+:\d+:\d+""").matches(video)) "series" else e.optString("type")
    }

    /** Library entries in progress, newest first */
    fun continueWatching(library: Collection<JSONObject>): List<Item> = library
        .filter { !it.optBoolean("removed") && (it.optJSONObject("state")?.optLong("timeOffset") ?: 0) > 0 }
        .sortedByDescending { it.optJSONObject("state")?.optString("lastWatched").orEmpty() }
        .take(20)
        .map { e ->
            val s = e.optJSONObject("state")!!
            val video = s.optString("video_id").takeIf { it != "null" }.orEmpty()
            val parts = video.split(':')
            val ep = if (typeOf(e) == "series" && parts.size >= 3) "S${parts[parts.size - 2]} E${parts.last()}" else ""
            val left = ((s.optLong("duration") - s.optLong("timeOffset")) / 60_000).coerceAtLeast(1)
            Item(e.optString("_id"), typeOf(e), e.optString("name"), e.optString("poster"), "", "", "",
                progress = (s.optLong("timeOffset").toFloat() / s.optLong("duration").coerceAtLeast(1)).coerceIn(0f, 1f),
                videoId = video, subtitle = listOf(ep, "$left min left").filter { it.isNotEmpty() }.joinToString(" · "))
        }

    /** "Resume" (with the episode, for a show) when the title was left part-way, else "Play" */
    fun playWord(item: Item): String {
        val state = Play.library[item.id]?.optJSONObject("state") ?: return "Play"
        if (state.optLong("timeOffset") <= 30_000) return "Play"
        val parts = state.optString("video_id").split(':')
        return if (item.type == "series" && parts.size >= 3) "Resume S${parts[parts.size - 2]} · E${parts.last()}" else "Resume"
    }

    fun watchlist(library: Collection<JSONObject>): List<Item> = library
        .filter { !it.optBoolean("removed") && !it.optBoolean("temp") }
        .sortedByDescending { it.optString("_mtime") }
        .take(40)
        .map { e -> Item(e.optString("_id"), e.optString("type"), e.optString("name"), e.optString("poster"), "", "", "") }
}

/** An episode label on a card ("S2 E7") */
private val EPISODE = Regex("""S\d+ E\d+""")

/** One row of posters (or wide pictures with progress, for Continue watching) */
class CardsAdapter(items: List<Item>, val wide: Boolean, private val onFocus: (Item) -> Unit, private val onOpen: (Item) -> Unit,
                   /** Home's rows use smaller cards, so the first two rows show whole, year and rating included */
                   private val compact: Boolean = false) :
    RecyclerView.Adapter<CardsAdapter.Holder>() {
    private var items: List<Item> = items

    /** The row's cards changed: only the cards whose content changed are drawn again ([swapIn]) */
    fun set(list: List<Item>) {
        val before = items
        items = list
        swapIn(before, list, Item::id)
    }

    class Holder(view: View, val card: FrameLayout, val image: ImageView, val title: android.widget.TextView, val sub: android.widget.TextView?, val bar: View?,
                 val year: android.widget.TextView?, val rating: android.widget.TextView?, val theaters: View? = null) : RecyclerView.ViewHolder(view) {
        /** A placeholder card's slow pulse, stopped when the holder shows a title again */
        var pulse: android.animation.ObjectAnimator? = null
    }

    override fun getItemCount() = items.size
    override fun getItemViewType(position: Int) = if (wide) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val w = ctx.dp(if (wide) (if (compact) 176 else 200) else (if (compact) 100 else 112))
        val h = ctx.dp(if (wide) (if (compact) 99 else 112) else (if (compact) 150 else 168))
        val card = FrameLayout(ctx).apply {
            layoutParams = if (wide) RecyclerView.LayoutParams(w, h).apply { marginEnd = ctx.dp(12) } else LinearLayout.LayoutParams(w, h)
            background = round(Ui.SURFACE_2, 8, ctx)
            foreground = icon(ctx, com.nuvio.tv.R.drawable.mq_focus)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            focusGrow(Ui.GROW)
        }
        // the title shows while the picture loads (or when there is none)
        val title = ctx.label("", 13f, bold = true, lines = 3).apply { setPadding(ctx.dp(10), 0, ctx.dp(10), ctx.dp(14)) }
        card.addView(title, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(image, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        var sub: android.widget.TextView? = null
        var bar: View? = null
        if (wide) {
            val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ctx.dp(10), 0, ctx.dp(10), ctx.dp(10)) }
            val t2 = ctx.label("", 13f, bold = true)
            sub = ctx.label("", 11f, Ui.MUTED)
            words.addView(t2); words.addView(sub)
            card.addView(words, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            card.tag = t2
            val track = View(ctx).apply { setBackgroundColor(Ui.HERO_TRACK) }
            card.addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(3), Gravity.BOTTOM))
            bar = View(ctx).apply { setBackgroundColor(Ui.ACCENT) }
            card.addView(bar, FrameLayout.LayoutParams(0, ctx.dp(3), Gravity.BOTTOM))
        }
        if (wide) return Holder(card, card, image, title, sub, bar, null, null)
        // posters: the year on the left under the picture, the IMDb rating on the right
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            layoutParams = RecyclerView.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ctx.dp(12) }
        }
        box.addView(card)
        // a film still in cinemas only: IN THEATERS on its poster
        val theaters = ctx.badge("IN THEATERS", Badge.WARN).apply { visibility = View.GONE }
        card.addView(theaters, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(ctx.dp(6), ctx.dp(6), 0, 0) })
        val info = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dp(2), ctx.dp(7), ctx.dp(2), 0) }
        val year = ctx.label("", 11f, Ui.MUTED)
        info.addView(year, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val rating = ctx.label("", 11f, Ui.ACCENT, bold = true)
        info.addView(rating)
        box.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return Holder(box, card, image, title, sub, bar, year, rating, theaters)
    }

    override fun onBindViewHolder(holder: Holder, position: Int): Unit = holder.bound(items[position]) {
        val item = items[position]
        holder.pulse?.cancel(); holder.pulse = null; holder.card.alpha = 1f
        holder.title.text = item.name
        holder.card.contentDescription = item.name
        // a placeholder: an empty card of the row's shape, pulsing until its title is in (RowPlan)
        if (item.type == RowPlan.TYPE) {
            holder.card.contentDescription = "Loading"
            holder.image.setImageDrawable(null)
            (holder.card.tag as? android.widget.TextView)?.text = ""
            holder.sub?.text = ""; holder.year?.text = ""; holder.rating?.text = ""
            holder.bar?.layoutParams = (holder.bar?.layoutParams as? FrameLayout.LayoutParams)?.apply { width = 0 }
            holder.pulse = android.animation.ObjectAnimator.ofFloat(holder.card, View.ALPHA, 1f, 0.55f).apply {
                duration = 800; repeatMode = android.animation.ValueAnimator.REVERSE; repeatCount = android.animation.ValueAnimator.INFINITE; start()
            }
            holder.card.setOnClickListener(null)
            holder.card.setOnLongClickListener { true }
            holder.card.setOnKeyListener(null)
            holder.card.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) Ui.GROW else 1f).scaleY(if (has) Ui.GROW else 1f).setDuration(120).start()
                if (has) onFocus(item)
            }
            if (holder.card.hasFocus()) onFocus(item)
            return@bound
        }
        // a Live TV channel: its logo whole on the card, its group under its name; OK plays it
        val channel = item.type == Live.TYPE
        holder.image.scaleType = if (channel) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        holder.image.setPadding(if (channel) holder.card.dp(20) else 0, if (channel) holder.card.dp(12) else 0, if (channel) holder.card.dp(20) else 0, if (channel) holder.card.dp(30) else 0)
        if (wide && channel) {
            // the name shows once, in the card's bottom line (never also behind a see-through logo)
            holder.title.text = ""
            (holder.card.tag as android.widget.TextView).text = item.name
            holder.sub?.text = item.subtitle
            holder.bar?.layoutParams = (holder.bar?.layoutParams as FrameLayout.LayoutParams).apply { width = 0 }
            holder.image.load(item.poster.ifEmpty { null })
        } else if (wide) {
            (holder.card.tag as android.widget.TextView).text = item.name
            // Continue watching: "94 min left · 2006 · ★ 8.0" (collections keep their own line)
            fun fillWide() {
                holder.sub?.text = if (item.type == Collections.TYPE) item.subtitle
                    else listOf(item.subtitle, Session.yearOf(item), Session.scoresLine(item)).filter { it.isNotEmpty() }.joinToString("  ·  ")
            }
            fillWide()
            if (item.type != Collections.TYPE) {
                Session.caption(item) { if (holder.bindingAdapterPosition == position) fillWide() }
                if (Prefs.underPosters == 1) Omdb.fetch(item.id) { if (holder.bindingAdapterPosition == position) fillWide() }
            }
            holder.bar?.layoutParams = (holder.bar?.layoutParams as FrameLayout.LayoutParams).apply { width = (holder.card.layoutParams.width * item.progress).toInt() }
            holder.image.load(backdropFor(item))
        } else {
            holder.image.load(item.poster.ifEmpty { null })
            // a talk-show appearance says which episode under its poster ("S2 E7"), so two of one show differ
            val episode = item.subtitle.takeIf { item.videoId.isNotEmpty() && EPISODE.matches(it) }
            fun fill() {
                holder.year?.text = episode ?: Session.yearOf(item)
                holder.rating?.text = Session.scoresLine(item)
                holder.theaters?.visibility = if (Tmdb.inTheaters(item)) View.VISIBLE else View.GONE
                Tmdb.checkTheaters(item) { if (holder.bindingAdapterPosition == position) fill() }
            }
            fill()
            Session.caption(item) { if (holder.bindingAdapterPosition == position) fill() }
            if (Prefs.underPosters == 1) Omdb.fetch(item.id) { if (holder.bindingAdapterPosition == position) fill() }
        }
        holder.card.setOnClickListener { onOpen(item) }
        // the same three keys on every poster in the app: OK opens, ▶ plays, Hold OK the quick menu
        holder.card.setOnLongClickListener { v -> if (!channel) v.context.activity()?.let { QuickMenu.show(it, v, item) }; true }
        holder.card.setOnKeyListener { v, code, e ->
            if (code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY && code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return@setOnKeyListener false
            if (e.action == android.view.KeyEvent.ACTION_UP) { if (channel) onOpen(item) else v.context.activity()?.let { QuickMenu.play(it, item) } }
            true
        }
        holder.card.setOnFocusChangeListener { v, has ->
            if (has) v.unclipParents()
            v.brighten(has)
            v.animate().scaleX(if (has) Ui.GROW else 1f).scaleY(if (has) Ui.GROW else 1f).setDuration(120).start()
            v.elevation = if (has) v.dp(6).toFloat() else 0f
            if (has) onFocus(item)
        }
        // a card that keeps the focus while it is given another title (a new page's rows) shows the new one up top
        if (holder.card.hasFocus()) onFocus(item)
    }
}

/** The rows on Home, one under the other */
class RowsAdapter(private val onFocus: (Item) -> Unit, private val onOpen: (Item) -> Unit,
                  /** Home's posters (100 dp), on every page of rows */
                  private val compact: Boolean = true) : RecyclerView.Adapter<RowsAdapter.Holder>() {
    val rows = mutableListOf<Row>()
    private val pool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 40); setMaxRecycledViews(1, 16) }

    init { setHasStableIds(true) }
    override fun getItemId(position: Int) = rows[position].title.hashCode().toLong()

    class Holder(view: LinearLayout, val title: android.widget.TextView, val list: RecyclerView) : RecyclerView.ViewHolder(view) {
        /** The row this holder shows: the same row again keeps its cards and only redraws the changed ones */
        var shows = ""
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, 0, 0, ctx.dp(6))
            clipChildren = false
            clipToPadding = false
        }
        // the row's name sits 12 dp above its cards (6 here and 6 of the list's room for the focus)
        val title = ctx.label("", 16f, bold = true).apply { setPadding(ctx.dp(16), 0, 0, ctx.dp(6)) }
        val list = scrollList(ctx).apply {
            layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false).apply { initialPrefetchItemCount = 6 }
            setRecycledViewPool(pool)
            // room for the focused card to grow and show its whole ring
            setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(48), ctx.dp(6))
            itemAnimator = null
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        box.addView(title)
        box.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return Holder(box, title, list)
    }

    override fun onBindViewHolder(holder: Holder, position: Int): Unit = holder.bound(rows[position].let { listOf(it.title, it.wide, it.items) }) {
        val row = rows[position]
        // "Movies  4": the row's name, and how many it holds in small muted figures
        holder.title.text = android.text.SpannableStringBuilder(row.title).apply {
            if (row.items.isNotEmpty() && row.items[0].type != RowPlan.TYPE) {
                val a = length
                append("   ${row.items.size}")
                setSpan(android.text.style.ForegroundColorSpan(Ui.MUTED), a, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.AbsoluteSizeSpan(12, true), a, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // the same row with new cards: only the changed cards are drawn again, and the row keeps its place
        val cards = holder.list.adapter as? CardsAdapter
        if (cards != null && holder.shows == row.title && cards.wide == row.wide) cards.set(row.items)
        else holder.list.adapter = CardsAdapter(row.items, row.wide, onFocus, onOpen, compact = compact)
        holder.shows = row.title
    }
}

/**
 * The rows list of every browse page (Home, Search, Discover), so they all look and move the same:
 * the focused row docks at the top with its title, rows scrolled past the edges are cut off there,
 * and there is room under the last row for it to dock too.
 */
fun rowsList(ctx: android.content.Context, rows: RowsAdapter): RecyclerView = scrollList(ctx).apply {
    layoutManager = DockedRows(ctx)
    adapter = rows
    itemAnimator = null
    setPadding(0, 0, 0, ctx.dp(320))
    descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    setItemViewCacheSize(4)
}

private class DockedRows(ctx: android.content.Context) : LinearLayoutManager(ctx) {
    override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: android.graphics.Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean {
        val dy = child.top - parent.paddingTop
        if (dy == 0) return false
        if (immediate) parent.scrollBy(0, dy) else parent.smoothScrollBy(0, dy)
        return true
    }
}

fun typeName(type: String): String = when (type) {
    "movie" -> "Movies"
    "series" -> "Shows"
    else -> type.replaceFirstChar { it.uppercase() }
}

/** A small focusable word (a filter or a season) that shows when it is the chosen one */
fun android.content.Context.chip(text: String): android.widget.TextView = label(text, 13f, bold = true).apply {
    setPadding(dp(12), dp(6), dp(12), dp(6))
    background = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), round(android.graphics.Color.WHITE, 16, this@chip))
        addState(intArrayOf(android.R.attr.state_selected), round(Ui.BUTTON_MAIN, 16, this@chip))
        addState(intArrayOf(), round(Ui.BUTTON, 16, this@chip))
    }
    setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(Ui.BG, Ui.ACCENT, Ui.TEXT)))
    focusGrow(1.05f)
}

/** Changes a pill button's icon and word */
fun setPill(button: LinearLayout, iconRes: Int?, text: String, sub: String? = null) {
    if (iconRes != null) (button.getChildAt(0) as? ImageView)?.setImageResource(iconRes)
    val words = button.getChildAt(button.childCount - 1) as LinearLayout
    (words.getChildAt(0) as android.widget.TextView).text = text
    if (sub != null) (words.findViewWithTag<android.widget.TextView>("sub"))?.text = sub
    // a longer word ("Play" to "Play next") must widen the button, not be cut to "Pl…"
    var v: android.view.View? = words
    while (v != null) { v.requestLayout(); v = v.parent as? android.view.View }
}

/** The activity behind a view's context (a view's context can be a wrapper around it) */
fun android.content.Context.activity(): Activity? {
    var c: android.content.Context? = this
    while (c is android.content.ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}
