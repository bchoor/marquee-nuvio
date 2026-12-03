package com.notdxbi.dxbi.tv.marquee

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import com.notdxbi.dxbi.tv.BuildConfig
import com.nuvio.tv.R
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Every title page, one frame (the mock-up's movie, show, episode and collection pages):
 *   the side menu; the title's picture full screen behind a navy fade;
 *   on the left, from the content edge (92 dp, 408 wide): the header (poster | logo or name, meta,
 *   round icons), then the plot and facts (a movie, an episode) or a list (a show's seasons and
 *   episodes, a collection's films);
 *   on the right, 420 dp: the sources, best first, with the filter summary; ▶ at their edge opens
 *   the filter sheet and the panel moves beside it.
 * The pages differ only in what fills those slots ([Mode]); the layout and the keys are the same.
 */
open class TitleActivity : PageActivity() {
    /**
     * The Sources panel over the player (SourcesOverlayActivity): only the panel and its filter sheet are drawn, on a
     * see-through page with no menu, and a pick goes back to the player instead of starting a film. Everything else
     * (the cards, the filter pill and sheet, the order, the sources kept in [SourceCache]) is this page's own.
     */
    protected open val asOverlay: Boolean get() = false
    /** Nuvio-based build: the panel opened from Nuvio's page, so a pick starts the player like the title page does */
    protected open val startsPlayer: Boolean get() = false
    private var overlayFocused = false
    private enum class Mode { MOVIE, SHOW, EPISODE, COLLECTION }
    private lateinit var mode: Mode
    /** The page's title: the film, the show (also on an episode page), or the collection */
    private lateinit var item: Item
    /** What Play plays: the film, the show, or the collection's focused film */
    private lateinit var target: Item
    private var videoId = ""
    private var episodeLabel = ""
    /** Play pressed while the sources are still coming: it starts once they're in. Until then the page says so at once (Bikram, 2026-11-29: every press shows feedback right away) */
    private var autoplay = false
        set(v) { field = v; paintStarting() }

    override val area get() = when (mode) { Mode.SHOW, Mode.EPISODE -> HomeActivity.SHOWS; Mode.COLLECTION -> HomeActivity.COLLECTIONS; Mode.MOVIE -> HomeActivity.MOVIES }
    override val topLevel = false
    override val sheetShade = false

    // ---- sources ----
    private val sources = mutableListOf<Source>()
    private val counts = LinkedHashMap<String, Int>()
    private val failed = LinkedHashMap<String, String>()
    private var asking = 0
    private var loadJob: Job? = null
    /** "More" pressed: every source, not only the best few of each resolution */
    private var showAll = false
    /**
     * The filter (Bikram, 2026-11-29): every chip starts unticked and you tick what you want; several can be
     * ticked in a group (OR), and a group with none ticked shows everything. What's ticked belongs to this title
     * only ([TitleFilters], Bikram 2026-11-30: a show's episodes share it, nothing reaches another title); a title
     * not filtered yet starts where Settings > Sources says.
     */
    private val picked = HashMap<String, MutableSet<String>>()
    /** This page only: a stuck filter that would hide every source gives way until you change it here */
    private var givenWay = false
    /** true once you change the filter here; until then a filter that would hide every source gives way */
    private var filtersTouched = false

    // ---- the list (a show's episodes, a collection's films) ----
    private var episodes: List<JSONObject> = emptyList()
    private var seasons: List<Int> = emptyList()
    /** Each season's trailers (YouTube ids), seasons without one left out; the "Trailers" chip lists them all */
    private var trailers: List<Pair<Int, List<String>>> = emptyList()
    private var season = 1
    private var films: List<Collections.Film> = emptyList()
    private val filmMinutes = HashMap<String, Int>()
    private var rowFocus: Job? = null
    private var showMeta: JSONObject? = null
    // ---- a collection (mock A2): rich film rows, the chosen one carrying the buttons ----
    private lateinit var filmRows: FilmRows
    /** The chosen film's own lines, moved with it: the Plays line, the buttons, the library line */
    private lateinit var extras: LinearLayout
    private lateinit var playsBolt: ImageView
    private lateinit var playsLine: TextView
    private lateinit var libBox: LinearLayout
    private lateinit var libIcon: ImageView
    private lateinit var libText: TextView
    private lateinit var libSub: TextView
    private lateinit var libBar: android.widget.ProgressBar
    private lateinit var libPct: TextView
    private var restartButton: IconPill? = null
    private lateinit var collIcons: LinearLayout
    // a collection's head (mock A3): the banner box, its picture, its line of words and buttons, the description
    private lateinit var headBox: FrameLayout
    private lateinit var headPic: FrameLayout
    private lateinit var banner: ImageView
    private lateinit var headLine: LinearLayout
    private lateinit var headText: LinearLayout
    private lateinit var headDesc: TextView
    private var headOpen = true
    private lateinit var stack: FrameLayout
    private lateinit var headRoot: View
    private lateinit var listFade: View
    /** The open head's height, once laid out; how many head fades are running */
    private var openH = 0
    private var headFading = 0
    private var listSliding = false
    /** Runs when the list's fold slide ends (dropped if another move cancels it; that move asks again) */
    private var afterMove: (() -> Unit)? = null
    private var pinButton: IconPill? = null
    private var collZone: Zone? = null
    /** Each film's details (Cinemeta): plot, cast, IMDb rating, running time, trailer */
    private val filmMeta = HashMap<String, JSONObject>()
    /** Films whose details were asked for and answered (or failed): the rest show skeletons */
    private val filmAsked = HashSet<String>()
    /** A film a source tagged Extended: "" when its length isn't measured, else that length */
    private val filmExt = HashMap<String, String>()
    /** "lib" or "dl" for films a source or the server said so of */
    private val filmLib = HashMap<String, String>()
    /** Another film was just chosen and its sources are asked for after a short pause (racing ▲ ▼ asks nothing) */
    private var pendingLoad = false
    private var dlLine = ""
    private var dlPct = -1

    // ---- the views ----
    private lateinit var backdrop: ImageView
    private lateinit var left: LinearLayout
    private lateinit var poster: ImageView
    private lateinit var logo: ImageView
    private lateinit var name: TextView
    private lateinit var kicker: TextView
    private lateinit var epTitle: TextView
    private lateinit var meta: MetaLine
    private lateinit var progress: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progressBar: View
    private lateinit var sdesc: TextView
    private lateinit var icons: LinearLayout
    private lateinit var plot: TextView
    private lateinit var facts: TextView
    private lateinit var pills: PillRow
    private lateinit var rowsList: RecyclerView
    private val rows = TitleRows(onFocus = ::rowFocused, onPick = ::rowPicked, onHold = ::rowHeld)
    private lateinit var panel: LinearLayout
    private lateinit var heading: TextView
    private lateinit var headNote: TextView
    private lateinit var summary: TextView
    private lateinit var sourcesList: RecyclerView
    private lateinit var sheet: Sheet
    private var waitBox: View? = null
    private var waitBar: View? = null

    private lateinit var playButton: IconPill
    private var trailerButton: IconPill? = null
    private var listButton: IconPill? = null
    private var downloadButton: IconPill? = null
    private var cancelButton: IconPill? = null
    private var replaceButton: IconPill? = null
    private var upButton: IconPill? = null
    private var watchedButton: IconPill? = null
    private var downButton: IconPill? = null
    /** The movie page's bottom line: In Jellyfin (or the download's state) and which source Play uses */
    private var libLine: LinearLayout? = null
    private var movieLibText: TextView? = null
    private var libPlays: TextView? = null
    private lateinit var downloadNote: TextView
    private lateinit var downloadBar: android.widget.ProgressBar
    private var trailerYt: String? = null
    // the zones (nav-spec.md): the left column (icons, season pills, the list) beside the panel (filter pill over the sources)
    private lateinit var iconsZone: Zone
    private var pillsZone: Zone? = null
    private var listZone: Zone? = null
    private lateinit var filterZone: Zone
    private lateinit var sourcesZone: Zone

    // ---- Download (a film not in Emby): the panel lists Radarr's releases, and OK sends one ----
    private var downloading = false
    private val releases = mutableListOf<Source>()
    private val releaseCounts = LinkedHashMap<String, Int>()
    private var releaseStatus = ""
    private var releaseJob: Job? = null
    private var searching = false
    private var indexersDone = false
    private val movieLock = kotlinx.coroutines.sync.Mutex()
    private var radarrId = 0
    private var radarrTmdb = 0
    /** The server looked and Radarr didn't have the film: listing its releases adds it, so leaving takes it back */
    private var radarrAbsent = false
    private var addedHere = false
    private var sent = false
    /** The film is in the library already: the release picked in Download replaces that copy */
    private var redownload = false
    private var followJob: Job? = null
    private var embyJob: Job? = null

    private val adapter: SourcesAdapter = SourcesAdapter({ if (downloading) send(it) else play(it) }) {
        // "More": the other sources join the list below, and the remote moves onto the first of them
        // (Bikram, 2026-11-30: More on a show page sent the remote to the season strip): the More line goes away, so the
        // remote first steps onto the card above it, never leaving the list, then onto the first new card once it is laid out
        val at = adapter.items.size
        if (at > 0) sourcesList.findViewHolderForAdapterPosition(at - 1)?.itemView?.requestFocus()
        showAll = true
        render()
        sourcesList.post { itemAt(sourcesList, at) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) { MainWatch.watch(15_000); MainWatch.frames(window, 15_000); android.util.Log.i("Marquee", "page created at ${android.os.SystemClock.uptimeMillis()}") }
        // DOWN marks other TVs made (through the Marquee server) before the sources are ranked
        lifecycleScope.launch { if (DeadSources.pull()) render() }
        val x = intent
        item = Item(x.getStringExtra("id").orEmpty(), x.getStringExtra("type").orEmpty(), x.getStringExtra("name").orEmpty(),
            x.getStringExtra("poster").orEmpty(), x.getStringExtra("background").orEmpty(), x.getStringExtra("description").orEmpty(),
            x.getStringExtra("year").orEmpty(), videoId = x.getStringExtra("videoId").orEmpty())
        // the emulator test starts a film already on My List (debug builds only)
        if (BuildConfig.DEBUG && x.getBooleanExtra("testOnList", false)) Play.library[item.id] = Api.libraryItem(null, item).put("removed", false).put("temp", false)
        // and one left part-way ("testResumeMs"), so Play shows as Resume (tools/screens/tests/resume-icon.txt)
        if (BuildConfig.DEBUG && x.hasExtra("testResumeMs")) Play.library[item.id] = Api.libraryItem(null, item).put("removed", true).put("temp", false).also {
            it.getJSONObject("state").put("timeOffset", x.getLongExtra("testResumeMs", 0)).put("video_id", item.id).put("duration", 8_520_000L)
        }
        // and a show whose episode "testWatched" was finished, so the next one is up next (tools/screens/tests/show-episodes.txt)
        if (BuildConfig.DEBUG) x.getStringExtra("testWatched")?.let { ep ->
            Prefs.setSet(WatchState.WATCHED, Prefs.set(WatchState.WATCHED) + ep)
            Play.library[item.id] = Api.libraryItem(null, item).put("removed", false).put("temp", false).also {
                it.getJSONObject("state").put("timeOffset", 0).put("video_id", ep).put("lastWatched", Api.now())
            }
        }
        // only a fresh page plays by itself: one rebuilt behind the player (the TV switching to the film's
        // frame rate or HDR, or Android reclaiming memory) would start the film again over the one playing,
        // so Back from the player looked like a restart (Bikram, 2026-11-28)
        autoplay = savedInstanceState == null && x.getBooleanExtra("autoplay", false)
        mode = when {
            item.type == Collections.TYPE -> Mode.COLLECTION
            item.type == "series" && x.getBooleanExtra("episodePage", false) && item.videoId.isNotEmpty() -> Mode.EPISODE
            item.type == "series" -> Mode.SHOW
            else -> Mode.MOVIE
        }
        target = item
        build()
        if (asOverlay) {
            menu.view.visibility = View.GONE
            // the remote starts on the filter pill; it moves onto the first card once there is one (see render)
            sourcesList.post { focus(filterZone) }
        }
        name.text = shownName()
        name.scrollOnce(true)
        backdrop.load(backdropFor(item))
        if (mode == Mode.COLLECTION) {
            banner.load(backdropFor(item))
            headDesc.text = item.description
            headDesc.visibility = if (headOpen && item.description.isNotBlank()) View.VISIBLE else View.GONE
        }
        if (mode != Mode.COLLECTION) {
            if (mode == Mode.MOVIE) poster.load(backdropFor(item)) else item.poster.takeIf { it.startsWith("http") }?.let { poster.load(it) }
            loadLogo(item.id)
        }
        if (mode == Mode.SHOW) sdesc.text = item.description else if (mode != Mode.COLLECTION) plot.text = item.description
        paintList()

        lifecycleScope.launch {
            Session.ensureAddons()
            when (mode) {
                Mode.MOVIE -> { videoId = item.id; loadSources() }
                Mode.EPISODE, Mode.SHOW -> if (item.videoId.isNotEmpty()) { videoId = item.videoId; episodeLabel = labelFor(item.videoId); loadSources() }
                Mode.COLLECTION -> {}
            }
            if (mode == Mode.COLLECTION) { loadFilms(); return@launch }
            if (Trakt.loadThumbs()) paintThumbs()
            val m = Session.meta(item.type, item.id)
            if (m != null) fill(m) else if (mode == Mode.SHOW && videoId.isEmpty()) headNote.text = "Couldn't load the episodes"
        }
    }

    // ================================================================ the layout

    private fun build() {
        val page = FrameLayout(this)
        backdrop = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        page.addView(backdrop, match())
        // over the player only the panel is drawn: no picture, no fades, no left column (the video shows through)
        if (asOverlay) backdrop.visibility = View.GONE else {
            page.addView(View(this).apply { background = fade(GradientDrawable.Orientation.LEFT_RIGHT, Ui.TITLE_FADE, Ui.TITLE_FADE_AT) }, match())
            page.addView(View(this).apply { background = fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Ui.TITLE_FADE_BOTTOM, android.graphics.Color.TRANSPARENT), floatArrayOf(0f, 0.4f)) }, match())
        }

        left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        // a collection (mock A3): its banner and description over the films, folding to one page line
        if (mode == Mode.COLLECTION) {
            // the head lies over the films; the list never changes size, it only slides (see foldHead)
            stack = FrameLayout(this).apply { clipChildren = true }
            left.addView(stack, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        } else left.addView(when (mode) { Mode.MOVIE -> movieTop(); else -> header() })
        when (mode) {
            Mode.MOVIE -> {
                // mock 2026-11-28: banner and meta line, then the story and the people, then the buttons, then the library line
                plot = label("", 13f, Ui.DESC, lines = 4).apply { setLineSpacing(0f, 1.42f) }
                left.addView(plot, column(top = 8))
                facts = label("", 12f, Ui.MUTED, lines = 2).apply { setLineSpacing(0f, 1.45f) }
                left.addView(facts, column(top = 8))
                icons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
                fillIcons()
                left.addView(icons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
                left.addView(libraryLine(), column(top = 12))
            }
            Mode.EPISODE -> {
                plot = label("", 13f, Ui.DESC, lines = 4).apply { setLineSpacing(0f, 1.45f) }
                left.addView(plot, column(top = GAP))
                facts = label("", 12f, Ui.MUTED, lines = 2).apply { setLineSpacing(0f, 1.45f) }
                left.addView(facts, column(top = GAP))
                downloadNote = label("", 12f, Ui.MUTED).apply { visibility = View.GONE }
                left.addView(downloadNote, column(top = GAP))
                downloadBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                    visibility = View.GONE
                }
                left.addView(downloadBar, LinearLayout.LayoutParams(dp(280), dp(4)).apply { topMargin = dp(6) })
            }
            Mode.SHOW, Mode.COLLECTION -> {
                if (mode == Mode.SHOW) {
                    pills = PillRow(this) { i -> seasons.getOrNull(i)?.let { if (it != season) showSeason(it) } }
                    left.addView(pills.view, column(top = GAP - 4))
                }
                rowsList = scrollList(this).apply {
                    itemAnimator = null
                    if (mode == Mode.COLLECTION) {
                        filmRows = FilmRows(buildExtras())
                        layoutManager = CentreLayout(context)
                        adapter = filmRows
                        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) filmRows.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                            fun log(what: String) { if (CentreLayout.watchFrom > 0) android.util.Log.i("Marquee", "fold: adapter $what at +${android.os.SystemClock.uptimeMillis() - CentreLayout.watchFrom} ms") }
                            override fun onChanged() = log("all changed")
                            override fun onItemRangeChanged(a: Int, n: Int) = log("changed $a+$n")
                            override fun onItemRangeChanged(a: Int, n: Int, payload: Any?) = log("changed $a+$n")
                            override fun onItemRangeInserted(a: Int, n: Int) = log("inserted $a+$n")
                            override fun onItemRangeRemoved(a: Int, n: Int) = log("removed $a+$n")
                        })
                        // the films above and below fade out at the list's edges (mock A2)
                        isVerticalFadingEdgeEnabled = true
                        setFadingEdgeLength(dp(56))
                        // room below the last film, so it can sit in the middle. The first film sits at the top, under
                        // the collection's head (mock A3). Item spacing, not padding: the fade is drawn at the padding
                        // line, so padding would fade the chosen film itself (seen on the Sony, v0.1.97)
                        addItemDecoration(object : RecyclerView.ItemDecoration() {
                            override fun getItemOffsets(out: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                                val p = parent.getChildAdapterPosition(view)
                                out.top = 0
                                out.bottom = if (p >= 0 && p == state.itemCount - 1) endRoom() else 0
                            }
                        })
                        addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                            if (bottom - top != oldBottom - oldTop) v.post { (v as RecyclerView).invalidateItemDecorations() }
                        }
                    } else {
                        layoutManager = KeylineLayout(context)
                        adapter = rows
                    }
                }
                if (mode == Mode.COLLECTION) {
                    stack.addView(rowsList, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply { topMargin = shutTop() })
                    // while the head is open the list's own bottom fade is below the page: this one stands in for it
                    listFade = View(this).apply { background = fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Ui.BG, android.graphics.Color.TRANSPARENT), floatArrayOf(0f, 1f)) }
                    stack.addView(listFade, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(56), Gravity.BOTTOM))
                    stack.addView(collHead(), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                } else left.addView(rowsList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(if (mode == Mode.SHOW) GAP - 4 else GAP)
                })
            }
        }
        val coll = mode == Mode.COLLECTION
        page.addView(left, FrameLayout.LayoutParams(dp(if (coll) Ui.COLL_LIST_W else if (mode == Mode.MOVIE) Ui.TITLE_LEFT_W_MOVIE else Ui.TITLE_LEFT_W), FrameLayout.LayoutParams.MATCH_PARENT).apply {
            marginStart = dp(Ui.EDGE)
            topMargin = dp(if (coll) Ui.LINE_TOP else Ui.TITLE_TOP)
            bottomMargin = dp(if (coll) Ui.COLL_LIST_BOTTOM else Ui.TITLE_BOTTOM)
        })

        if (asOverlay) left.visibility = View.GONE
        panel = sourcesPanel()
        page.addView(panel, panelPlace(beside = false))
        setFrame(page)
        sheet = Sheet(this, "Filter sources")
        addSheet(sheet)
        buildSheet()
        declareZones()
        if (!asOverlay) playButton.takeIf { it.visibility == View.VISIBLE }?.requestFocus()
        // a collection: the chosen film's card has the white ring while the remote is on its buttons, and sits in the middle
        if (coll) rowsList.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            val inList = now != null && inside(rowsList, now)
            if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) android.util.Log.i("Marquee", "fold: focus ${now?.javaClass?.simpleName} ${(now as? TextView)?.text ?: now?.contentDescription ?: ""} inList=$inList")
            filmRows.ring(inList, rowsList)
            if (inList) rowsList.post { centre() }
        }
    }

    /**
     * A collection's head (mock A3). While the first film is chosen: the collection's artwork as a banner, with
     * COLLECTION, its name, films, years and how many watched, and its own buttons (My List, More like this),
     * then its description. Further in, it folds to one page line so the films get the room.
     */
    private fun collHead(): View {
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        headRoot = head
        // the open head's height sets where the list rests while the first film is chosen
        head.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (headOpen && headFading == 0 && bottom - top > 0) { openH = bottom - top; if (!listSliding) rowsList.translationY = openShift().toFloat() }
        }
        headBox = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        headPic = FrameLayout(this).apply {
            background = round(Ui.SURFACE_2, 10, this@TitleActivity)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        banner = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        headPic.addView(banner, match())
        headPic.addView(View(this).apply { background = fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Ui.BANNER_FADE, android.graphics.Color.TRANSPARENT), floatArrayOf(0f, 0.75f)) }, match())
        headBox.addView(headPic, match())
        headLine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false }
        headText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headText.addView(label("COLLECTION", 11f, Ui.PEACH, bold = true).apply { letterSpacing = 0.1f })
        name = label("", 26f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        headText.addView(name, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        meta = MetaLine(this, 12f)
        headText.addView(meta.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        headLine.addView(headText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // the collection's own buttons, as before: My List (pins the collection) and More like this
        collIcons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        val pin = icon(Icons.MY_LIST, "My List").apply { setOnClickListener { Collections.togglePin(item); updatePinButton() }; pinButton = this }
        collIcons.addView(pin, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(Ui.TITLE_ICON)))
        if (Tmdb.enabled) collIcons.addView(icon(R.drawable.ic_mq_like, "More like this").apply { setOnClickListener { moreLikeThis() } },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(Ui.TITLE_ICON)).apply { marginStart = dp(8) })
        headLine.addView(collIcons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(14) })
        headBox.addView(headLine, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        head.addView(headBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(Ui.COLL_BANNER_H)))
        headDesc = label("", 12f, Ui.DESC, lines = 2).apply { setLineSpacing(0f, 1.4f) }
        head.addView(headDesc, column(top = 10))
        updatePinButton()
        foldHead(open = true, force = true)
        return head
    }

    /**
     * The head open (banner, description) while the first film is chosen, else folded to one line.
     * Only slides and fades (stock ViewPropertyAnimator, on hardware layers), so the TV never lays the page out
     * mid-move: the list keeps one size and slides; the head fades out, is laid out once while hidden, and fades in.
     */
    private fun foldHead(open: Boolean, force: Boolean = false) {
        if (mode != Mode.COLLECTION || (open == headOpen && !force)) return
        headOpen = open
        if (force) {
            shapeHead(open)
            backdrop.visibility = if (open) View.INVISIBLE else View.VISIBLE
            listFade.alpha = if (open) 1f else 0f
            return
        }
        val ease = android.view.animation.DecelerateInterpolator(1.5f)
        // the films slide to their place (open: under the banner; folded: under the line)
        rowsList.animate().cancel()
        listSliding = true
        afterMove = null
        // the fold check (tools/screens/fold.sh, debug builds): how often the list was laid out while the head moved,
        // after the first frame (that one takes the chosen card's new size), up to the slide's end
        val debug = com.notdxbi.dxbi.tv.BuildConfig.DEBUG
        var base = -1
        var watchers: List<Pair<View, View.OnLayoutChangeListener>> = emptyList()
        if (debug) {
            CentreLayout.watchFrom = android.os.SystemClock.uptimeMillis()
            LayoutWatch.from = CentreLayout.watchFrom
            rowsList.postOnAnimation { rowsList.post { base = CentreLayout.passes } }
            // which view changed size or place in the move, so a layout the check counts names its cause
            val views = ArrayList<View>()
            fun walk(v: View) { views.add(v); if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
            walk(rowsList); walk(headRoot)
            watchers = views.map { v ->
                val l = View.OnLayoutChangeListener { w, l, t, r, b, ol, ot, or, ob ->
                    if (CentreLayout.watchFrom > 0 && (r - l != or - ol || b - t != ob - ot || l != ol || t != ot)) {
                        val name = try { resources.getResourceEntryName(w.id) } catch (_: Exception) { "" }
                        android.util.Log.i("Marquee", "fold: view ${w.javaClass.simpleName}$name ${or - ol}x${ob - ot}@$ol,$ot -> ${r - l}x${b - t}@$l,$t at +${android.os.SystemClock.uptimeMillis() - CentreLayout.watchFrom} ms")
                    }
                }
                v.addOnLayoutChangeListener(l); v to l
            }
        }
        rowsList.animate().translationY(if (open) openShift().toFloat() else 0f).setDuration(FOLD_MS).setInterpolator(ease)
            .withEndAction {
                listSliding = false
                if (debug) {
                    CentreLayout.watchFrom = 0
                    LayoutWatch.from = 0
                    for ((v, l) in watchers) v.removeOnLayoutChangeListener(l)
                    if (base >= 0) android.util.Log.i("Marquee", "fold ${if (open) "open" else "shut"}: list layouts during the move ${CentreLayout.passes - base}")
                }
                // what waited for the move (the chosen card's source line) runs once it has ended, not on a parallel timer
                afterMove?.let { afterMove = null; it() }
            }.start()
        listFade.animate().cancel()
        listFade.animate().alpha(if (open) 1f else 0f).setDuration(FOLD_MS).withLayer().start()
        fadeBackdrop(show = !open)
        // the head: out, re-shaped once while hidden, back in
        headFading = 1
        headRoot.animate().cancel()
        headRoot.animate().alpha(0f).setDuration(FOLD_MS / 2).setInterpolator(ease).withLayer().withEndAction {
            shapeHead(headOpen)
            headRoot.animate().alpha(1f).setDuration(FOLD_MS / 2).setInterpolator(ease).withLayer().withEndAction { headFading = 0 }.start()
        }.start()
    }

    /** Lays the head out open (banner, name, meta, description) or folded (one line); never while it shows */
    private fun shapeHead(open: Boolean) {
        headPic.visibility = if (open) View.VISIBLE else View.GONE
        headBox.layoutParams = (headBox.layoutParams as LinearLayout.LayoutParams).apply {
            height = dp(if (open) Ui.COLL_BANNER_H else Ui.TITLE_ICON)
        }
        headLine.gravity = if (open) Gravity.BOTTOM else Gravity.CENTER_VERTICAL
        headLine.setPadding(if (open) dp(14) else 0, 0, if (open) dp(14) else 0, if (open) dp(10) else 0)
        headText.orientation = if (open) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        headText.gravity = if (open) Gravity.START else Gravity.CENTER_VERTICAL
        headText.layoutParams = (headText.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (open) 0 else LinearLayout.LayoutParams.WRAP_CONTENT; weight = if (open) 1f else 0f
        }
        name.textSize = if (open) 26f else 18f
        for (v in listOf(name, meta.view)) v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply {
            marginStart = if (open) 0 else dp(10); topMargin = if (open) dp(2) else 0
        }
        headDesc.visibility = if (open && item.description.isNotBlank()) View.VISIBLE else View.GONE
        if (films.isNotEmpty()) paintHeadMeta() else fitName()
    }

    /** Where the list's top sits: under the folded line */
    private fun shutTop() = dp(Ui.TITLE_ICON + HEAD_GAP_SHUT)

    /** How far down the list rests while the head is open (under the description) */
    private fun openShift() = (if (openH > 0) openH + dp(HEAD_GAP_OPEN) - shutTop() else dp(Ui.COLL_BANNER_H)).coerceAtLeast(0)

    /** On the folded line a long collection name is cut short ("…"), so the collection's buttons stay on the page, clear of Sources */
    private fun fitName() {
        if (headOpen) { name.maxWidth = Int.MAX_VALUE; return }
        // set now when the line is laid out (so the fold animates to the right size), else once it is
        if (headLine.width == 0) { headLine.post { if (!headOpen && headLine.width > 0) fitName() }; return }
        val any = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        fun natural(v: View) = v.apply { measure(any, any) }.measuredWidth
        // the folded line has no side padding: its full width less the kicker, the meta, the buttons and the gaps
        val room = headLine.width - natural(collIcons) - dp(14) - natural(headText.getChildAt(0)) - natural(meta.view) - dp(20)
        name.maxWidth = room.coerceAtLeast(dp(80))
    }

    /** The page backdrop fades in as the banner folds away, and out as it opens again */
    private fun fadeBackdrop(show: Boolean) {
        backdrop.animate().cancel()
        if (show) {
            if (backdrop.visibility != View.VISIBLE) { backdrop.alpha = 0f; backdrop.visibility = View.VISIBLE }
            backdrop.animate().alpha(1f).setDuration(FOLD_MS).withLayer().start()
        } else backdrop.animate().alpha(0f).setDuration(FOLD_MS).withLayer().withEndAction { backdrop.visibility = View.INVISIBLE; backdrop.alpha = 1f }.start()
    }

    /** "8 films · 2001 – 2011 · 0 of 8 watched"; the years only on the open head (the folded line has less room) */
    private fun paintHeadMeta() {
        val s = Collections.standing(films)
        val years = films.mapNotNull { it.year.take(4).toIntOrNull() }
        val span = if (headOpen && years.isNotEmpty()) (if (years.min() == years.max()) "${years.min()}" else "${years.min()} – ${years.max()}") else ""
        meta.set(listOf("${films.size} films", span, if (s.total > 0 && s.watched >= s.total) "All ${s.total} watched" else "${s.watched} of ${s.total} watched"))
        fitName()
    }

    private fun updatePinButton() {
        val b = pinButton ?: return
        b.show(Icons.myList(Collections.isPinned(item.id)))
    }

    /**
     * The chosen film's own lines (mock A2), one set moved from film to film: which source Resume plays,
     * the buttons, and the library line (only when the film is in the library or on its way).
     */
    private fun buildExtras(): View {
        extras = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val plays = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        playsBolt = ImageView(this).apply { setImageResource(R.drawable.ic_mq_bolt); visibility = View.GONE }
        plays.addView(playsBolt, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(5) })
        playsLine = label("", 10f, Ui.MUTED)
        plays.addView(playsLine, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        extras.addView(plays, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        icons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        fillIcons()
        extras.addView(icons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        libBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        libBox.addView(View(this).apply { setBackgroundColor(Ui.TAG) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        val lib = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        libIcon = ImageView(this)
        lib.addView(libIcon, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(7) })
        libText = label("", 11f, Ui.WARN, bold = true)
        lib.addView(libText)
        libSub = label("", 11f, Ui.MUTED)
        lib.addView(libSub, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
        libBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.WARN)
            visibility = View.GONE
        }
        lib.addView(libBar, LinearLayout.LayoutParams(0, dp(3), 1f).apply { marginStart = dp(7) })
        libPct = label("", 11f, Ui.WARN, bold = true).apply { visibility = View.GONE }
        lib.addView(libPct, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) })
        libBox.addView(lib, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        extras.addView(libBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        return extras
    }

    /** The room above the first film and below the last: enough for either to sit in the middle */
    private fun endRoom() = (rowsList.height / 2 - dp(CHOSEN_HALF)).coerceAtLeast(0)

    /** Puts film [pos] in the middle at once (the first film at the top) */
    private fun jumpTo(pos: Int) =
        (rowsList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, if (pos == 0) 0 else endRoom())

    /** The chosen film's card in the middle of the list (mock A2: the films above and below fade at the edges) */
    private fun centre() {
        if (mode != Mode.COLLECTION) return
        val pos = filmRows.items.indexOfFirst { it.id == filmRows.chosen }
        if (pos < 0) return
        val lm = rowsList.layoutManager as LinearLayoutManager
        val v = lm.findViewByPosition(pos)
        if (v == null) { jumpTo(pos); return }
        val dy = (v.top + v.bottom) / 2 - rowsList.height / 2
        if (dy != 0) rowsList.smoothScrollBy(0, dy, android.view.animation.DecelerateInterpolator(1.5f), FOLD_MS.toInt())
    }

    private fun column(top: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    /** The movie page's top (mock 2026-11-28): the 16:9 backdrop with the logo (or name) on it, the meta line under it */
    private fun movieTop(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val banner = FrameLayout(this).apply {
            background = round(Ui.SURFACE_2, 8, this@TitleActivity)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        banner.addView(poster, match())
        banner.addView(View(this).apply { background = fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Ui.TITLE_FADE_BOTTOM, android.graphics.Color.TRANSPARENT), floatArrayOf(0f, 0.45f)) }, match())
        name = label("", 26f, bold = true, lines = 1).apply { setShadowLayer(dp(6).toFloat(), 0f, dp(2).toFloat(), Ui.BG) }
        banner.addView(name, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            marginStart = dp(14); marginEnd = dp(14); bottomMargin = dp(10)
        })
        logo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.INVISIBLE }
        banner.addView(logo, FrameLayout.LayoutParams(dp(LOGO_W - 60), dp(LOGO_H), Gravity.BOTTOM or Gravity.START).apply { marginStart = dp(14); bottomMargin = dp(10) })
        col.addView(banner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(Ui.MOVIE_BANNER_H)))
        meta = MetaLine(this, 12f)
        col.addView(meta.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        // the other pages' parts, never shown here
        kicker = label(""); epTitle = label(""); sdesc = label("")
        progress = LinearLayout(this); progressText = label(""); progressBar = View(this)
        return col
    }

    /** The movie page's last line: "In Jellyfin · 4K DV · Atmos · 61.2 GB" or the download's state, and "Plays: …" at the right */
    private fun libraryLine(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = round(Ui.FILL, 6, this@TitleActivity); setPadding(dp(10), dp(6), dp(10), dp(6)); visibility = View.GONE }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        movieLibText = label("", 11f, Ui.MUTED)
        row.addView(movieLibText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        libPlays = label("", 11f, Ui.MUTED)
        row.addView(libPlays, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        box.addView(row)
        downloadNote = label("", 11f, Ui.MUTED).apply { visibility = View.GONE }
        box.addView(downloadNote, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        downloadBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            visibility = View.GONE
        }
        box.addView(downloadBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(4) })
        libLine = box
        return box
    }

    /** Fills the library line from the sources: your copy, the download's state, and what Play will use */
    private fun paintLibrary() {
        val box = libLine ?: return
        val mine = sources.firstOrNull { it.local }
        movieLibText?.text = if (mine == null) "" else SpannableStringBuilder().apply {
            append("In $EMBY"); setSpan(ForegroundColorSpan(Ui.GO), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("   " + listOf(listOf(mine.resLabel, mine.pictureLabel.takeIf { it != "SDR" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" "), mine.soundLabel, mine.size)
                .filter { it.isNotEmpty() }.joinToString(" · "))
        }
        val best = pick()
        libPlays?.text = if (best == null || best.local) "" else "Plays: ${Source.chipLabel(best.provider)} ${best.resLabel}"
        box.visibility = if (movieLibText?.text.isNullOrEmpty() && libPlays?.text.isNullOrEmpty() && downloadNote.visibility != View.VISIBLE) View.GONE else View.VISIBLE
    }

    /** The header: the poster, and beside it (to its foot) the logo or name, the lines under it and the round icons */
    private fun header(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; clipChildren = false; clipToPadding = false }
        poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = round(Ui.SURFACE_2, 7, this@TitleActivity)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            elevation = dp(8).toFloat()
        }
        row.addView(poster, LinearLayout.LayoutParams(dp(Ui.TITLE_POSTER_W), dp(Ui.TITLE_POSTER_H)))
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        // the logo art, or the name in its place at its size
        val slot = FrameLayout(this)
        val slotH = if (mode == Mode.EPISODE) LOGO_H_SMALL else LOGO_H
        name = label("", if (mode == Mode.EPISODE) 22f else 28f, bold = true, lines = 1).apply {
            if (mode != Mode.EPISODE) { letterSpacing = 0.14f; isAllCaps = true }
        }
        slot.addView(name, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        logo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.INVISIBLE }
        slot.addView(logo, FrameLayout.LayoutParams(dp(LOGO_W), dp(slotH), Gravity.BOTTOM or Gravity.START))
        info.addView(slot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(slotH)))
        kicker = label("", 12f, Ui.PEACH, bold = true).apply { letterSpacing = 0.08f; visibility = if (mode == Mode.EPISODE) View.VISIBLE else View.GONE }
        info.addView(kicker, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        epTitle = label("", 20f, bold = true).apply { visibility = if (mode == Mode.EPISODE) View.VISIBLE else View.GONE }
        info.addView(epTitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        meta = MetaLine(this)
        info.addView(meta.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        // a collection: how far you are
        progress = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = if (mode == Mode.COLLECTION) View.VISIBLE else View.GONE }
        progressText = label("", 12f, Ui.TEXT, bold = true)
        progress.addView(progressText)
        val track = FrameLayout(this).apply { background = round(Ui.TRACK, 9, this@TitleActivity); clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND }
        progressBar = View(this).apply { setBackgroundColor(Ui.ACCENT) }
        track.addView(progressBar, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
        progress.addView(track, LinearLayout.LayoutParams(dp(PROGRESS_W), dp(4)).apply { marginStart = dp(10) })
        info.addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        // a show: two lines of its description
        sdesc = label("", 11f, Ui.SDESC, lines = 2).apply { setLineSpacing(0f, 1.35f); visibility = if (mode == Mode.SHOW) View.VISIBLE else View.GONE }
        info.addView(sdesc, LinearLayout.LayoutParams(dp(SDESC_W), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })
        icons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        fillIcons()
        info.addView(icons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
        return row
    }

    private fun icon(res: Int, name: String) = iconButton(res, name, sizeDp = Ui.TITLE_ICON, nameSp = 11f)

    /** The round icons, 8 dp apart: what each page has (the mock-up's lists) */
    private fun fillIcons() {
        val list = mutableListOf<IconPill>()
        if (mode == Mode.COLLECTION) { filmIcons(list); return }
        playButton = icon(Icons.PLAY, "Play").apply { setOnClickListener { pick()?.let { play(it) } } }
        if (mode == Mode.MOVIE || mode == Mode.EPISODE) list += playButton else playButton.visibility = View.GONE
        // mock 2026-11-28: Resume, restart, +, thumbs up, thumbs down, Trailer, More like this, Download
        if (mode == Mode.MOVIE) list += icon(Icons.RESTART, "Play from the start").apply {
            visibility = View.GONE
            setOnClickListener { pick()?.let { startOver = true; play(it) } }
            restartButton = this
        }
        if (mode != Mode.EPISODE) list += icon(Icons.MY_LIST, "My List").apply { setOnClickListener { toggleList() }; listButton = this }
        if (mode == Mode.MOVIE) list += icon(Icons.watched(false).icon, "Watched").apply { setOnClickListener { markMovieWatched() }; watchedButton = this }
        if (mode == Mode.MOVIE || mode == Mode.SHOW) {
            list += icon(R.drawable.ic_mq_thumb_up, "Thumbs up").apply { setOnClickListener { toggleThumb("up") }; upButton = this }
            list += icon(R.drawable.ic_mq_thumb_down, "Thumbs down").apply { setOnClickListener { toggleThumb("down") }; downButton = this }
        }
        if (mode == Mode.MOVIE || mode == Mode.SHOW) list += icon(R.drawable.ic_mq_trailer, "Trailer").apply {
            visibility = View.GONE
            setOnClickListener { trailerYt?.let { Play.trailer(this@TitleActivity, it, item.name) } }
            trailerButton = this
        }
        if (mode != Mode.EPISODE && Tmdb.enabled) list += icon(R.drawable.ic_mq_discover, "More like this").apply { setOnClickListener { moreLikeThis() } }
        if (mode == Mode.MOVIE) {
            list += icon(R.drawable.ic_mq_download, "Download").apply { visibility = View.GONE; setOnClickListener { enterDownload() }; downloadButton = this }
            list += icon(R.drawable.ic_mq_close, "Cancel download").apply { visibility = View.GONE; setOnClickListener { askCancel() }; cancelButton = this }
            list += icon(Icons.REPLACE, "Replace your copy").apply { visibility = View.GONE; setOnClickListener { askRedownload() }; replaceButton = this }
        }
        // an episode: no Sonarr yet, so Download is there, dimmed, with SOON; OK does nothing (Bikram, 2026-11-27)
        if (mode == Mode.EPISODE) list += icon(R.drawable.ic_mq_download, "Download").apply { alpha = 0.45f; soon = true }
        list.forEachIndexed { i, b ->
            icons.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(Ui.TITLE_ICON)).apply { if (i > 0) marginStart = dp(8) })
        }
        updateListButton()
        paintThumbs()
        paintWatched()
    }

    /**
     * A collection's buttons, on the chosen film (mock A2): Resume or Play, ↺ from the start (icon only,
     * only when part-watched), + My List, Download, Trailer, ⓘ the movie page. Hold OK opens the quick menu.
     */
    private fun filmIcons(list: MutableList<IconPill>) {
        playButton = icon(Icons.PLAY, "Play").apply { setOnClickListener { playFilm(fromStart = false) } }
        list += playButton
        list += icon(Icons.RESTART, "").apply { visibility = View.GONE; setOnClickListener { playFilm(fromStart = true) }; restartButton = this }
        list += icon(Icons.MY_LIST, "My List").apply { setOnClickListener { toggleList() }; listButton = this }
        list += icon(R.drawable.ic_mq_download, "Download").apply { visibility = View.GONE; setOnClickListener { enterDownload() }; downloadButton = this }
        list += icon(R.drawable.ic_mq_close, "Cancel download").apply { visibility = View.GONE; setOnClickListener { askCancel() }; cancelButton = this }
        // no Replace your copy here: its ↺ looked the same as From the start (mock A2 has no such button)
        list += icon(R.drawable.ic_mq_trailer, "Trailer").apply {
            visibility = View.GONE
            setOnClickListener { trailerYt?.let { Play.trailer(this@TitleActivity, it, target.name) } }
            trailerButton = this
        }
        list += icon(R.drawable.ic_mq_info, "Movie page").apply { setOnClickListener { Session.open(this@TitleActivity, target) } }
        list.forEachIndexed { i, b ->
            b.setOnLongClickListener { v -> holdMenu(v); true }
            icons.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(FILM_ICON)).apply { if (i > 0) marginStart = dp(6) })
        }
        updateListButton()
    }

    /** Hold OK on a film, as before: its page, play from where you are or from the start, Mark as watched */
    private fun holdMenu(v: View) {
        val film = films.firstOrNull { it.id == target.id } ?: return
        val started = progressMs(film.id)
        val entries = mutableListOf(QuickMenu.Entry(R.drawable.ic_mq_trailer, "Movie page") { Session.open(this, film.item()) })
        if (started > 30_000) entries += QuickMenu.Entry(Icons.RESUME, "Play from ${clock(started)}") { playFilm(fromStart = false) }
        entries += QuickMenu.Entry(Icons.RESTART, "Play from the start") { playFilm(fromStart = true) }
        if (!Collections.watched(film.id)) entries += QuickMenu.Entry(Icons.watched(false), "Mark as watched") { markFilmWatched(film) }
        QuickMenu.menu(this, v, entries)
    }

    /** Resume (or ↺ from the start) on the chosen film: its sources may still be coming, then it plays when they are in */
    private fun playFilm(fromStart: Boolean) {
        startOver = fromStart
        val p = if (pendingLoad) null else pick()
        if (p != null) { play(p); return }
        autoplay = true
        rowFocus?.cancel()
        loadSources()
    }

    /** ◀ ▶ along the chosen film's buttons, ▲ ▼ to the film before or after (mock A2); past the ends, the zone's exits */
    private fun cardStep(f: View, dir: Int): Boolean? {
        if (!inside(icons, f)) return null
        return when (dir) {
            View.FOCUS_UP -> moveFilm(-1)
            View.FOCUS_DOWN -> moveFilm(1)
            else -> {
                val shown = (0 until icons.childCount).map { icons.getChildAt(it) }.filter { it.isShown && it.isFocusable }
                val i = shown.indexOf(f)
                if (i < 0) return null
                val next = shown.getOrNull(if (dir == View.FOCUS_LEFT) i - 1 else i + 1) ?: return false
                next.requestFocus()
                true
            }
        }
    }

    /** The film before or after becomes the chosen one: the remote lands on its Resume/Play, its sources follow after a pause */
    private fun moveFilm(by: Int): Boolean = traced("mq.moveFilm") { stepFilm(by) }

    private fun stepFilm(by: Int): Boolean {
        val i = films.indexOfFirst { it.id == target.id }
        val f = films.getOrNull(i + by) ?: return false
        selectFilm(f, load = false)
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) android.util.Log.i("MarqueeHold", "film ${i + by + 1} of ${films.size}")
        prefetchAfter(f)
        playButton.requestFocus()
        rowFocus?.cancel()
        rowFocus = lifecycleScope.launch { kotlinx.coroutines.delay(350); if (target.id == f.id && pendingLoad) loadSources() }
        return true
    }

    /** The sources panel: "Sources" and its note on one baseline, the filter summary at the right, then the cards */
    private fun sourcesPanel(): LinearLayout {
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(Ui.PANEL, 10, this@TitleActivity)
            setPadding(dp(12), dp(12), dp(12), dp(4))
            clipChildren = false
            clipToPadding = false
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        val words = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = true }
        heading = label("Sources", 18f, bold = true)
        words.addView(heading)
        headNote = label("", 11f, Ui.MUTED)
        words.addView(headNote, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        head.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        summary = pill(listOf("All", "Any quality"), arrow = false, sizeSp = 10f, quiet = true).apply { setOnClickListener { openSheet(sheet) } }
        head.addView(summary)
        // the summary pill's middle lines up with the note's (the count, what the indexers are doing), not the big heading's
        head.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val noteMid = words.top + headNote.top + headNote.height / 2f
            val dy = noteMid - (summary.top + summary.height / 2f)
            if (kotlin.math.abs(summary.translationY - dy) > 0.5f) summary.translationY = dy
        }
        p.addView(head)
        p.addView(sourcesViewport(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        return p
    }

    /** 420 dp at the right; beside an open sheet, 400 dp with its right edge 10 dp off the sheet */
    private fun panelPlace(beside: Boolean) = FrameLayout.LayoutParams(dp(when { mode == Mode.COLLECTION -> Ui.COLL_PANEL_W; beside -> Ui.PANEL_W_BESIDE; mode == Mode.MOVIE -> Ui.PANEL_W_MOVIE; else -> Ui.PANEL_W }), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END).apply {
        topMargin = dp(Ui.PANEL_MARGIN); bottomMargin = dp(Ui.PANEL_MARGIN)
        marginEnd = dp(if (beside) Ui.SHEET_W + 10 else Ui.PANEL_MARGIN)
    }

    /** The cards in their own box: they stay inside it and fade out at its edges */
    private fun sourcesViewport(): View {
        val list = scrollList(this).apply {
            layoutManager = KeylineLayout(context)
            adapter = this@TitleActivity.adapter
            sourcesList = this
            // Android's stock list animation, so a card that a late add-on moves slides to its place (Bikram,
            // 2026-11-29); no change cross-fade, so a card whose text changes repaints in place
            itemAnimator = object : androidx.recyclerview.widget.DefaultItemAnimator() {
                override fun onMoveFinished(item: RecyclerView.ViewHolder) {
                    if (BuildConfig.DEBUG) android.util.Log.i("MarqueeOrder", "anim move ${this@TitleActivity.adapter.items.getOrNull(item.bindingAdapterPosition)?.key}")
                }
            }.apply { supportsChangeAnimations = false }
            setPadding(0, dp(2), 0, dp(12))
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
        }
        val viewport = FrameLayout(this)
        viewport.addView(list, match())
        // Download: the indexers can take a minute; say so in the middle of the empty list
        waitBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(android.widget.ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.PEACH)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(label("Searching your indexers…", 15f, Ui.TEXT).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(4)) })
            addView(label("Each one is asked live, so this can take a minute", 12f, Ui.MUTED).apply { gravity = Gravity.CENTER })
        }
        viewport.addView(waitBox, match())
        // ...and once torrents are listed, a thin moving bar along the top while the indexers are still out
        waitBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.PEACH)
            visibility = View.GONE
        }
        viewport.addView(waitBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(4), Gravity.TOP))
        return viewport
    }

    /** The focused card or row sits one down from the top (the one above it in view), moved there at once */
    private class KeylineLayout(ctx: android.content.Context) : LinearLayoutManager(ctx) {
        override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: android.graphics.Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean {
            val pos = getPosition(child)
            val above = if (pos > 0) child.height + ((child.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0) else 0
            val dy = child.top - (parent.paddingTop + above)
            if (dy == 0) return false
            parent.scrollBy(0, dy)
            return true
        }
    }

    /** A collection's films: the page centres the chosen card itself ([centre]), so the list never scrolls on its own to a focused button */
    private class CentreLayout(ctx: android.content.Context) : LinearLayoutManager(ctx) {
        companion object {
            var passes = 0; var watchFrom = 0L
            private val WHY = setOf("consumePendingUpdateOperations", "scrollStep", "onMeasure", "performTraversals", "doFrame", "dispatchLayout", "onLayout", "requestChildFocus", "onFocusChanged")
        }
        override fun onLayoutChildren(recycler: RecyclerView.Recycler?, state: RecyclerView.State?) {
            passes++
            if (watchFrom > 0) {
                // which path asked for it: a frame's layout, or pending adapter changes picked up by a scroll step
                val via = Throwable().stackTrace.map { it.methodName }.filter { it in WHY }.distinct().joinToString(">")
                // the views that asked for this layout: flagged, with no flagged child (the request starts there)
                val asked = ArrayList<String>()
                fun walk(v: View) {
                    // a hidden view keeps its flag until it shows again, so it never asked for this one
                    if (!v.isLayoutRequested || v.visibility == View.GONE) return
                    val kids = (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).map { g.getChildAt(it) }.filter { it.isLayoutRequested && it.visibility != View.GONE } }.orEmpty()
                    if (kids.isEmpty()) asked.add(v.javaClass.simpleName + ((v as? TextView)?.text?.let { " '" + it.take(24) + "'" } ?: "")) else kids.forEach { walk(it) }
                }
                for (i in 0 until childCount) getChildAt(i)?.let { walk(it) }
                android.util.Log.i("Marquee", "fold: list layout at +${android.os.SystemClock.uptimeMillis() - watchFrom} ms via $via; asked by ${asked.joinToString().ifEmpty { "the list or a parent" }}")
            }
            super.onLayoutChildren(recycler, state)
        }
        override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: android.graphics.Rect, immediate: Boolean, focusedChildVisible: Boolean) = true
    }

    private fun inside(parent: View, v: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === parent) return true; p = p.parent as? View }
        return false
    }

    // ================================================================ the filter sheet

    private fun buildSheet() {
        sheet.clear()
        sheet.title(if (downloading) "Filter releases" else "Filter sources")
        // From first, then the cut and the source (they shape the rest), then resolution, picture, sound;
        // Download adds how the release arrives after From
        val froms = fromOptions()
        chips("From", froms)
        if (downloading) chips("Type", KINDS)
        chips("Edition", EDITIONS)
        chips("Source", ORIGINS)
        chips("Resolution", RES)
        chips("Picture", PIC)
        chips("Sound", SND)
    }

    /** One group of tick chips; OK ticks one or unticks it, any number per group */
    private fun chips(group: String, options: List<String>) =
        // a ticked chip always shows, so it can be unticked, even when no source here has it (Bikram, 2026-11-30)
        sheet.multi(group, options + (pickedIn(group) - options.toSet()), { pickedIn(group) }) { now ->
            // the filter had given way (nothing ticked): the other groups stay as shown here, for this page
            if (givenWay) { groups().forEach { picked[it] = mutableSetOf(); TitleFilters.set(filterKey(), it, emptySet()) }; givenWay = false }
            picked[group] = now.toMutableSet()
            TitleFilters.set(filterKey(), group, now)
            refilter()
        }

    /** What's ticked in a group: as set for this title, else where Settings > Sources starts it (none while it gives way) */
    private fun pickedIn(group: String): Set<String> = if (givenWay) emptySet() else picked.getOrPut(group) {
        (TitleFilters.get(filterKey(), group) ?: when (group) {
            "Resolution" -> when (Prefs.defaultRes) { "4K" -> setOf("4K"); "1080p" -> setOf("1080p"); else -> emptySet() }
            "Picture" -> if ("DV" in Prefs.defaultMust) setOf("Dolby Vision") else emptySet()
            "Sound" -> if ("Atmos" in Prefs.defaultMust) setOf("Atmos") else emptySet()
            else -> emptySet()
        }).toMutableSet()
    }

    /** Whose filter this is: the show (every episode shares it) or the film; in a collection, the chosen film */
    private fun filterKey(): String = if (mode == Mode.COLLECTION) videoId else item.id

    /** A filter chip picked: the list starts again at its best (its top), not where the last list was scrolled */
    private fun refilter() {
        filtersTouched = true
        forgetSources()
        render()
        sourcesList.scrollToPosition(0)
    }

    /**
     * The providers of the sources listed (Bikram, 2026-11-30: the provider is what matters, not the add-on), in a
     * fixed order: your own server, Real-Debrid, TorBox, Easynews, Usenet, then any other. In Download: where the releases come from.
     */
    private fun fromOptions(): List<String> {
        if (downloading) return releaseCounts.keys.toList()
        val have = sources.map { it.provider }.toSet()
        return Source.PROVIDERS.filter { it in have } + (have - Source.PROVIDERS.toSet()).sorted()
    }


    /** The sheet open: the panel moves beside it and turns almost solid; the left column dims */
    override fun onSheet(open: Boolean) {
        panel.layoutParams = panelPlace(beside = open)
        panel.background = round(if (open) Ui.SHEET_PANEL else Ui.PANEL, 10, this)
        left.alpha = if (open) 0.45f else 1f
        if (open) buildSheet()
        paintHeading()
    }

    private fun optionsOf(group: String): List<String> = when (group) {
        "From" -> fromOptions(); "Type" -> KINDS; "Edition" -> EDITIONS; "Source" -> ORIGINS
        "Resolution" -> RES; "Picture" -> PIC; else -> SND
    }

    /** Groups shown in this screen's sheet */
    private fun groups() = listOf("From") + (if (downloading) listOf("Type") else emptyList()) + listOf("Edition", "Source", "Resolution", "Picture", "Sound")

    private fun on() = groups().any { pickedIn(it).isNotEmpty() }

    private fun matches(s: Source): Boolean {
        // a group with nothing ticked lets everything through; with ticks, only sources on a ticked chip
        fun ok(group: String, chip: String?) = pickedIn(group).let { it.isEmpty() || chip in it }
        val from = if (!downloading) s.provider else if (s.local) YOUR_COPY else short(s.addon.name)
        return ok("From", from) &&
            (!downloading || ok("Type", if (Radarr.kind(s) == Radarr.Kind.USENET) "Usenet" else "Torrent")) &&
            ok("Edition", editionChip(s)) && ok("Source", originChip(s)) && ok("Resolution", resChip(s)) &&
            ok("Picture", picChip(s)) && ok("Sound", soundChip(s))
    }

    // ================================================================ the keys

    /**
     * The page's zones, declared once: ▶ from anywhere on the left lands where the remote last was on
     * the right (the filter pill or a source), ◀ from the panel where it last was on the left; ◀ from the
     * left column opens the menu; ▶ at the panel's edge opens the filters. In Download, ◀ leaves it.
     */
    private fun declareZones() {
        val toRight = Exit.To { rightZone() }
        val toLeftSide = Exit.Do { if (downloading) leaveDownload() else toLeft() }
        val filters = { sheet }
        iconsZone = if (mode == Mode.COLLECTION) zone("film", rowsList) {
            // the chosen film's buttons: ◀ past the first opens the menu, ▶ past the last goes to the sources
            right = toRight
            entry = { playButton.takeIf { it.isShown } ?: Zone.firstFocusable(icons) }
            step = { f, dir, _ -> cardStep(f, dir) }
        } else zone("icons", icons) {
            right = toRight
            entry = { playButton.takeIf { it.isShown } ?: Zone.firstFocusable(icons) }
        }
        filterZone = zone("filter", summary) { left = Exit.Do { toLeft() }; right = Exit.ToSheet; sheet = filters }
        sourcesZone = zone("sources", sourcesList) {
            left = toLeftSide; right = Exit.ToSheet; sheet = filters
            entry = { sourcesList.findViewHolderForAdapterPosition(0)?.itemView ?: sourcesList.getChildAt(0) }
        }
        stack(filterZone, sourcesZone)
        val leftZones = mutableListOf(iconsZone)
        // the strip lands on the season you're in (Bikram, 2026-11-30: ▲ went back to Season 1)
        if (mode == Mode.SHOW) pillsZone = zone("pills", pills.view) { right = toRight; entry = { pills.chosenView() } }.also { leftZones += it }
        if (mode == Mode.SHOW) listZone = zone("list", rowsList) {
            right = toRight
            entry = { rowView(rows.items.indexOfFirst { it.next }.coerceAtLeast(0)) ?: rowsList.getChildAt(0) }
        }.also { leftZones += it }
        if (mode == Mode.COLLECTION) {
            // the collection's buttons on the page line sit above the films: ▲ from the first film, ▼ back
            val z = zone("collection", collIcons) { right = toRight }
            collZone = z
            z.down = Exit.To { iconsZone }
            iconsZone.up = Exit.To { z }
            leftZones += z
        }
        if (leftZones.size > 1 && mode != Mode.COLLECTION) stack(*leftZones.toTypedArray()) else if (mode != Mode.COLLECTION) iconsZone.down = toRight
        // ▼ from the season chips is Android's own pick, the row nearest below the chip, not the list's remembered spot
        // (a held ▼ still stops at the chips, as at every zone's edge)
        listZone?.let { lz ->
            val upNext = lz.entry
            lz.entry = { currentFocus?.takeIf { pills.contains(it) }?.focusSearch(View.FOCUS_DOWN)?.takeIf { lz.contains(it) } ?: upNext() }
            pillsZone?.down = Exit.To { lz.apply { last = null; lastPos = androidx.recyclerview.widget.RecyclerView.NO_POSITION } }
        }
        val start = if (asOverlay) filterZone else listZone ?: iconsZone
        zones(start, *leftZones.toTypedArray(), filterZone, sourcesZone)
    }

    /** Where ▶ lands on the panel: where the remote last was there, else the first source, else the filter pill */
    private fun rightZone(): Zone {
        val hasSources = adapter.itemCount > 0
        return lastOf(filterZone, sourcesZone)?.takeIf { it !== sourcesZone || hasSources } ?: if (hasSources) sourcesZone else filterZone
    }

    /** The sources were replaced (another episode, Download): coming back starts at the first */
    private fun forgetSources() { if (::sourcesZone.isInitialized) forget(sourcesZone) }

    /** The name in the header: a collection drops its " Collection" (mock: MISSION: IMPOSSIBLE) */
    private fun shownName() = if (mode == Mode.COLLECTION) item.name.replace(Regex("""\s+collection$""", RegexOption.IGNORE_CASE), "") else item.name

    private fun toRight() { focus(rightZone()) }

    private fun toLeft() {
        val z = lastOf(iconsZone, *listOfNotNull(pillsZone, listZone, collZone).toTypedArray()) ?: listZone ?: iconsZone
        if (!focus(z)) focus(iconsZone)
    }

    private fun rowView(pos: Int): View? = if (::rowsList.isInitialized) rowsList.findViewHolderForAdapterPosition(pos)?.itemView else null

    private fun itemAt(list: RecyclerView, pos: Int) {
        val n = list.adapter?.itemCount ?: 0
        if (pos !in 0 until n) return
        list.findViewHolderForAdapterPosition(pos)?.itemView?.let { if (it.requestFocus()) return }
        list.scrollToPosition(pos)
        list.post { list.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    override fun back() {
        if (downloading && !sheetOpen && !menu.isOpen) { leaveDownload(); return }
        super.back()
    }

    // ================================================================ filling in

    private fun loadLogo(id: String) {
        val tt = id.substringBefore(':')
        if (!tt.startsWith("tt")) return
        logo.load("https://images.metahub.space/logo/medium/$tt/img") {
            listener(onSuccess = { _, _ -> logo.visibility = View.VISIBLE; name.visibility = View.INVISIBLE })
        }
    }

    private fun fill(m: JSONObject) {
        showMeta = m
        val posterUrl = m.optString("poster").ifEmpty { item.poster }
        item = item.copy(name = m.optString("name").ifEmpty { item.name }, poster = posterUrl,
            background = m.optString("background").ifEmpty { item.background }, description = m.optString("description").ifEmpty { item.description })
        if (mode != Mode.COLLECTION) target = item
        name.text = shownName()
        name.scrollOnce(true)
        if (mode == Mode.MOVIE) { if (item.background.isNotEmpty()) poster.load(item.background) }
        else posterUrl.takeIf { it.startsWith("http") }?.let { poster.load(it) }
        if (item.background.isNotEmpty()) backdrop.load(item.background)
        m.optString("logo").takeIf { it.startsWith("http") }?.let { url ->
            logo.load(url) { listener(onSuccess = { _, _ -> logo.visibility = View.VISIBLE; name.visibility = View.INVISIBLE }) }
        }
        runtimeMinutes(m.optString("runtime")).let { if (it in 1..600 && it != adapter.runtimeMin) { val before = adapter.cards(); adapter.runtimeMin = it; adapter.show(before); if (sources.isNotEmpty()) render() } }
        trailerYt = Session.trailerId(m)
        trailerButton?.visibility = if (trailerYt != null) View.VISIBLE else View.GONE
        when (mode) {
            Mode.MOVIE -> {
                plot.text = item.description
                facts.text = factLines(listOf("Starring" to names(m, "cast", 3)), listOf("Director" to names(m, "director", 2), "Awards" to awards(m)))
                paintMeta()
                Omdb.fetch(item.id) { if (!isDestroyed) paintMeta() }
            }
            Mode.EPISODE -> {
                val ep = m.optJSONArray("videos").objects().firstOrNull { it.optString("id") == videoId }
                episodeLabel = labelFor(videoId)
                val (s, e) = seasonEpisode(videoId)
                kicker.text = "SEASON $s  ·  EPISODE $e"
                epTitle.text = ep?.optString("name", ep.optString("title")).orEmpty().ifEmpty { "Episode $e" }
                plot.text = ep?.optString("overview").orEmpty().ifEmpty { ep?.optString("description").orEmpty() }.ifEmpty { item.description }
                facts.text = if (ep == null) "" else factLines(listOf("Starring" to names(ep, "cast", 3)), listOf("Directed by" to names(ep, "director", 2), "Written by" to names(ep, "writer", 2)))
                ep?.optString("thumbnail")?.takeIf { it.startsWith("http") }?.let { backdrop.load(it) }
                paintMeta(ep)
            }
            Mode.SHOW -> {
                sdesc.text = item.description
                paintMeta()
                Omdb.fetch(item.id) { if (!isDestroyed) paintMeta() }
                loadEpisodes(m)
            }
            Mode.COLLECTION -> {}
        }
    }

    /** The meta line, as the mock-up writes it for each page */
    private fun paintMeta(ep: JSONObject? = null) {
        val m = showMeta ?: return
        val year = m.optString("releaseInfo", m.optString("year")).takeIf { it != "null" }.orEmpty()
        val cert = m.optString("certification").takeIf { it != "null" }.orEmpty()
        val imdb = m.optString("imdbRating")
        when (mode) {
            Mode.MOVIE -> {
                // a longer cut only when a source is tagged Extended and says how long it runs; never guessed
                val base = runtimeMinutes(m.optString("runtime"))
                val ext = sources.filter { it.edition == "EXTENDED" && it.minutes > base + 2 }.maxOfOrNull { it.minutes } ?: 0
                meta.set(MetaLine.of(year, runtimeText(base), cert, imdb, item) + listOf(if (ext > 0) "EXT ${runtimeText(ext)}" else ""))
            }
            Mode.SHOW -> {
                val n = m.optJSONArray("videos").objects().map { it.optInt("season") }.filter { it > 0 }.distinct().size
                meta.set(MetaLine.of(year, if (n > 0) "$n season${if (n == 1) "" else "s"}" else "", cert, imdb, item))
            }
            Mode.EPISODE -> {
                val mins = episodeMinutes(ep)
                val left = minutesLeft(videoId)
                meta.set(listOf(runtimeText(mins), if (left > 0) "${runtimeText(left)} left" else "",
                    ep?.optString("imdbRating")?.takeIf { it.isNotEmpty() && it != "null" && Prefs.showImdb }?.let { "IMDb $it" }.orEmpty()), lead = false)
            }
            Mode.COLLECTION -> {}
        }
    }

    /** "Starring Timothée Chalamet, Zendaya" / "Director Denis Villeneuve · Awards Won 2 Oscars": names bold, the rest muted */
    private fun factLines(vararg lines: List<Pair<String, String>>): CharSequence = SpannableStringBuilder().apply {
        for (line in lines) {
            val parts = line.filter { it.second.isNotEmpty() }
            if (parts.isEmpty()) continue
            if (length > 0) append("\n")
            parts.forEachIndexed { i, (k, v) ->
                if (i > 0) append("  ·  ")
                val a = length
                append(k)
                setSpan(ForegroundColorSpan(Ui.TEXT), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(android.graphics.Typeface.BOLD), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(" ").append(v)
            }
        }
    }

    private fun names(o: JSONObject, key: String, n: Int) = o.optJSONArray(key).strings().take(n).joinToString(", ")
    private fun awards(m: JSONObject) = m.optString("awards").takeIf { it.isNotEmpty() && it != "null" && it != "N/A" }.orEmpty()

    // ================================================================ the list: a show's episodes

    private fun loadEpisodes(m: JSONObject) {
        val all = m.optJSONArray("videos").objects()
        // Specials (season 0) go last
        episodes = all.sortedWith(compareBy<JSONObject>({ if (it.optInt("season") == 0) Int.MAX_VALUE else it.optInt("season") }, { it.optInt("episode") }))
        if (episodes.isEmpty()) return
        seasons = episodes.map { it.optInt("season") }.distinct()
        val current = upNextEpisode()
        val start = episodes.firstOrNull { it.optString("id") == videoId } ?: current ?: episodes.first()
        season = start.optInt("season")
        trailers = emptyList()
        paintPills()
        showSeason(season)
        loadSeasonTrailers()
        if (videoId != start.optString("id")) select(start.optString("id"))
        // the remote starts on the episode you'd play next, unless it has already moved
        val untouched = { currentFocus == null || inside(icons, currentFocus!!) }
        if (untouched()) rowsList.post { if (untouched()) itemAt(rowsList, rows.items.indexOfFirst { it.id == videoId }.coerceAtLeast(0)) }
    }

    /** The episode you're on (the newest of the library's and the per-episode spots), else the first one */
    private fun upNextEpisode(): JSONObject? {
        val state = Play.library[item.id]?.optJSONObject("state")
        val lib = state?.optString("video_id")?.takeIf { it.isNotEmpty() && it != "null" }
        val libAt = try { java.time.Instant.parse(state?.optString("lastWatched")).toEpochMilli() } catch (_: Exception) { 0L }
        val spot = WatchState.latestEpisode(item.id)
        val last = if (spot != null && spot.second > libAt) spot.first else lib
        var at = episodes.indexOfFirst { it.optString("id") == last }
        if (at < 0) return episodes.firstOrNull { it.optInt("season") > 0 }
        // watched and not part-way again: you're on the first one after it not marked watched too (it stopped one
        // past, so marking that one watched left it up next and its tick never showed; Bikram, 2026-11-30)
        while (episodes[at].optString("id").let { WatchState.watched(it) && progressMs(it) <= 0 } &&
            episodes.getOrNull(at + 1)?.optInt("season")?.let { it > 0 } == true) at++
        return episodes[at]
    }

    private fun paintPills() {
        pills.set(seasons.map { if (it == 0) "Specials" else if (it == TRAILERS) "Trailers" else "Season $it" },
            seasons.map { if (it == 0) "Specials" else if (it == TRAILERS) "Trailers" else "S$it" }, seasons.indexOf(season))
    }

    /** Every season's trailers, fetched off the main thread: the "Trailers" chip joins the strip once any season has one */
    private fun loadSeasonTrailers() {
        val mine = seasons
        val imdb = item.id.substringBefore(':')
        lifecycleScope.launch {
            val found = mine.filter { it > 0 }.map { n -> async { n to (try { Tmdb.seasonTrailers(imdb, n) } catch (_: Exception) { emptyList() }) } }
                .awaitAll().filter { it.second.isNotEmpty() }
            if (found.isEmpty() || seasons !== mine) return@launch
            trailers = found
            seasons = mine + TRAILERS
            val had = pills.view.hasFocus()
            paintPills()
            if (had) pills.chosenView()?.requestFocus()
        }
    }

    private fun showSeason(s: Int) {
        season = s
        pills.choose(seasons.indexOf(s))
        if (s == TRAILERS) {
            // every season's trailers in season order, the same rows as an episode's (Bikram, 2026-12-02)
            rows.set(trailers.flatMap { (n, ids) ->
                ids.mapIndexed { i, yt -> TitleRow("trailer:$n:$yt", "Season $n · Trailer ${i + 1}", "YouTube", "https://img.youtube.com/vi/$yt/mqdefault.jpg", poster = false, trailer = yt) }
            })
            return
        }
        val next = upNextEpisode()?.optString("id")
        val list = episodes.filter { it.optInt("season") == s }.map { ep ->
            val id = ep.optString("id")
            val n = ep.optInt("episode")
            // watched: what Trakt or this TV marked, nothing guessed, so a mark can be undone (Bikram, 2026-11-30)
            val done = WatchState.watched(id)
            val mins = episodeMinutes(ep)
            val left = minutesLeft(id)
            val day = ep.optString("released").take(10)
            // the air date, when the add-on has one (Bikram, 2026-11-28)
            val aired = try { java.time.LocalDate.parse(day) } catch (_: Exception) { null }
            val shown = aired?.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy")).orEmpty()
            val sub = when {
                aired != null && aired.isAfter(java.time.LocalDate.now()) -> "Coming $shown"
                else -> listOf(shown, runtimeText(mins), if (left > 0) "${runtimeText(left)} left" else "").filter { it.isNotEmpty() }.joinToString("  ·  ")
            }
            TitleRow(id, "E$n  ·  ${ep.optString("name", ep.optString("title")).ifEmpty { "Episode $n" }}", sub,
                ep.optString("thumbnail"), poster = false, progress = progressOf(id), done = done && id != next, next = id == next, json = ep,
                desc = listOf("overview", "description").map { ep.optString(it).trim() }.firstOrNull { it.isNotEmpty() && it != "null" }.orEmpty())
        }
        rows.set(list)
        val at = list.indexOfFirst { it.id == videoId }
        if (at > 0) rowsList.scrollToPosition(at)
        // from TMDB in one call for the season (through the server, which caches it): each episode's score, and the
        // plot where the add-on has none (Cinemeta has none for Seinfeld)
        lifecycleScope.launch {
            val tm = try { Tmdb.season(item.id.substringBefore(':'), s) } catch (_: Exception) { emptyMap() }
            if (season != s || tm.isEmpty()) return@launch
            val mine = episodes.filter { it.optInt("season") == s }
            val bare = mine.filter { listOf("overview", "description").none { k -> ep(it, k) } }
            val texts = bare.mapNotNull { e -> tm[e.optInt("episode")]?.overview?.takeIf { it.isNotEmpty() }?.let { t -> e.put("overview", t); e.optString("id") to t } }.toMap()
            if (texts.isNotEmpty()) rows.describe(texts)
            rows.score(mine.mapNotNull { e -> tm[e.optInt("episode")]?.score?.takeIf { it.isNotEmpty() }?.let { e.optString("id") to it } }.toMap())
        }
    }

    private fun ep(e: JSONObject, k: String) = e.optString(k).trim().let { it.isNotEmpty() && it != "null" }

    // ================================================================ the list: a collection's films

    private suspend fun loadFilms() {
        try { Play.library = Api.library().associateBy { it.optString("_id") }.toMutableMap() } catch (_: Exception) {}
        films = Collections.films(item.id)
        if (films.isEmpty()) { headNote.text = "Couldn't load this collection's films"; return }
        val next = Collections.standing(films).next ?: films.last()
        selectFilm(next)
        paintFilmsNow()
        if (BuildConfig.DEBUG) android.util.Log.i("Marquee", "films shown at ${android.os.SystemClock.uptimeMillis()}")
        // the film you'd watch next is chosen, in the middle, with the remote on its Resume/Play
        val untouched = { currentFocus.let { it == null || !inside(panel, it) } }
        jumpTo(films.indexOf(next).coerceAtLeast(0))
        prefetchAfter(next)
        rowsList.post { if (untouched()) { if (!playButton.requestFocus()) rowsList.post { if (untouched()) playButton.requestFocus() } } }
        // the ring follows focus changes, and the remote may already sit on Play with no change to report: paint it once
        rowsList.postDelayed({ currentFocus?.let { filmRows.ring(inside(rowsList, it), rowsList) } }, 300)
        // each film's details (plot, cast, IMDb, running time, trailer) and its RT score (the server's OMDb),
        // painted as each comes in: until then its card shows skeletons, and the remote never waits on them
        val slow = debugProp("slow").toLongOrNull() ?: 0L // debug builds: hold the details back N seconds (the skeleton check)
        films.map { f -> lifecycleScope.async {
            if (slow > 0) kotlinx.coroutines.delay(slow * 1000)
            val m = Session.meta("movie", f.id)
            filmAsked.add(f.id)
            if (m != null) {
                filmMeta[f.id] = m
                runtimeMinutes(m.optString("runtime")).let { if (it > 0) filmMinutes[f.id] = it }
            }
            if (!isDestroyed) traced("mq.detailsIn") { paintFilms() }
        } }.awaitAll()
        for (f in films) Omdb.fetch(f.id) { if (!isDestroyed) traced("mq.ratingsIn") { paintFilms() } }
        adapter.runtimeMin = filmMinutes[target.id] ?: 0
        paintTrailer()
        paintFilms()
    }

    private var filmsPending = false

    /** Repaints the films once on the next frame, however many details, ratings and sources came in meanwhile */
    /** One add-on's sources for [id]: fetched on the IO threads, parsed on the others, never on the main thread */
    private suspend fun askAddon(a: Addon, type: String, id: String): List<Source> =
        Api.read(a.streamUrl(type, id)) { j -> j.optJSONArray("streams").objects().map { s -> Source(a, s) } }

    /** Add-on answers asked for ahead of time (the films after the chosen one), by the same key as [SourceCache] */
    private val ahead = HashMap<String, Deferred<List<Source>?>>()

    /**
     * The next two films' sources are asked for in the background (Bikram, 2026-11-29), so a Down finds them
     * waiting. Nothing is painted: the answers wait in [ahead] for the page to ask.
     */
    private fun prefetchAfter(f: Collections.Film) {
        val i = films.indexOf(f)
        for (n in films.drop(i + 1).take(2)) {
            val t = n.item()
            for (a in Session.addons.filter { it.supports("stream", t.type, n.id) && Prefs.streamsOn(it.id) }) {
                val key = "${a.id}|${t.type}|${n.id}"
                if (SourceCache.get(key) != null || key in ahead) continue
                ahead[key] = lifecycleScope.async { withTimeoutOrNull(30_000) { try { askAddon(a, t.type, n.id) } catch (_: Exception) { null } } }
            }
        }
    }

    private fun paintFilms() {
        if (filmsPending) return
        filmsPending = true
        rowsList.postOnAnimation { filmsPending = false; if (!isDestroyed) paintFilmsNow() }
    }

    private fun paintFilmsNow() = traced("mq.paintFilms") {
        paintHeadMeta()
        filmRows.set(films.map { f ->
            val m = filmMeta[f.id]
            fun text(k: String) = m?.optString(k)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
            val o = Omdb.known(f.id)
            FilmRow(f.id, f.title, f.year, "https://images.metahub.space/poster/medium/${f.id}/img",
                imdb = text("imdbRating").ifEmpty { f.rating }.takeIf { it != "null" }.orEmpty().ifEmpty { o?.imdb.orEmpty() }.takeIf { Prefs.showImdb }.orEmpty(),
                rt = o?.rt?.takeIf { it.isNotEmpty() && Prefs.showRt }?.let { "🍅 $it" }.orEmpty(),
                mc = o?.mc?.takeIf { it.isNotEmpty() && Prefs.showMc }?.let { "Metacritic $it" }.orEmpty(),
                runtime = runtimeText(filmMinutes[f.id] ?: 0), ext = filmExt[f.id],
                starring = m?.let { names(it, "cast", 3) }.orEmpty(), desc = text("description"),
                progress = progressOf(f.id), watched = watchedText(f.id), done = Collections.watched(f.id), lib = filmLib[f.id].orEmpty(),
                loading = f.id !in filmAsked)
        })
    }

    /** The chosen film's trailer, from its details */
    private fun paintTrailer() {
        trailerYt = Session.trailerId(filmMeta[target.id])
        trailerButton?.visibility = if (trailerYt != null) View.VISIBLE else View.GONE
    }

    /**
     * The chosen film's library line (mock A2), and its tag on the other rows: downloading (the server's
     * queue, as Download follows it) or in the library (a source from it). No line when there is no copy.
     */
    private fun paintLib() {
        if (mode != Mode.COLLECTION || !::libBox.isInitialized) return
        val local = sources.firstOrNull { it.local }
        val state = when {
            dlPct >= 0 || dlLine.isNotEmpty() -> {
                libIcon.setImageResource(R.drawable.ic_mq_download); libIcon.setColorFilter(Ui.WARN)
                libText.setTextColor(Ui.WARN)
                if (dlPct >= 0) {
                    libText.text = "Downloading to ${Emby.serverName}"
                    // the speed, time left and client, as the server measures them
                    libSub.text = dlLine.removePrefix("⬇ ").split(" · ").drop(1).joinToString(" · ")
                    libBar.progress = dlPct
                    libPct.text = "$dlPct%"
                } else { libText.text = dlLine; libSub.text = "" }
                libBar.visibility = if (dlPct >= 0) View.VISIBLE else View.GONE
                libPct.visibility = libBar.visibility
                libBox.visibility = View.VISIBLE
                if (sent || dlPct >= 0) "dl" else filmLib[target.id].orEmpty()
            }
            local != null -> {
                libIcon.setImageResource(R.drawable.ic_mq_check); libIcon.setColorFilter(Ui.GO)
                libText.setTextColor(Ui.GO)
                libText.text = "In ${Emby.serverName}"
                libSub.text = listOf(listOf(local.resLabel, local.pictureLabel.takeIf { it != "SDR" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" "), local.duration)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                libBar.visibility = View.GONE; libPct.visibility = View.GONE
                libBox.visibility = View.VISIBLE
                "lib"
            }
            else -> { libBox.visibility = View.GONE; if (asking > 0 || pendingLoad) filmLib[target.id].orEmpty() else "" }
        }
        if (state != filmLib[target.id].orEmpty()) {
            if (state.isEmpty()) filmLib.remove(target.id) else filmLib[target.id] = state
            paintFilms()
        }
    }

    /** "Plays 4K DV · TrueHD · Atmos · Extended · Real-Debrid · last used · ▶ to change": the source Resume and ↺ use, named by its provider */
    private fun paintPlays(best: Source?) {
        if (!::playsLine.isInitialized) return
        playsBolt.visibility = if (best != null && best.instant && !best.local) View.VISIBLE else View.GONE
        if (best == null) {
            playsLine.text = when { asking > 0 || pendingLoad -> "Finding sources…"; sources.isEmpty() -> "No sources"; else -> "" }
            return
        }
        val what = listOf(listOf(best.resLabel, best.pictureLabel.takeIf { it != "SDR" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" "),
            best.soundLabel, best.edition.lowercase().replaceFirstChar { it.uppercase() }).filter { it.isNotEmpty() }.joinToString(" · ")
        val from = best.provider
        val why = if (best.key == Prefs.text("last_source:$videoId")) "last used" else "best"
        playsLine.text = SpannableStringBuilder("Plays  ").apply {
            val a = length
            append(what)
            setSpan(ForegroundColorSpan(Ui.TEXT), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(android.graphics.Typeface.BOLD), a, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("  ·  $from  ·  $why")
            val b = length
            append("  ·  ▶ to change")
            setSpan(ForegroundColorSpan(Ui.PEACH), b, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** The chosen film's EXT tag: only when a source is tagged Extended, with its length only when that source measures it */
    private fun noteExtended() {
        if (mode != Mode.COLLECTION || downloading) return
        val ext = sources.filter { it.edition == "EXTENDED" }.takeIf { it.isNotEmpty() } ?: return
        val len = ext.firstOrNull { it.minutes > 0 }?.minutes?.let { runtimeText(it) }.orEmpty()
        val was = filmExt[target.id]
        if (was != null && (was.isNotEmpty() || len.isEmpty())) return
        filmExt[target.id] = len
        paintFilms()
    }

    private fun paintList() {
        if (mode == Mode.COLLECTION) meta.set(listOf("", ""))
    }

    // ================================================================ moving through the list

    /** ▲ ▼ through the rows: the sources follow the one the remote rests on */
    private fun rowFocused(r: TitleRow) {
        rowFocus?.cancel()
        if (r.trailer.isNotEmpty() || r.id == videoId) return
        rowFocus = lifecycleScope.launch { kotlinx.coroutines.delay(350); select(r.id) }
    }

    /** OK on a row plays it (resuming, on the source you used last); a trailer row plays the trailer */
    private fun rowPicked(r: TitleRow) {
        if (r.trailer.isNotEmpty()) { Play.trailer(this, r.trailer, "${item.name} · ${r.title}"); return }
        rowFocus?.cancel()
        if (r.id == videoId && asking == 0 && sources.isNotEmpty()) { pick()?.let { play(it) }; return }
        autoplay = true
        if (r.id != videoId) select(r.id) else loadSources()
    }

    /** Hold OK on a row: its own page first, then the ways to play it */
    private fun rowHeld(r: TitleRow, v: View) {
        if (r.trailer.isNotEmpty()) return
        val started = progressMs(r.id)
        val entries = mutableListOf(
            QuickMenu.Entry(R.drawable.ic_mq_trailer, if (mode == Mode.COLLECTION) "Movie page" else "Episode page") { openPage(r) })
        if (started > 30_000) entries += QuickMenu.Entry(Icons.RESUME, "Play from ${clock(started)}") { playRow(r, fromStart = false) }
        entries += QuickMenu.Entry(Icons.RESTART, "Play from the start") { playRow(r, fromStart = true) }
        if (!r.done) entries += QuickMenu.Entry(Icons.watched(false), "Mark as watched") { markWatched(r) }
        else if (mode == Mode.SHOW) entries += QuickMenu.Entry(Icons.watched(true), "Mark as unwatched") { markUnwatched(r) }
        QuickMenu.menu(this, v, entries)
    }

    private var startOver = false

    private fun playRow(r: TitleRow, fromStart: Boolean) {
        startOver = fromStart
        rowPicked(r)
    }

    private fun openPage(r: TitleRow) {
        if (mode == Mode.COLLECTION) { films.firstOrNull { it.id == r.id }?.let { Session.open(this, it.item()) }; return }
        startActivity(android.content.Intent(this, TitleActivity::class.java)
            .putExtra("id", item.id).putExtra("type", item.type).putExtra("name", item.name)
            .putExtra("poster", item.poster).putExtra("background", item.background)
            .putExtra("description", item.description).putExtra("videoId", r.id).putExtra("episodePage", true))
    }

    private fun markFilmWatched(f: Collections.Film) {
        val film = f.item()
        val entry = Api.libraryItem(Play.library[film.id], film)
        entry.optJSONObject("state")?.put("flaggedWatched", 1)?.put("timesWatched", 1)
        Play.library[film.id] = entry
        lifecycleScope.launch { try { Api.libraryPut(entry) } catch (_: Exception) {} }
        Trakt.watched(film, film.id)
        paintFilms()
    }

    private fun markWatched(r: TitleRow) {
        if (mode == Mode.COLLECTION) {
            films.firstOrNull { it.id == r.id }?.let { markFilmWatched(it) }
        } else {
            WatchState.markedWatched(r.id)
            Trakt.watched(item, r.id)
            // the library's one spot, when it is this episode, goes too: it kept the bar and kept
            // the episode as the one you're on, so it never showed as watched
            Play.library[item.id]?.takeIf { it.optJSONObject("state")?.optString("video_id") == r.id }?.let { e ->
                val entry = Api.libraryItem(e, item)
                entry.getJSONObject("state").put("timeOffset", 0)
                Play.library[item.id] = entry
                lifecycleScope.launch { try { Api.libraryPut(entry) } catch (_: Exception) {} }
            }
            showSeason(season)
            paintPlay()
        }
    }

    /** Marked watched by mistake: no longer watched, here and on Trakt (Bikram, 2026-11-30: there was no undo) */
    private fun markUnwatched(r: TitleRow) {
        WatchState.unmarkedWatched(r.id)
        Trakt.watched(item, r.id, on = false)
        if (BuildConfig.DEBUG) android.util.Log.i("Marquee", "show: ${r.id} unwatched, trakt on=false")
        showSeason(season)
        paintPlay()
    }

    private fun select(id: String) {
        if (mode == Mode.COLLECTION) { films.firstOrNull { it.id == id }?.let { selectFilm(it) }; return }
        videoId = id
        episodeLabel = labelFor(id)
        rows.choose(id)
        forgetSources()
        loadSources()
    }

    /** [f] becomes the chosen film: its card grows and takes the buttons; [load] false waits to ask for its sources */
    private fun selectFilm(f: Collections.Film, load: Boolean = true) {
        resetDownload()
        target = f.item()
        videoId = f.id
        val folding = mode == Mode.COLLECTION && (films.indexOf(f) <= 0) != headOpen
        // the fold check reads which film the remote reached, so a walk that never folds says so
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG && mode == Mode.COLLECTION) android.util.Log.i("Marquee", "fold: chose film ${films.indexOf(f)} of ${films.size}, folding $folding")
        foldHead(open = films.indexOf(f) <= 0)
        episodeLabel = f.title
        startOver = false
        filmRows.choose(f.id, rowsList)
        forgetSources()
        adapter.runtimeMin = filmMinutes[f.id] ?: 0
        paintTrailer()
        updateListButton()
        // while the head folds or opens, the chosen card's lines (which source plays) wait for the move to end,
        // so the list is not laid out mid-move
        if (load && folding) {
            loadJob?.cancel()
            val id = f.id
            afterMove = { if (videoId == id) loadSources() }
        } else if (load) loadSources() else {
            loadJob?.cancel()
            sources.clear(); counts.clear(); failed.clear()
            asking = 0
            pendingLoad = true
            render()
        }
    }

    /** Another film chosen: the last one's Download state goes (a film this page added to Radarr, unpicked, goes again) */
    private fun resetDownload() {
        if (addedHere && radarrId > 0) {
            val id = radarrId
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { try { Radarr.remove(id) } catch (_: Exception) {} }
        }
        followJob?.cancel(); embyJob?.cancel(); releaseJob?.cancel()
        downloading = false; searching = false; indexersDone = false
        releases.clear(); releaseCounts.clear(); releaseStatus = ""
        radarrId = 0; radarrTmdb = 0; radarrAbsent = false; addedHere = false; sent = false; redownload = false
        downloadButton?.visibility = View.GONE; cancelButton?.visibility = View.GONE; replaceButton?.visibility = View.GONE
        dlLine = ""; dlPct = -1
    }

    // ================================================================ sources

    /** Every add-on with streams is asked at once; the list fills in as each one answers */
    private fun loadSources() = traced("mq.loadSources") { askSources() }

    private fun askSources() {
        loadJob?.cancel()
        pendingLoad = false
        sources.clear(); counts.clear(); failed.clear()
        givenWay = false
        // another title (a collection's next film) brings its own filter; a title filtered before never gives way
        picked.clear()
        filtersTouched = TitleFilters.has(filterKey())
        render()
        paintStarting()
        val id = videoId
        val t = target
        showAll = false
        // debug builds only: tools/screens/tests/providers.sh's stand-ins, one release on Real-Debrid (from Torrentio and
        // AIOStreams) and on TorBox, an Easynews++ file, an altmount file (it names only its indexer) and, with "1", a Jellyfin copy
        if (BuildConfig.DEBUG && Prefs.text("test_providers").isNotEmpty()) {
            val base = "http://10.0.2.2:8096"
            fun addon(id: String, name: String) = Addon("$base/$id/manifest.json", JSONObject().put("id", "test.$id").put("name", name))
            fun src(a: Addon, name: String, title: String, file: String, hash: Boolean = false) = Source(a, JSONObject().put("url", "$base/film.mp4")
                .put("name", name).put("title", title).put("behaviorHints", JSONObject().put("filename", file))
                .apply { if (hash) put("infoHash", "0123456789abcdef0123456789abcdef01234567").put("fileIdx", 0) })
            val tor = addon("torrentio", "Torrentio")
            val uhd = "Film.2160p.WEB-DL.DV.mkv"
            val list = listOf(
                src(tor, "[RD+] Torrentio\n4k DV", "$uhd\n💾 20 GB", uhd, hash = true),
                src(tor, "[TB+] Torrentio\n4k DV", "$uhd\n💾 20 GB", uhd, hash = true),
                src(addon("aio", "AIOStreams"), "[RD⚡] AIOStreams 4K", "$uhd\n💾 20 GB", uhd),
                src(addon("en", "Easynews++"), "Easynews++\n1080p", "Film.1080p.WEB.mkv\n💾 8 GB", "Film.1080p.WEB.mkv"),
                src(addon("alt", "AltMount"), "AltMount FHD - Film [1080p]", "Film.1080p.BluRay.mkv\n💾 9 GB 🌐 NZBHydra2", "Film.1080p.BluRay.mkv"),
            ) + if (Prefs.text("test_providers") != "1") emptyList() else listOf(Source(Emby.addon, JSONObject().put("url", "$base/film.mp4")
                .put("name", "Jellyfin").put("title", "Film.1080p.Remux.mkv").put("behaviorHints", JSONObject().put("filename", "Film.1080p.Remux.mkv"))))
            merge(list)
            android.util.Log.i("MarqueeProvider", "keys: ${sources.joinToString(" ") { it.key }}")
            paintPlay()
            if (autoplay) { autoplay = false; pick()?.let { play(it) } }
            return
        }
        // debug builds only: tools/screens/tests/addon-order.sh's stand-in add-ons. AIOStreams answers at once
        // (4K DV, 1080p); Torrentio answers 6 s later (4K SDR), as a slow add-on higher in the order would
        if (BuildConfig.DEBUG && Prefs.on("test_addons", false)) {
            val (tor, aio) = Session.addons
            fun src(a: Addon, name: String, file: String) = Source(a, JSONObject().put("url", "http://10.0.2.2:8096/$file").put("name", name).put("title", file))
            loadJob = lifecycleScope.launch {
                // testAddonsEmpty (autoplay-first.sh): AIOStreams answers with nothing, so autoplay waits for Torrentio
                merge(if (Prefs.on("test_addons_empty", false)) emptyList() else listOf(src(aio, "AIO 4K", "aio.2160p.DV.mkv"), src(aio, "AIO 1080p", "aio.1080p.mkv")))
                android.util.Log.i("MarqueeOrder", "answered aio, listed: ${sources.joinToString(" ") { it.key }}")
                paintPlay()
                playFirstAnswer()
                kotlinx.coroutines.delay(6_000)
                merge(listOf(src(tor, "Torrentio 4K", "torrentio.2160p.mkv")))
                android.util.Log.i("MarqueeOrder", "answered torrentio, listed: ${sources.joinToString(" ") { it.key }}")
                paintPlay()
                playFirstAnswer()
            }
            return
        }
        // debug builds only (R8 drops it from the release): tools/playback/playback.sh's two test sources
        if (BuildConfig.DEBUG) Prefs.text("test_sources").takeIf { it.isNotEmpty() }?.let { base ->
            // "testOrder" (fallback.sh): one stand-in per letter, all alike so the list keeps this order; each its own add-on name for the log
            val order = Prefs.text("test_order").split(',').filter { it.isNotEmpty() }
            if (order.isNotEmpty()) {
                merge(order.map { n -> Source(Addon("$base/manifest.json", JSONObject().put("id", "test-$n").put("name", "Stand-in $n")),
                    JSONObject().put("url", "$base/s/$n").put("name", "Stand-in $n").put("title", "standin.$n.1080p.mp4")) })
                paintPlay()
                if (autoplay) { autoplay = false; pick()?.let { play(it) } }
                return
            }
            val a = Addon("$base/manifest.json", JSONObject().put("id", "test").put("name", "Test"))
            merge(listOf("1080p", "720p").map { r -> Source(a, JSONObject().put("url", "$base/test.mp4?$r").put("name", "Test $r").put("title", "test.$r.mp4")) })
            paintPlay()
            // opened by a home-screen card (tools/screens/tests/watch-next.sh): it plays, as with real sources
            if (autoplay) { autoplay = false; pick()?.let { play(it) } }
            return
        }
        // Nuvio-based build: the sources are what Nuvio finds (its add-ons, TorBox, Premiumize, Jellyfin)
        NuvioStreams.feed(t.type, id)?.let { feed -> askNuvio(feed); return }
        val askers = Session.addons.filter { it.supports("stream", t.type, id) && Prefs.streamsOn(it.id) }
        val emby = Emby.signedIn
        if (askers.isEmpty() && !emby) { autoplay = false; headNote.text = "None of your add-ons has sources for this"; return }
        asking = askers.size + if (emby) 1 else 0
        paintHeading()
        paintPlay()
        loadJob = lifecycleScope.launch {
            // Bikram's own Emby copies, matched by IMDb id, listed with the add-ons' sources
            val embyJob = if (!emby) null else launch {
                val embyKey = "emby|${t.type}|$id"
                val got = SourceCache.get(embyKey) ?: withTimeoutOrNull(15_000) {
                    try { Emby.sources(t.type, id) } catch (e: Exception) { failed[EMBY] = e.message ?: "error"; null }
                }
                if (got == null && EMBY !in failed) failed[EMBY] = "timed out"
                if (got != null) SourceCache.put(embyKey, got)
                asking--
                if (!got.isNullOrEmpty()) counts[EMBY] = got.size
                merge(got.orEmpty())
                playFirstAnswer()
            }
            val jobs = listOfNotNull(embyJob) + askers.map { a ->
                launch {
                    var http = "ok"
                    val cacheKey = "${a.id}|${t.type}|$id"
                    SourceCache.get(cacheKey)?.let { hit ->
                        asking--
                        if (hit.isNotEmpty()) counts[a.name] = hit.size
                        merge(hit)
                        playFirstAnswer()
                        return@launch
                    }
                    suspend fun ask() = withTimeoutOrNull(30_000) {
                        try { askAddon(a, t.type, id) } catch (e: Exception) { http = e.message ?: "error"; null }
                    }
                    // the film after the chosen one was asked for already, in the background: its answer
                    var got = ahead.remove(cacheKey)?.let { try { it.await() } catch (_: Exception) { null } } ?: ask()
                    // AIOStreams answers empty when the services behind it (Easynews) were too slow that time: ask once more
                    if (got != null && got.isEmpty() && a.base.contains("aiostreams", ignoreCase = true)) {
                        kotlinx.coroutines.delay(3_000)
                        got = ask() ?: got
                    }
                    if (got == null && http == "ok") http = "timed out"
                    val playable = got.orEmpty().filter { it.url.isNotEmpty() }
                        // Easynews searches by words: drop another film that merely ends in this title
                        .filterNot { it.provider.startsWith("Easynews") && it.otherFilm(t.name) }
                    asking--
                    // (Local Files only answers when the Stremio app's own server is running: not a failure worth showing)
                    val local = android.net.Uri.parse(a.base).host.let { it == "127.0.0.1" || it == "localhost" }
                    if (got == null && !local) failed[a.name] = http
                    if (playable.isNotEmpty()) counts[a.name] = playable.size
                    if (got != null) SourceCache.put(cacheKey, playable)
                    merge(playable)
                    playFirstAnswer()
                }
            }
            // a film Emby doesn't have can be downloaded through Radarr: the ⬇ button shows once Emby has answered
            if (mode == Mode.MOVIE || mode == Mode.COLLECTION) launch { embyJob?.join(); decideDownload() }
            if (autoplay) {
                // the first add-on with sources has started it already (playFirstAnswer); this is for none having any
                withTimeoutOrNull(12_000) { jobs.joinAll() }
                // (Play pressed while the sources came in has already started it: never a second player on top)
                if (autoplay) {
                    autoplay = false
                    val p = pick()
                    if (p != null) play(p) else android.widget.Toast.makeText(this@TitleActivity, "No sources to play", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            jobs.joinAll()
            paintPlay()
        }
    }

    /** Nuvio-based build: Nuvio's answers as they arrive, each one ranked into the list; autoplay as with add-ons */
    private fun askNuvio(feed: kotlinx.coroutines.flow.Flow<List<Source>>) {
        asking = 1
        paintHeading()
        paintPlay()
        loadJob = lifecycleScope.launch {
            val done = withTimeoutOrNull(45_000) {
                try { feed.collect { got ->
                    val playable = got.filter { it.url.isNotEmpty() }
                    counts.clear(); playable.groupBy { it.addon.name }.forEach { (n, l) -> counts[n] = l.size }
                    merge(playable)
                    playFirstAnswer()
                } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failed["Nuvio"] = e.message ?: "error" }
            }
            asking = 0
            if (done == null) failed["Nuvio"] = "timed out"
            if (autoplay) {
                autoplay = false
                val p = pick()
                if (p != null) play(p) else android.widget.Toast.makeText(this@TitleActivity, "No sources to play", android.widget.Toast.LENGTH_SHORT).show()
            }
            paintHeading()
            paintPlay()
        }
    }

    private fun merge(got: List<Source>) = traced("mq.merge ${got.size}") {
        val best = LinkedHashMap<String, Source>()
        // one card per file and provider: the same Real-Debrid file from Torrentio and AIOStreams shows once
        for (s in sources + got) { val old = best[s.same]; if (old == null || s.score > old.score) best[s.same] = s }
        sources.clear()
        sources.addAll(best.values.sortedByDescending { it.score })
        render()
        if (sheetOpen) buildSheet()
    }

    /** What the panel lists: sources to play, or releases to download */
    private fun listed(): List<Source> = if (downloading) releases else sources

    /** Over the player: the key of the source playing now (Bikram, 2026-11-30: marked PLAYING, first, never filtered out) */
    private fun playingKey(): String? =
        if (asOverlay && !downloading && com.notdxbi.dxbi.tv.PlaybackBus.player != null) Play.playingKey?.takeIf { k -> sources.any { it.key == k } } else null

    private fun ranked(): List<Source> = Source.limited(listed(), if (downloading) -1 else adapter.runtimeMin, if (downloading) "" else playingKey() ?: Prefs.text("last_source:$videoId")).let { l ->
        if (!downloading) l
        // Download (Bikram, 2026-11-27: "for download Usenet"): within a resolution, Usenet comes before any
        // torrent, cached or not; otherwise the usual order, DTS last
        else l.sortedWith(compareByDescending<Source> { it.resTier }
            .thenBy { if (Radarr.kind(it) == Radarr.Kind.USENET) 0 else 1 }
            .thenBy { it.audio.startsWith("DTS") })
    }

    private fun render() {
        // debug builds: the From filter's chips (tools/screens/tests/providers.sh)
        if (BuildConfig.DEBUG && Prefs.text("test_providers").isNotEmpty()) android.util.Log.i("MarqueeProvider", "from: ${fromOptions().joinToString("|")}")
        val playing = playingKey()
        val all = ranked().let { l -> l.filter { it.key == playing } + l.filter { it.key != playing && matches(it) } }
        // a default filter (Settings > Sources) never hides every source: it gives way
        if (all.isEmpty() && !filtersTouched && listed().isNotEmpty() && on()) {
            givenWay = true
            return render()
        }
        // the best few of each resolution; the rest wait behind "More"
        val per = Prefs.perRes
        val shown = if (downloading) {
            // Download: uncached torrents (slow) and disc images (m2ts, BDMV, ISO) wait behind "More"
            // (unless the Type filter asks for torrents: then only disc images wait)
            val torrentsOnly = pickedIn("Type") == setOf("Torrent")
            val slow = { s: Source -> Radarr.disc(s) || (!torrentsOnly && Radarr.kind(s) == Radarr.Kind.TORRENT) }
            if (showAll) all.sortedBy { if (slow(it)) 1 else 0 }
            else all.filterNot(slow)
        } else if (per <= 0 || showAll) all else {
            val seen = HashMap<Int, Int>()
            all.filter { s -> s.key == playing || (seen.merge(s.resTier, 1, Int::plus) ?: 0) <= per }
        }
        val before = adapter.cards()
        val wasWill = adapter.willPlay
        // the card the remote is on, if it is in the list
        val onCard = (if (::sourcesList.isInitialized) sourcesList.focusedChild else null)?.let { sourcesList.getChildAdapterPosition(it) }?.let { adapter.items.getOrNull(it)?.key }
        adapter.items = shown
        adapter.more = all.size - shown.size
        adapter.download = downloading
        // WILL PLAY on the source Play starts, on every page (it was on collections only)
        adapter.willPlay = if (!downloading && playing == null) pick()?.key else null
        adapter.playing = playing
        adapter.compact = mode == Mode.COLLECTION
        adapter.show(before)
        // over the player: the remote goes to the first card once, when the sources first show
        if (asOverlay && !overlayFocused && shown.isNotEmpty()) {
            overlayFocused = true
            sourcesList.post { if (!sheetOpen && currentFocus.let { it == null || it === summary }) focus(sourcesZone) }
        }
        // a better source arrived late (an add-on higher in Settings → Add-ons answered after the list drew):
        // the remote still on the old WILL PLAY card goes with the star to the new one; a remote that moved
        // to another card stays on it (the card slides to its new place)
        val will = adapter.willPlay
        if (onCard != null && onCard == wasWill && will != null && will != wasWill) {
            val at = shown.indexOfFirst { it.key == will }
            if (at >= 0) sourcesList.post { itemAt(sourcesList, at) }
        }
        if (BuildConfig.DEBUG && ::sourcesList.isInitialized) sourcesList.post {
            val now = sourcesList.focusedChild?.let { sourcesList.getChildAdapterPosition(it) }?.let { adapter.items.getOrNull(it)?.key }
            android.util.Log.i("MarqueeOrder", "focus was=$onCard now=$now will was=$wasWill now=$will")
        }
        paintHeading()
        waiting()
        paintPlay()
        paintLib()
        noteExtended()
    }

    /** "Sources  14 · best first", "for S2 E7 · best first", "3 of 9" while filtered; the summary pill says what's on */
    private fun paintHeading() {
        if (!::summary.isInitialized) return
        waiting()
        // each group with ticks: what's ticked, in the chips' order
        val parts = groups().mapNotNull { g ->
            val p = pickedIn(g)
            if (p.isEmpty()) null else (optionsOf(g).filter { it in p } + (p - optionsOf(g).toSet())).joinToString("/")
        }
        summary.setPillText(if (parts.isEmpty()) listOf("All", "Any quality") else parts, on = parts.isNotEmpty())
        // debug builds: whose filter and what's ticked (tools/screens/tests/title-filter.sh)
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeFilter", "key=${filterKey()} on=${parts.joinToString(",")}")
        heading.text = when { !downloading -> if (autoplay) "Starting…" else "Sources"; redownload -> "Replace your copy"; else -> "Download" }
        // Download: the same "3 of 9" while filtered, ahead of what the indexers are doing
        if (downloading) {
            val total = Source.limited(listed()).size
            headNote.text = if (on() && total > 0) "${adapter.items.size + adapter.more} of $total" + (if (searching) "  ·  searching your indexers…" else "") else releaseStatus
            return
        }
        val total = Source.limited(listed()).size
        val note = when {
            sources.isEmpty() && (asking > 0 || pendingLoad) -> "Finding sources…"
            sources.isEmpty() && failed.isNotEmpty() -> "None found  ·  " + failed.entries.joinToString("  ·  ") { "${short(it.key)} failed" }
            sources.isEmpty() -> "None found"
            on() -> "${adapter.items.size + adapter.more} of $total"
            mode == Mode.MOVIE -> "$total  ·  best first"
            else -> "for ${forWhat()}  ·  best first"
        }
        headNote.text = if (asking > 0 && sources.isNotEmpty()) "$note  ·  asking $asking more" else note
    }

    /** "S2 E7" for an episode, the film's name in a collection */
    private fun forWhat(): String = if (mode == Mode.COLLECTION) episodeLabel else seasonEpisode(videoId).let { (s, e) -> "S$s E$e" }

    /** Play's words: "Play" or "Resume", then "· 28m left · Your copy · 4K DV" */
    private fun paintPlay() {
        val best = pick()
        val left = minutesLeft(videoId)
        if (mode == Mode.COLLECTION) {
            val at = progressMs(videoId)
            playButton.contentDescription = if (at > 30_000) "Resume" else "Play"
            playButton.setImageResource(Icons.play(at > 30_000))
            playButton.sub = when {
                best == null && (asking > 0 || pendingLoad) -> "Finding sources…"
                best == null -> if (sources.isEmpty()) "No sources" else ""
                left > 0 && at > 30_000 -> "${runtimeText(left)} left"
                else -> ""
            }
            restartButton?.visibility = if (at > 30_000) View.VISIBLE else View.GONE
            paintPlays(best)
            return
        }
        playButton.contentDescription = if (resumeMs() > 30_000) "Resume" else "Play"
        playButton.setImageResource(Icons.play(resumeMs() > 30_000))
        restartButton?.visibility = if (resumeMs() > 30_000) View.VISIBLE else View.GONE
        if (mode == Mode.MOVIE) { paintLibrary(); paintMeta() }
        playButton.sub = when {
            best == null && asking > 0 -> "Finding sources…"
            best == null -> if (asking == 0 && sources.isEmpty()) "No sources" else ""
            else -> listOfNotNull(if (left > 0 && resumeMs() > 30_000) "${runtimeText(left)} left" else null, if (best.local) "Your copy" else null,
                listOf(best.resLabel, best.pictureLabel.takeIf { it != "SDR" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")).joinToString(" · ")
        }
    }

    /** Where Play starts [source]: its cut's own spot (each cut keeps its own, Bikram 2026-11-29), 0 when only
     *  another cut was watched; with no source yet, the spot of any cut */
    private fun resumeMs(source: Source? = pick()): Long {
        if (startOver) return 0
        if (source == null) return progressMs(videoId)
        val (at, len) = progressOn(videoId)
        WatchState.spotFor(videoId, WatchState.cut(source.edition))?.let { s -> return if (s.ms > 0) s.ms else (s.pct * len).toLong() }
        return if (WatchState.spot(videoId) != null) 0 else at
    }

    /** How far into [id] you are (a film, or one episode of the show) */
    private fun progressMs(id: String): Long = progressOn(id).first

    /** "1h 25m watched · 1h 12m left" for a part-watched film, else "" */
    private fun watchedText(id: String): String {
        val (at, len) = progressOn(id)
        if (at <= 0 || len <= at) return ""
        return "${runtimeText((at / 60_000).toInt().coerceAtLeast(1))} watched · ${runtimeText(((len - at) / 60_000).toInt().coerceAtLeast(1))} left"
    }

    private fun progressOf(id: String): Float {
        val (at, len) = progressOn(id)
        return if (at > 0 && len > 0) (at.toFloat() / len).coerceIn(0f, 1f) else 0f
    }

    private fun minutesLeft(id: String): Int {
        val (at, len) = progressOn(id)
        return if (at > 0 && len > at) ((len - at) / 60_000).toInt().coerceAtLeast(1) else 0
    }

    /** How far into [id] you are and its length, in ms: the per-film/episode spot (this TV or Trakt), else
     *  the library's one spot when it is that film or episode */
    private fun progressOn(id: String): Pair<Long, Long> {
        val key = if (mode == Mode.COLLECTION) id else target.id
        val state = Play.library[key]?.optJSONObject("state")
        val libLen = state?.optLong("duration") ?: 0
        val libAt = if (state == null || (mode != Mode.COLLECTION && state.optString("video_id") != id)) 0 else state.optLong("timeOffset")
        val runtime = if (mode == Mode.COLLECTION) (filmMinutes[id] ?: 0) * 60_000L
            else episodeMinutes(episodes.firstOrNull { it.optString("id") == id }) * 60_000L
        WatchState.spot(id)?.let { s ->
            val len = s.durationMs.takeIf { it > 0 } ?: libLen.takeIf { libAt > 0 && it > 0 } ?: runtime
            val at = if (s.ms > 0) s.ms else (s.pct * len).toLong()
            if (at > 0) return at to len
        }
        return libAt to libLen
    }

    /** What Play plays: when resuming, the source you were watching last (if it's still offered), else the best one */
    private fun pick(): Source? {
        val order = Source.limited(sources, adapter.runtimeMin)
        val best = order.firstOrNull { matches(it) } ?: order.firstOrNull()
        // the source you used last for this film or episode, whenever it's still offered, else the best
        // (it used to apply only when resuming, so an episode whose progress was lost forgot its source too)
        return Prefs.text("last_source:$videoId").takeIf { it.isNotEmpty() }?.let { k -> sources.firstOrNull { it.key == k && !DeadSources.isDead(k) } } ?: best
    }

    /**
     * Autoplay starts as soon as one add-on answers with sources (Bikram, 2026-12-02): the best of what has come
     * in, without waiting for slower add-ons. Their sources still fill the panel behind the player.
     */
    private fun playFirstAnswer() {
        if (!autoplay || sources.isEmpty()) return
        val p = pick() ?: return
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeOrder", "autoplay ${p.key} of ${sources.size}")
        play(p)
    }

    private fun play(source: Source) {
        autoplay = false
        // over the player: the pick goes back to it (it plays from where the video is now)
        if (asOverlay && !startsPlayer) {
            // the source playing now: the panel closes and the video goes on where it is
            if (source.key == playingKey()) { finish(); return }
            if (com.notdxbi.dxbi.tv.PlaybackBus.player != null) Play.switchTo = source else Play.pickWithoutPlayer(source)
            finish()
            return
        }
        val at = resumeMs(source)
        startOver = false
        val next = nextEpisode()
        val t = target
        // the sources a dead one falls back on, in the order Play would take them (pick's own order)
        val order = Source.limited(sources, adapter.runtimeMin).let { l -> l.filter { matches(it) }.ifEmpty { l } }
        fun go(from: Long) = lifecycleScope.launch {
            Play.candidates = order
            Play.titleMs = adapter.runtimeMin * 60_000L
            Play.start(this@TitleActivity, t, videoId, episodeLabel, source, Session.addons, from, next)
        }
        // Settings → Resume where I left off: Always, Ask or Never
        when {
            at <= 30_000 || Prefs.resume == 0 -> go(at)
            Prefs.resume == 2 -> go(0)
            else -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Resume from ${at / 60_000} min?")
                .setPositiveButton("Resume") { _, _ -> go(at) }
                .setNegativeButton("Start over") { _, _ -> go(0) }
                .show()
        }
    }

    /** The episode after this one (the next season's first after a season's last), for autoplay */
    private fun nextEpisode(): Play.Next? {
        if (item.type != "series" || episodes.isEmpty()) return null
        val sorted = episodes.filter { it.optInt("season") > 0 }
        val i = sorted.indexOfFirst { it.optString("id") == videoId }
        val n = sorted.getOrNull(i + 1)?.takeIf { i >= 0 } ?: return null
        return Play.Next(n.optString("id"), labelFor(n.optString("id")), n.optString("thumbnail"))
    }

    private fun seasonEpisode(id: String): Pair<String, String> = id.split(':').let { p -> if (p.size >= 3) p[p.size - 2] to p.last() else "" to "" }

    private fun labelFor(id: String): String {
        val ep = episodes.firstOrNull { it.optString("id") == id } ?: showMeta?.optJSONArray("videos").objects().firstOrNull { it.optString("id") == id }
        val (s, e) = seasonEpisode(id)
        val se = if (s.isNotEmpty()) "S$s E$e" else ""
        val epName = ep?.optString("name", ep.optString("title")).orEmpty()
        return listOf(se, epName).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private fun episodeMinutes(ep: JSONObject?): Int =
        runtimeMinutes(ep?.optString("runtime").orEmpty()).takeIf { it > 0 } ?: runtimeMinutes(showMeta?.optString("runtime").orEmpty())

    // ================================================================ the icons

    private fun updateListButton() {
        val b = listButton ?: return
        // a collection: + is the chosen film's My List (the collection's pin is in the hold menu)
        b.show(Icons.myList(Play.inWatchlist(target.id)))
    }

    /** Thumbs up green, thumbs down red, while set; OK on the lit one clears it */
    private fun paintThumbs() {
        val t = Trakt.thumb(item.id)
        // once rated, only the chosen thumb shows; OK on it clears the rating and brings both back
        upButton?.visibility = if (t == "down") View.GONE else View.VISIBLE
        downButton?.visibility = if (t == "up") View.GONE else View.VISIBLE
        upButton?.apply {
            lit(if (t == "up") Ui.THUMB_UP else null, Ui.BG)
            setImageResource(if (t == "up") R.drawable.ic_mq_thumb_up_on else R.drawable.ic_mq_thumb_up)
            contentDescription = if (t == "up") "Liked" else "Thumbs up"
        }
        downButton?.apply {
            lit(if (t == "down") Ui.THUMB_DOWN else null, android.graphics.Color.WHITE)
            setImageResource(if (t == "down") R.drawable.ic_mq_thumb_down_on else R.drawable.ic_mq_thumb_down)
            contentDescription = if (t == "down") "Disliked" else "Thumbs down"
        }
    }

    private fun paintWatched() {
        watchedButton?.apply {
            val on = Collections.watched(item.id)
            show(Icons.watched(on))
        }
    }

    /** Watched: the film counts as seen (here, Trakt, Jellyfin) and leaves My List; OK again undoes it (it stays off My List) */
    private fun markMovieWatched() {
        val was = Collections.watched(item.id)
        (if (was) Play::markUnwatched else Play::markWatched)(item) { ok ->
            runOnUiThread {
                if (!ok) Toast.makeText(this, "Couldn't mark as watched", Toast.LENGTH_SHORT).show()
                paintWatched(); updateListButton()
            }
        }
        // shown at once: the library and watched set are updated before the save goes out, which can be slow
        paintWatched(); updateListButton()
    }

    private fun toggleThumb(which: String) {
        Trakt.setThumb(item, if (Trakt.thumb(item.id) == which) "" else which)
        paintThumbs()
    }

    private fun toggleList() {
        val t = target
        Play.setWatchlist(t, !Play.inWatchlist(t.id)) { ok ->
            if (ok) updateListButton() else Toast.makeText(this, "Couldn't update My List", Toast.LENGTH_SHORT).show()
        }
    }

    /** More like this: Discover's "Like these" with this title (a collection: its next film) */
    private fun moreLikeThis() {
        val t = if (mode == Mode.COLLECTION) (Collections.standing(films).next ?: films.firstOrNull())?.item() ?: return else item
        startActivity(android.content.Intent(this, DiscoverActivity::class.java)
            .putExtra("like_imdb", t.id.substringBefore(':')).putExtra("like_type", t.type).putExtra("like_name", t.name))
    }

    // ================================================================ Download

    /** After Emby answers: a film it has gets ↻ (replace your copy); one it doesn't, with Radarr set up, gets ⬇ */
    private fun decideDownload() {
        val b = downloadButton ?: return
        if (!Radarr.enabled || sent) return
        val imdb = target.id.substringBefore(':')
        if (counts.containsKey(EMBY)) {
            Radarr.forget(imdb)
            redownload = true
            b.visibility = View.GONE
            replaceButton?.visibility = View.VISIBLE
            return
        }
        // already downloading (from this TV or anywhere else): show how it's going instead of the button,
        // so a second copy is never started by mistake. Only this film is asked about.
        val film = target.id
        lifecycleScope.launch {
            // the lookup also tells the server's later answers (has it a file yet?) which film this is
            val id = try { Radarr.lookup(imdb)?.id?.takeIf { it > 0 } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                ?: Radarr.sentId(imdb).takeIf { it > 0 }
            val p = id?.let { try { Radarr.progress(it) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null } }
            // a collection: another film was chosen meanwhile
            if (target.id != film) return@launch
            if (id != null && p != null && p.line != null && !p.done) {
                radarrId = id; sent = true; b.visibility = View.GONE; note(p.line); bar(p.pct); follow()
            } else {
                if (Radarr.sentId(imdb) > 0) Radarr.forget(imdb)
                if (id != null) radarrId = id
                if (p?.done == true) {
                    // Radarr has a file Emby hasn't picked up yet: it's a copy you have, so ↻ replaces it
                    redownload = true
                    b.visibility = View.GONE
                    replaceButton?.visibility = View.VISIBLE
                    awaitEmby()
                } else b.visibility = View.VISIBLE
            }
        }
    }

    private fun askRedownload() {
        if (downloading) { enterDownload(); return }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Replace your copy?")
            .setMessage("Pick a release in the list. Only when you choose one does Marquee delete the copy you have and download the new one in its place.")
            .setPositiveButton("Pick a release") { _, _ -> enterDownload() }
            .setNegativeButton("Keep my copy", null)
            .show()
    }

    /** While a download sent from here runs, the line under the plot follows it through Radarr's queue (every 5 s) */
    private fun follow() {
        followJob?.cancel()
        val id = radarrId.takeIf { it > 0 } ?: return
        val imdb = target.id.substringBefore(':')
        followJob = lifecycleScope.launch {
            // the server says when the queue changes (Bikram: events, not polling); a slow look covers a lost event
            val poke = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val events = MarqueeServer.events(this) { if (it == "radarr.queue" || it == "connected") poke.trySend(Unit) }
            try {
                var gone = 0
                while (true) {
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { kotlinx.coroutines.delay(5_000); continue }
                    val p = try { Radarr.progress(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                    when {
                        p == null -> {}
                        p.done -> { cancelButton?.visibility = View.GONE; bar(-1); Radarr.forget(imdb); awaitEmby(); return@launch }
                        p.line != null -> { gone = 0; cancelButton?.visibility = View.VISIBLE; replaceButton?.visibility = View.GONE; note(p.line); bar(p.pct) }
                        // left the queue without a file (cancelled in Radarr or failed): Download comes back
                        ++gone > 2 -> { cancelButton?.visibility = View.GONE; bar(-1); Radarr.forget(imdb); sent = false; note(""); downloadButton?.visibility = View.VISIBLE; return@launch }
                    }
                    kotlinx.coroutines.withTimeoutOrNull(if (gone > 0) 10_000 else 60_000) { poke.receive() }
                }
            } finally { events.cancel() }
        }
    }

    /**
     * Radarr has the file: Marquee looks again until Emby lists it, then the sources reload with your copy.
     * Emby's push ("the library changed") makes it look at once; it also looks every 20 s, for 15 minutes.
     */
    private fun awaitEmby() {
        if (!Emby.signedIn) { note(""); return }
        val t = target
        val id = videoId
        note("✓ Downloaded · waiting for ${Emby.serverName} to add it")
        embyJob?.cancel()
        embyJob = lifecycleScope.launch {
            val poke = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val socket = Emby.watchLibrary { poke.trySend(Unit) }
            try {
                val until = System.currentTimeMillis() + 15 * 60_000
                while (System.currentTimeMillis() < until) {
                    Emby.reload()
                    val got = try { Emby.sources(t.type, id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
                    if (got.isNotEmpty()) {
                        SourceCache.drop("emby|${t.type}|$id")
                        note("")
                        loadSources()
                        return@launch
                    }
                    kotlinx.coroutines.withTimeoutOrNull(20_000) { poke.receive() }
                }
                note("✓ Downloaded · ${Emby.serverName} hasn't added it yet")
            } finally { socket?.close() }
        }
    }

    private fun askCancel() {
        val id = radarrId.takeIf { it > 0 } ?: return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Stop this download?")
            .setMessage("Your Marquee server takes it out of Radarr and the download client, and Radarr won't pick that release again. You can then download another one.")
            .setPositiveButton("Cancel download") { _, _ ->
                lifecycleScope.launch {
                    try { Radarr.cancel(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                        Toast.makeText(this@TitleActivity, "Couldn't cancel it (${e.message})", Toast.LENGTH_LONG).show(); return@launch
                    }
                    followJob?.cancel()
                    Radarr.forget(target.id.substringBefore(':'))
                    sent = false
                    cancelButton?.visibility = View.GONE
                    note(""); bar(-1)
                    downloadButton?.apply { visibility = View.VISIBLE; requestFocus() }
                }
            }
            .setNegativeButton("Keep it", null)
            .show()
    }

    private fun bar(pct: Int) {
        if (mode == Mode.COLLECTION) { dlPct = pct; paintLib(); return }
        downloadBar.apply { visibility = if (pct >= 0) View.VISIBLE else View.GONE; if (pct >= 0) progress = pct }; paintLibrary() }

    /** A line under the plot only while a download runs */
    private fun note(text: String) {
        if (mode == Mode.COLLECTION) { dlLine = text; paintLib(); return }
        downloadNote.apply { this.text = text; visibility = if (text.isEmpty()) View.GONE else View.VISIBLE }; paintLibrary() }

    /**
     * ⬇: the panel lists what can be downloaded, best first, with the same cards and filter. The add-on's
     * torrents are there at once; the releases from Radarr's own indexers join them when they answer.
     */
    private fun enterDownload() {
        if (downloading) { toRight(); return }
        downloading = true
        givenWay = false
        showAll = false
        forgetSources()
        val torrents = sources.mapNotNull { Radarr.fromStream(it) }
        val have = releases.map { it.key }.toSet()
        releases.addAll(torrents.filter { it.key !in have })
        countReleases()
        if (!indexersDone) { searching = true; releaseStatus = releaseLine() }
        render()
        sourcesList.scrollToPosition(0)
        if (releases.isNotEmpty()) toRight()
        if (indexersDone) return
        releaseJob?.cancel()
        releaseJob = lifecycleScope.launch {
            var why: String? = null
            try {
                val got = indexerReleases()
                val keys = releases.map { it.key }.toSet()
                releases.addAll(got.filter { it.key !in keys })
                indexersDone = true
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { why = e.message ?: "no answer" }
            searching = false
            countReleases()
            releaseStatus = releaseLine(why)
            if (!downloading) return@launch
            render()
            if (releases.isNotEmpty() && currentFocus.let { it == null || it === downloadButton }) toRight()
        }
    }

    private fun countReleases() {
        val sorted = releases.sortedByDescending { it.score }
        releases.clear(); releases.addAll(sorted)
        releaseCounts.clear()
        for (s in releases) releaseCounts.merge(short(s.addon.name), 1, Int::plus)
    }

    /** "6 torrents · searching your indexers…", "6 torrents · 14 from your indexers · best first" */
    private fun releaseLine(failed: String? = null): String {
        val torrents = releases.count { it.json.has("push") }
        val indexed = releases.size - torrents
        val parts = mutableListOf<String>()
        if (torrents > 0) parts += "$torrents torrents"
        parts += when {
            searching -> "searching your indexers…"
            failed != null -> "indexers failed ($failed)"
            indexed > 0 -> "$indexed from your indexers"
            else -> "nothing on your indexers"
        }
        if (!searching && releases.isNotEmpty()) parts += "best first"
        return parts.joinToString("  ·  ")
    }

    /** The film's TMDB id, and its Radarr id when Radarr has it already (0 until the releases are listed) */
    private suspend fun radarrMovie(): Int = movieLock.withLock {
        if (radarrTmdb == 0) {
            val m = Radarr.lookup(target.id.substringBefore(':')) ?: throw ApiError("TMDB doesn't know this film")
            radarrTmdb = m.tmdb
            if (m.id > 0) radarrId = m.id else radarrAbsent = m.checked
        }
        radarrId
    }

    /** The indexers' releases, through the server; the server adds the film to Radarr (unmonitored) when it isn't there */
    private suspend fun indexerReleases(): List<Source> {
        radarrMovie()
        val (id, got) = Radarr.releases(radarrTmdb)
        movieLock.withLock {
            if (radarrId == 0 && id > 0) { radarrId = id; addedHere = radarrAbsent }
        }
        return got
    }

    private fun waiting() {
        val wait = downloading && searching
        val empty = adapter.items.isEmpty()
        waitBox?.visibility = if (wait && empty) View.VISIBLE else View.GONE
        waitBar?.visibility = if ((wait && !empty) || (autoplay && !downloading)) View.VISIBLE else View.GONE
    }

    /** Starting: a spinner on the episode's picture, the moving bar over the sources and "Starting…" for their heading, until the player opens */
    private fun paintStarting() {
        if (!::heading.isInitialized) return
        rows.starting(if (autoplay) videoId else "")
        paintHeading()
    }

    /** Back (or ◀): the play sources come back */
    private fun leaveDownload() {
        if (!downloading) return
        downloading = false
        releaseJob?.cancel()
        searching = false
        givenWay = false
        showAll = false
        forgetSources()
        render()
        sourcesList.scrollToPosition(0)
        (downloadButton?.takeIf { it.isShown } ?: replaceButton?.takeIf { it.isShown } ?: playButton).requestFocus()
    }

    private fun send(s: Source) {
        val what = listOf(s.resLabel, s.pictureLabel, s.audio).filter { it.isNotEmpty() && it != "SDR" }.joinToString(" ")
        val facts = listOf(what, s.size, Radarr.kind(s).label.lowercase().replaceFirstChar { it.uppercase() }).filter { it.isNotEmpty() }.joinToString(" · ")
        val eta = Radarr.estimate(s.sizeBytes)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (redownload) "Replace your copy with this?" else "Download this?")
            .setMessage(facts + "\n" + listOf(eta, "lands in ${Emby.serverName} when done").filter { it.isNotEmpty() }.joinToString(" · ") +
                if (redownload) "\nYour current copy is deleted first." else "")
            .setPositiveButton(if (redownload) "Replace" else "Download") { _, _ -> sendNow(s) }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun sendNow(s: Source) {
        Toast.makeText(this, "Sending to your Marquee server…", Toast.LENGTH_SHORT).show()
        val film = target.id
        lifecycleScope.launch {
            val client = try {
                // a torrent picked before the indexers answered: the film is in Radarr once they have
                if (radarrMovie() == 0) releaseJob?.join()
                val id = radarrMovie().takeIf { it > 0 } ?: throw ApiError("Radarr couldn't add this film")
                // Radarr only imports an upgrade over a file it has, and its profiles allow none: any copy it
                // still has goes first, so the release picked here always imports
                if (redownload) Radarr.dropFiles(id)
                if (s.json.has("push")) Radarr.push(id, s)
                else try { Radarr.grab(id, s) } catch (_: Radarr.NotInCache) {
                    // Radarr forgets a search after a while: search again and send the same release
                    val guid = s.json.optJSONObject("radarr")?.optString("guid")
                    val again = indexerReleases().firstOrNull { it.json.optJSONObject("radarr")?.optString("guid") == guid }
                        ?: throw ApiError("that release is gone now")
                    Radarr.grab(id, again)
                }
            } catch (e: Exception) {
                Toast.makeText(this@TitleActivity, "Couldn't send it (${e.message})", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (target.id != film) {
                // a collection: another film was chosen while it sent; it's sent all the same
                Radarr.markSent(film.substringBefore(':'), radarrMovie())
                filmLib[film] = "dl"; paintFilms()
                return@launch
            }
            sent = true
            redownload = false
            addedHere = false
            Toast.makeText(this@TitleActivity, "Sent to $client via Radarr. ${Emby.serverName} adds it when it lands.", Toast.LENGTH_LONG).show()
            note("Sent to $client via Radarr · waiting for it to start")
            Radarr.markSent(target.id.substringBefore(':'), radarrMovie())
            follow()
            leaveDownload()
            downloadButton?.visibility = View.GONE
            replaceButton?.visibility = View.GONE
            playButton.requestFocus()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // nothing was picked: the film this page added to Radarr goes again (unmonitored, so it downloaded nothing)
        if (addedHere && radarrId > 0) {
            val id = radarrId
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { try { Radarr.remove(id) } catch (_: Exception) {} }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::playButton.isInitialized || asOverlay) return
        // back from the player: sources found dead meanwhile say so on their cards, and move to the end
        if (sources.isNotEmpty() && !downloading) render()
        updateListButton()
        if (mode == Mode.COLLECTION) updatePinButton()
        paintPlay()
        // Trakt's watch state may have changed meanwhile (the other TV): read it, then repaint once more
        lifecycleScope.launch { if (WatchState.refresh() && mode == Mode.SHOW && episodes.isNotEmpty()) showSeason(season) }
        // back from the player: the rows' progress and ticks
        when (mode) {
            Mode.SHOW -> if (episodes.isNotEmpty()) showSeason(season)
            Mode.COLLECTION -> if (films.isNotEmpty()) paintFilms()
            else -> paintMeta(showMeta?.optJSONArray("videos").objects().firstOrNull { it.optString("id") == videoId })
        }
    }

    companion object {
        /** The "season" the Trailers chip stands for */
        private const val TRAILERS = -1
        private const val GAP = 10
        private const val LOGO_W = 300
        private const val LOGO_H = 52
        private const val LOGO_H_SMALL = 34
        private const val SDESC_W = 250
        private const val PROGRESS_W = 120
        /** A collection: the chosen film's buttons, and about half its card's height (for centring) */
        private const val FILM_ICON = 28
        private const val CHOSEN_HALF = 100
        /** Room between a collection's head and its films: open (under the description), folded (under the line) */
        private const val HEAD_GAP_OPEN = 12
        private const val HEAD_GAP_SHUT = 4
        /** How long the collection head takes to fold or open, and the list to glide to the chosen film */
        private const val FOLD_MS = 280L
        private val EMBY get() = Emby.serverName
        private const val YOUR_COPY = "Your copy"
        // the filter's chips; every source lands on one chip per group, or none (then a group with ticks hides it)
        private val EDITIONS = listOf("Theatrical", "Extended", "Director's Cut", "IMAX", "Other")
        private val ORIGINS = listOf("Remux", "Blu-ray", "WEB-DL", "WEBRip", "HDTV")
        private val RES = listOf("4K", "1080p", "720p")
        private val PIC = listOf("Dolby Vision", "HDR", "SDR")
        private val SND = listOf("Atmos", "TrueHD", "DD+", "DD", "DTS", "Other")
        /** Download's Type group */
        private val KINDS = listOf("Usenet", "Torrent")

        /** A plain release (no cut in its name) is the theatrical cut */
        fun editionChip(s: Source): String = when {
            s.edition == "EXTENDED" -> "Extended"
            s.edition == "DIRECTOR'S CUT" -> "Director's Cut"
            s.imax -> "IMAX"
            s.edition == "" || s.edition == "THEATRICAL" -> "Theatrical"
            else -> "Other"
        }
        fun originChip(s: Source): String? = when (s.kind) {
            "Remux" -> "Remux"; "BluRay" -> "Blu-ray"; "HDTV" -> "HDTV"
            "WEB" -> if (s.webRip) "WEBRip" else "WEB-DL"
            else -> null
        }
        fun resChip(s: Source): String? = when { s.res >= 2160 -> "4K"; s.res >= 1080 -> "1080p"; s.res >= 720 -> "720p"; else -> null }
        fun picChip(s: Source): String = when { s.pictureLabel == "DV" -> "Dolby Vision"; s.pictureLabel == "SDR" -> "SDR"; else -> "HDR" }
        fun soundChip(s: Source): String = when {
            s.atmos -> "Atmos"
            s.audio == "TrueHD" -> "TrueHD"
            s.audio == "DD+" -> "DD+"
            s.audio == "DD" -> "DD"
            s.audio.startsWith("DTS") -> "DTS"
            else -> "Other"
        }

        /** An add-on's own name: "AIOStreams", not "AIOStreams | ElfHosted" */
        fun short(name: String) = when {
            name.contains("torrentio", true) -> "Torrentio"
            else -> name.substringBefore(" | ").trim()
        }

        /** Cinemeta's running time ("136 min", "2h 16min", "50") in minutes */
        fun runtimeMinutes(r: String): Int {
            val h = Regex("""(\d+)\s*h""").find(r)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val m = Regex("""(\d+)\s*m""").find(r)?.groupValues?.get(1)?.toIntOrNull()
                ?: if (h == 0) Regex("""^\s*(\d+)\s*$""").find(r)?.groupValues?.get(1)?.toIntOrNull() ?: 0 else 0
            return (h * 60 + m).takeIf { it in 1..6000 } ?: 0
        }

        /** "2h 46m", "50m", "18h 2m" */
        fun runtimeText(min: Int) = when {
            min <= 0 -> ""
            min < 60 -> "${min}m"
            else -> "${min / 60}h ${min % 60}m"
        }

        /** "22:14" or "1:02:14" */
        fun clock(ms: Long): String {
            val s = ms / 1000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
    }
}
