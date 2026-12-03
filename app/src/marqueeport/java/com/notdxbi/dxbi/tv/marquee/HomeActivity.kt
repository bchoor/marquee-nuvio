package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import android.content.Intent
import coil3.asDrawable
import coil3.request.transformations
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.notdxbi.dxbi.tv.BuildConfig
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home, Shows, Movies, Collections and My List: the browse frame (Bikram, 2026-11-27: as in the UI
 * system). The side menu, the hero (the focused title's logo, meta, plot and keys, its art top right)
 * and rows of posters. The menu switches these pages in place.
 */
open class HomeActivity : PageActivity(), QuickMenu.Listener {
    override val area = HOME
    /** Shown over a playing Live TV channel (LiveHomeActivity): see-through, and Live TV or Back returns to the channel */
    protected open val overLive = false
    override val pageBackground get() = if (overLive) Ui.OVER_LIVE else Ui.BG
    private lateinit var hero: Hero
    private lateinit var rowsView: RecyclerView
    private lateinit var status: TextView
    private val rows = RowsAdapter({ show(it) }, { when (it.type) {
        RowPlan.TYPE -> {} // a placeholder: its title is not in yet
        Live.TYPE -> Live.play(this, it.id)
        // a plugin's Up next card plays its episode
        else -> { remember(it); Session.open(this, it, autoplay = it.videoId.isNotEmpty() && Plugins.ownsId(it.videoId)) }
    } })

    /** The card that opened a title (its row's name and the title), so coming back puts the remote on it again */
    private var openedFrom: Pair<String?, String>? = null

    private fun remember(item: Item) {
        userMoved = true
        val f = currentFocus
        val at = if (f == null || !::rowsView.isInitialized) -1 else rowsView.findContainingViewHolder(f)?.bindingAdapterPosition ?: -1
        openedFrom = rows.rows.getOrNull(at)?.title to item.id
    }

    /** Back from a title or the player: the same card, in the same row (or wherever that title now is) */
    private fun refocusOpened() {
        val (rowTitle, id) = openedFrom ?: return
        openedFrom = null
        rowsView.post {
            var r = rows.rows.indexOfFirst { it.title == rowTitle && it.items.any { i -> i.id == id } }
            if (r < 0) r = rows.rows.indexOfFirst { it.items.any { i -> i.id == id } }
            if (r < 0) return@post
            focusCard(r, rows.rows[r].items.indexOfFirst { it.id == id })
        }
    }
    /** Every row we have; [rows] shows the ones for the page chosen in the menu */
    private val allRows = mutableListOf<Row>()
    /** The Trakt rows on Home, as the Marquee server last sent them */
    private var traktTitles = listOf<String>()
    private var loadedOnce = false
    private var page = HOME
    private var loaded = false
    /** Set by the first key pressed on Home: until then the remote stays on the first row's first card as rows load in */
    private var userMoved = false
    /** Home's Live TV row: the channels watched most recently (none over Live TV, whose own Down strip has them) */
    private var liveCards: List<Item> = emptyList()
    private var splash: Splash? = null
    private val bornAt = android.os.SystemClock.uptimeMillis()

    /** The splash is the page's cover: it takes every key while it shows (never longer than 8 s), bar the profile cards on it */
    override fun covered() = cards == null && splash?.view?.isAttachedToWindow == true && android.os.SystemClock.uptimeMillis() - bornAt < 8_000
    /** The profile cards along the bottom of the splash, while they show */
    private var cards: View? = null
    /** Profile cards are on their way (the splash holds for them) */
    private var cardsPlanned = false
    /** The profile Home's rows were loaded for */
    private var loadedFor = ""
    private var loadJob: Job? = null
    private var shownNames = listOf<String>()
    private fun cardNames() = (listOf("") + Plugins.profiles).map { Plugins.profileLabel(it) }
    private val prefs by lazy { getSharedPreferences("marquee", MODE_PRIVATE) }
    /** Anime rows and the Anime page; off unless turned on in Settings */
    private val showAnime: Boolean get() = prefs.getBoolean("anime", false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // debug builds: every main-thread message over 16 ms for the page's first 15 s (tools/screens/smooth.sh)
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) MainWatch.watch(15_000)
        hero = Hero(this)
        status = label("Loading your catalogs…", 14f, Ui.MUTED)
        // rows scrolled past the list's edges are cut off there (never drawn over the hero or the menu)
        rowsView = rowsList(this, rows)
        val body = FrameLayout(this).apply {
            addView(rowsView, match())
            addView(status, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(Ui.EDGE - Ui.RAIL) })
        }
        setFrame(browseLayout(null, hero, body))
        zones(rowsZone)
        // the animated splash covers Home until its first row is in
        // (debug: "testSplash" shows it in the signed-out preview too, as on the TV)
        if (savedInstanceState == null && (Api.authKey != null || BuildConfig.DEBUG && intent.hasExtra("testSplash")) && !overLive) splash = Splash(this).also {
            overlay(it.view)
            it.hideBehind()
            // Home was hidden under the splash, so the remote lands once it shows
            // (it was hidden, so no row could take the remote before; rows inserted meanwhile can have moved it)
            it.onRevealed = { if (!userMoved && rows.rows.isNotEmpty()) focusRow(0) }
            // opened from the TV's home screen with more than one profile: who's watching, as cards along the splash's bottom
            if (intent.action == Intent.ACTION_MAIN && Plugins.profiles.isNotEmpty()) planCards(it)
            it.start()
        }
        intent.getStringExtra("page")?.let { page = it; menu.mark(it) }
        if (BuildConfig.DEBUG) testHook(intent)
        // opened from the TV's home screen on a TV with more than one profile: who's watching (Back keeps the last one)
        // (a Marquee server passes on the household's profiles and Trakt app first: a new TV knows them at once)
        if (savedInstanceState == null && intent.action == Intent.ACTION_MAIN) lifecycleScope.launch {
            withTimeoutOrNull(3_000) { Household.pull() }
            refreshMenu()
            launch { DeadSources.pull() }
            if (Plugins.profiles.isEmpty()) return@launch
            val s = splash?.takeIf { it.view.isAttachedToWindow }
            when {
                // the household's profiles may have changed meanwhile: the cards show them
                cards != null -> if (cardNames() != shownNames) showCards() else {}
                cardsPlanned -> {}
                // a new TV that learned its profiles from the server: cards too, if the splash is still up
                s != null && planCards(s) -> {}
                else -> askProfile()
            }
        }
        if (savedInstanceState == null) Play.catchUp()
        if (savedInstanceState == null) fromHomeScreen(intent)
        // launched from the TV's home screen after the app died mid-video: straight back into that video
        if (savedInstanceState == null && intent.action == Intent.ACTION_MAIN) Play.resumeInterrupted(this)
    }

    private fun askProfile() = ProfileUi.picker(this)

    /** The splash holds for the profile cards, which show once its falling piece has gone; false if it is already fading */
    private fun planCards(s: Splash): Boolean {
        if (!s.hold()) return false
        cardsPlanned = true
        s.onCardsTime = { showCards() }
        return true
    }

    /** The profile cards in the band under the splash's lockup (again after Manage profiles, or new profiles from the server) */
    private fun showCards() {
        val s = splash ?: return
        if (isFinishing || !s.view.isAttachedToWindow) return
        cards?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val w = s.view.width.toFloat()
        val h = s.view.height.toFloat()
        val top = s.lockupBottom(w, h) + dp(16) // below MARQUEE even as its letters rise in from under it
        val row = ProfileUi.splashCards(this, Plugins.profile, { pickProfile(it) }) { ProfileUi.manage(this) { if (cards != null) showCards() } }
        val band = FrameLayout(this).apply {
            setBackgroundColor(Ui.BG)
            addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
        }
        val holder = FrameLayout(this).apply {
            addView(band, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (h - top).toInt(), android.view.Gravity.BOTTOM))
        }
        overlay(holder)
        cards = holder
        blockBehind(holder, true)
        // the remote is on the profile in use from the very first key (a key pressed at once must never reach hidden Home)
        val start = (0 until row.childCount).map { row.getChildAt(it) }.firstOrNull { it.tag == Plugins.profile } ?: row.getChildAt(0)
        if (!start.requestFocus()) currentFocus?.clearFocus()
        shownNames = cardNames()
        s.showCards(top)
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeProfile", "cards t=${s.elapsed()} top=${top.toInt()} names=${shownNames.joinToString(",")}")
    }

    /** A card picked (Back: the last profile): the cards leave and the splash goes on; another profile reloads Home under it */
    private fun pickProfile(name: String) {
        val s = splash ?: return
        val v = cards ?: return
        cards = null
        blockBehind(v, false)
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeProfile", "picked ${Plugins.profileLabel(name)} t=${s.elapsed()}")
        if (name != Plugins.profile) Plugins.useProfile(name)
        if (name != loadedFor) { s.reloading(); reloadForProfile() }
        s.release { (v.parent as? ViewGroup)?.removeView(v) }
    }

    /** While the cards are up, nothing in hidden Home can take the remote from them (a hidden row's card still can) */
    private val blocked = HashMap<ViewGroup, Int>()
    private fun blockBehind(cardsView: View, block: Boolean) {
        if (!block) { for ((g, was) in blocked) g.descendantFocusability = was; blocked.clear(); return }
        val parent = cardsView.parent as? ViewGroup ?: return
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i) as? ViewGroup ?: continue
            if (c === cardsView || c in blocked) continue
            blocked[c] = c.descendantFocusability
            c.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
    }

    /** Home's rows again, for the profile just picked (still hidden under the splash) */
    private fun reloadForProfile() {
        loadJob?.cancel()
        Session.addons = emptyList()
        allRows.clear(); traktTitles = listOf(); frontTitles.clear(); liveCards = emptyList(); libraryRead = false
        settled = false; userMoved = false; collectionRows.clear(); candidates = emptyList()
        render()
        refreshMenu()
        startLoad()
        if (Trakt.signedIn || MarqueeServer.connected) lifecycleScope.launch { WatchState.refresh() }
    }

    /** Loads every row; once all are in, each page's layout is kept (a load cut short by a profile change keeps nothing) */
    private fun startLoad() {
        loadedFor = Plugins.profile
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeProfile", "home rows for ${Plugins.profileLabel(loadedFor)}")
        val job = loadAll()
        loadJob = job
        lifecycleScope.launch { job.join(); if (loadJob === job && !job.isCancelled) settle() }
    }

    /**
     * Debug builds only, for tools/screens/playback.sh on the emulator: "testPlay" (a video URL) plays it
     * through Play.start as Breaking Bad S1 E"testEp", resuming where WatchState says; "testOpen" opens the
     * show page. Every way playback ends can then be checked against what was kept.
     */
    private fun testHook(i: Intent) {
        // "testLibrary", "testLive": a Continue watching row and recently watched channels (tools/screens/tests/home-live.sh)
        TestSeed.apply(this, i)
        // "testNewTv": this TV forgets the household's Trakt app, profiles, sign-ins and DOWN marks, as a new TV (keeps the server address)
        if (i.getBooleanExtra("testNewTv", false)) Prefs.removeWhere { k -> k in setOf("trakt_client_id", "trakt_client_secret", "profile_main_name", "profiles",
            "household_at", "household_server", "profile", "trakt_queue", "dead_sources", "interrupted_play") || k.startsWith("watch_spots") || k.startsWith("watched_eps") || k.startsWith("thumbs") || k.startsWith("trakt_token:") || k.startsWith("trakt_avatar:") || k.startsWith("profile_label:") || k.startsWith("trakt_watched") }
        // "testServer": the Marquee server address, to check the Trakt send queue against a stand-in server
        i.getStringExtra("testServer")?.let { Prefs.setText("server_url", it) }
        // "testTrakt": a stand-in Trakt API (tools/screens/tests/trakt-app.sh); "testTraktId"/"testTraktSecret": the Trakt app's keys,
        // which a debug build can take over adb (a release build takes them only in Settings)
        i.getStringExtra("testTrakt")?.let { Prefs.setText("test_trakt_api", it) }
        if (i.hasExtra("testTraktId")) Trakt.setApp(i.getStringExtra("testTraktId").orEmpty(), i.getStringExtra("testTraktSecret").orEmpty())
        // "testTraktSignIn": the current profile signs in by device code (the stand-in takes the code at once)
        if (i.getBooleanExtra("testTraktSignIn", false)) lifecycleScope.launch {
            val c = Trakt.startSignIn() ?: run { android.util.Log.i("MarqueeTrakt", "sign-in: no code"); return@launch }
            repeat(10) { kotlinx.coroutines.delay(c.intervalS * 1000L); if (Trakt.pollSignIn(c) == "done") { android.util.Log.i("MarqueeTrakt", "signed in: ${Plugins.profileLabel(Plugins.profile)} as ${Trakt.userName}"); return@launch } }
        }
        // "testMark": a film marked watched, put on the watchlist and given thumbs up, as the current profile (trakt-app.sh T7)
        if (i.hasExtra("testMark")) Item("tt0111161", "movie", "Test film", "", "", "", "").let { f -> Trakt.watched(f, f.id); Trakt.setWatchlist(f, true); Trakt.setThumb(f, "up") }
        // "testResumeAt": reads the watch state again, then logs where that episode would resume for the current profile (trakt-sync.sh H1, H2)
        i.getStringExtra("testResumeAt")?.let { vid -> lifecycleScope.launch {
            WatchState.refresh()
            val s = WatchState.spotFor(vid, "")
            android.util.Log.i("MarqueeTrakt", "resume ${Plugins.profileLabel(Plugins.profile)} $vid ms=${s?.ms ?: 0} pct=${s?.let { "%.2f".format(it.pct * 100) } ?: "0"}")
        } }
        // "testSources": a base URL whose test.mp4 the title page offers as two test sources
        i.getStringExtra("testSources")?.let { Prefs.setText("test_sources", it); Prefs.setText("test_order", i.getStringExtra("testOrder").orEmpty()) }
        // "testReset": no dead sources and no remembered source (tools/playback/fallback.sh starts each case clean)
        if (i.hasExtra("testReset")) { DeadSources.reset(); Prefs.setText("last_source:tt0903747:1:1", ""); Prefs.setText("test_dead_after", "") }
        // "testDeadAfterMs": how long the first source tried waits for its first picture before it counts as dead (20 s without it)
        if (i.hasExtra("testDeadAfterMs")) Prefs.setText("test_dead_after", i.getIntExtra("testDeadAfterMs", 0).toString())
        // "testAddons": stand-in add-ons and their sources, the first answering 6 s late (tools/screens/tests/addon-order.sh);
        // starts on the default order
        if (i.hasExtra("testAddons")) { Prefs.setOn("test_addons", i.getBooleanExtra("testAddons", false)); Prefs.setText("addon_order", "") }
        // "testAddonsEmpty": AIOStreams' stand-in answers with no sources (tools/screens/tests/autoplay-first.sh)
        if (i.hasExtra("testAddonsEmpty")) Prefs.setOn("test_addons_empty", i.getBooleanExtra("testAddonsEmpty", false))
        // "testProviders": stand-in sources from four add-ons and five providers (tools/screens/tests/providers.sh), "1" with
        // a Jellyfin copy, "2" without, "" off; "testDead": source keys marked DOWN; "testPick": the From filter's ticked chips
        if (i.hasExtra("testProviders")) { Prefs.setText("test_providers", i.getStringExtra("testProviders").orEmpty()); DeadSources.reset() }
        i.getStringExtra("testDead")?.split(',')?.filter { it.isNotEmpty() }?.forEach { DeadSources.mark(it) }
        // "testPickTitle": whose From filter testPick sets (the test film tt0111161 when not given)
        i.getStringExtra("testPick")?.let { TitleFilters.set(i.getStringExtra("testPickTitle") ?: "tt0111161", "From", it.split(',').filter { c -> c.isNotEmpty() }.toSet()) }
        // "testPlugins": the plugins turned on, "id=Name,..." ("" none); "testProfile": this TV's profile (tools/screens/tests/plugins.sh)
        i.getStringExtra("testPlugins")?.let { Prefs.setSet("plugins_on", it.split(',').filter { p -> p.contains('=') }.toSet()) }
        i.getStringExtra("testProfile")?.let { Prefs.setText("profile", it) }
        // "testProfiles": the other profiles saved on this TV, "a,b" ("" none) (tools/screens/tests/profile-picker.sh)
        i.getStringExtra("testProfiles")?.let { Prefs.setSet("profiles", it.split(',').filter { p -> p.isNotEmpty() }.toSet()) }
        // "testMainName": the main profile's name on screen ("" shows Main)
        i.getStringExtra("testMainName")?.let { Prefs.setText("profile_main_name", it) }
        // "testSettings": opens Settings
        if (i.hasExtra("testSettings")) startActivity(Intent(this, SettingsActivity::class.java))
        val show = Item("tt0903747", "series", "Breaking Bad", "", "", "", "")
        i.getStringExtra("testPlay")?.let { url ->
            val vid = "tt0903747:1:${i.getIntExtra("testEp", 1)}"
            val src = Source(Addon("http://10.0.2.2:8096/manifest.json", JSONObject().put("id", "test").put("name", "Test")),
                JSONObject().put("url", url).put("name", "Test 1080p").put("title", i.getStringExtra("testFile") ?: "test.1080p.mp4"))
            lifecycleScope.launch { Play.start(this@HomeActivity, show, vid, "S1 E${i.getIntExtra("testEp", 1)}", src, emptyList(), i.getLongExtra("testFrom", WatchState.ms(vid)),
                // "testNext": the episode after it, so finishing it can be checked (tools/screens/tests/watch-next.sh)
                if (i.hasExtra("testNext")) Play.Next("tt0903747:1:${i.getIntExtra("testEp", 1) + 1}", "S1 E${i.getIntExtra("testEp", 1) + 1}", "") else null) }
        }
        if (i.hasExtra("testOpen")) Session.open(this, show)
        // "testTitle": "play" or "open" the page of S1 E1 with the test sources (the page plays them as it would, with its fallback order)
        i.getStringExtra("testTitle")?.let { Session.open(this, show.copy(videoId = "tt0903747:1:1"), autoplay = it == "play") }
        // "testMovie": a film id, played (from "testFrom") as a film instead of the episode
        i.getStringExtra("testMovie")?.let { id ->
            val film = Item(id, "movie", "Test film", "", "", "", "")
            val src = Source(Addon("http://10.0.2.2:8096/manifest.json", JSONObject().put("id", "test").put("name", "Test")),
                JSONObject().put("url", i.getStringExtra("testMovieUrl").orEmpty()).put("name", "Test 1080p").put("title", "test.1080p.mp4"))
            lifecycleScope.launch { Play.start(this@HomeActivity, film, id, "", src, emptyList(), i.getLongExtra("testFrom", 0)) }
        }
    }

    /** A Continue watching card on the TV's home screen (WatchNext): that title's page, playing where it stopped */
    private fun fromHomeScreen(i: Intent) {
        if (i.action != WatchNext.ACTION) return
        val item = Item(i.getStringExtra("id").orEmpty(), i.getStringExtra("type").orEmpty(), i.getStringExtra("name").orEmpty(),
            i.getStringExtra("poster").orEmpty(), i.getStringExtra("background").orEmpty(), i.getStringExtra("description").orEmpty(),
            i.getStringExtra("year").orEmpty(), videoId = i.getStringExtra("videoId").orEmpty())
        if (item.id.isNotEmpty()) Session.open(this, item, autoplay = true)
    }

    /** A page picked in the menu of another screen (Discover, a title page): shown here, in place */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        fromHomeScreen(intent)
        intent.getStringExtra("page")?.let { k -> rowsView.post { showArea(k) } }
    }

    /** The menu's pages switch in place here; Search keeps the page it came from; over Live TV, Live TV returns to the channel */
    override fun showArea(key: String): Boolean {
        when (key) {
            HOME, SHOWS, MOVIES, COLLECTIONS, ANIME, MY_LIST -> showPage(key)
            in Plugins.on.map { Plugins.PAGE + it.first } -> showPage(key)
            "search" -> startActivity(Intent(this, SearchActivity::class.java).putExtra("collections", page == COLLECTIONS))
            "live" -> if (overLive) backToLive() else return false
            // over Live TV, Settings is see-through too, so the channel keeps playing (Bikram, 2026-11-26)
            "settings" -> startActivity(Intent(this, if (overLive) LiveSettingsActivity::class.java else SettingsActivity::class.java))
            else -> return false
        }
        return true
    }

    /** Over Live TV, Back from the open menu returns to the channel (instead of asking to exit) */
    override fun back() { if (overLive && menu.isOpen) backToLive() else super.back() }

    /** One zone: the rows (nav-spec.md). ◀ at a row's start opens the menu; nothing else leaves them. */
    private val rowsZone by lazy { rowsZone("rows", rowsView) }

    private fun backToLive() {
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    /** What the rows were loaded with: a change in Settings loads them again */
    private var loadedWith = ""
    private fun catalogSettings() = "${Plugins.on}|${Plugins.profile}|${Prefs.homeRows}|${Prefs.set("addon_no_catalogs").sorted()}|${Prefs.embyRows && Emby.signedIn}|${Trakt.available && Trakt.rowsOn}|${Trakt.signedIn}|${Prefs.on("tmdb_rows", true)}"

    private fun showPage(p: String) {
        page = p
        menu.mark(p)
        if (p == COLLECTIONS && collectionRows.isEmpty()) {
            render()
            status.visibility = View.VISIBLE
            status.text = "Loading collections…"
            loadCollections()
            return
        }
        render()
        val first = rows.rows.firstOrNull()?.items?.firstOrNull()
        // the new page's first title goes up top, and the remote lands on it once the rows are laid out
        if (first != null) { show(first); rowsView.scrollToPosition(0); rowsView.post { focusRow(0) } }
        else {
            status.visibility = View.VISIBLE
            status.text = when (p) {
                MY_LIST -> "My List is empty. Hold OK on any title, then My List."
                COLLECTIONS -> "Couldn't load collections. Open the page again to retry."
                ANIME -> "None of your add-ons has anime catalogs"
                else -> "Nothing here yet"
            }
        }
    }

    /** Fills the rows for the chosen page (with the rows still loading as placeholders, in their place) */
    private fun render() {
        val shown = withPlaceholders(page, rowsFor(page))
        val before = rows.rows.toList()
        rows.rows.clear()
        rows.rows.addAll(shown)
        rows.swapIn(before, shown, Row::title)
        if (shown.isNotEmpty()) status.visibility = View.GONE
        // until the first key the remote stays on the top row's first card, placeholder or not
        if (!userMoved && shown.isNotEmpty()) landFirst()
    }

    /** The rows a page shows, from what has loaded so far */
    private fun rowsFor(page: String): List<Row> = watchedHidden(when (page) {
            HOME -> allRows.filter { (showAnime || it.kind != ANIME) && !it.kind.startsWith(Plugins.PAGE) }
            MY_LIST -> allRows.filter { it.title == MY_LIST_ROW } + pinnedRow()
            COLLECTIONS -> collectionRows.map { r -> if (r.title == KEEP_GOING) r else Row(r.title, r.items.map(Collections::marked), r.wide, r.kind) }
                .let { rs -> val at = if (rs.firstOrNull()?.title == KEEP_GOING) 1 else 0; rs.take(at) + pinnedRow() + rs.drop(at) }
            ANIME -> allRows.filter { it.kind == ANIME }
            // a plugin's own page: its rows only
            in Plugins.on.map { Plugins.PAGE + it.first } -> allRows.filter { it.kind == page }
            else -> {
                val type = if (page == MOVIES) "movie" else "series"
                allRows.filter { it.kind != ANIME && !it.kind.startsWith(Plugins.PAGE) }.mapNotNull { r ->
                    r.items.filter { it.type == type }.takeIf { it.isNotEmpty() }?.let { Row(r.title, it, r.wide, r.kind) }
                }
            }
        })

    // ---- Rows in their final order from the first frame (Bikram, 2026-11-30: nothing pops in above, the remote never jumps) ----
    /** False while Home's rows are still coming in: rows of the page's last layout that are not in yet show as placeholders */
    private var settled = false

    /** The pages whose layout is kept for their next opening */
    private val planned = listOf(HOME, SHOWS, MOVIES, ANIME)

    /**
     * While loading, the page's rows as it last showed them (kept on the TV): each one that is in takes its own
     * place, each one not in yet is a row of placeholder cards. A row that was not there last time goes in after
     * the row it follows. Once loading ends the plain rows show, and their order is kept for next time.
     */
    private fun withPlaceholders(page: String, real: List<Row>): List<Row> {
        if (settled || page !in planned) return real
        val plan = RowPlan.read(page)
        if (plan.isEmpty()) return real
        val byTitle = real.associateBy { it.title }
        val out = plan.map { p -> byTitle[p.title] ?: RowPlan.placeholder(p) }.toMutableList()
        real.forEachIndexed { i, r ->
            if (out.any { it.title == r.title }) return@forEachIndexed
            val after = real.subList(0, i).lastOrNull { prev -> out.any { it.title == prev.title } }
            val at = if (after == null) out.size.coerceAtMost(1) else out.indexOfFirst { it.title == after.title } + 1
            out.add(at.coerceAtLeast(1).coerceAtMost(out.size), r)
        }
        return out
    }

    /** Loading ended: placeholders that never filled go, and each page's rows are kept as its next opening's layout */
    private fun settle() {
        if (settled) return
        settled = true
        for (p in planned) RowPlan.write(p, rowsFor(p))
        render()
    }

    /** Settings → Hide what I've watched: catalog rows leave out titles the library marks as watched */
    private fun watchedHidden(list: List<Row>): List<Row> {
        if (!Prefs.hideWatched) return list
        fun watched(id: String) = Play.library[id]?.optJSONObject("state")?.let { it.optInt("timesWatched") > 0 || it.optInt("flaggedWatched") > 0 } == true
        return list.mapNotNull { r ->
            if (r.title == CONTINUE || r.title == MY_LIST_ROW || r.title == LIVE_ROW) r
            else r.items.filter { !watched(it.id) }.takeIf { it.isNotEmpty() }?.let { Row(r.title, it, r.wide, r.kind) }
        }
    }

    // ---- Movies › Collections ----
    private val collectionRows = mutableListOf<Row>()
    private var collectionsLoading = false
    private var candidates: List<Item> = emptyList()

    /** Back from a film or a collection: Keep going and the ✓ marks catch up, without moving the remote */
    private fun refreshKeepGoing() = lifecycleScope.launch {
        if (candidates.isEmpty()) return@launch
        val keep = Collections.keepGoing(candidates)
        val at = collectionRows.indexOfFirst { it.title == KEEP_GOING }
        if (at >= 0) collectionRows.removeAt(at)
        if (keep.isNotEmpty()) collectionRows.add(0, Row(KEEP_GOING, keep, wide = true, kind = COLLECTIONS))
        if (page == COLLECTIONS) render()
    }

    /**
     * Rows show as each one arrives (Featured, then each catalog), instead of after every lookup is
     * done; Keep going needs every collection's films, so it comes last and slides in on top.
     */
    private fun loadCollections() {
        if (collectionsLoading) return
        collectionsLoading = true
        lifecycleScope.launch {
            var keep: List<Item> = emptyList()
            var f: List<Item> = emptyList()
            val lists = linkedMapOf<String, List<Item>>("Popular" to emptyList(), "Top rated" to emptyList(), "New releases" to emptyList())
            fun publish() {
                val first = collectionRows.isEmpty()
                collectionRows.clear()
                if (keep.isNotEmpty()) collectionRows += Row(KEEP_GOING, keep, wide = true, kind = COLLECTIONS)
                if (f.isNotEmpty()) collectionRows += Row("Featured", f, wide = true, kind = COLLECTIONS)
                for ((name, items) in lists) if (items.isNotEmpty()) collectionRows += Row(name, items, wide = true, kind = COLLECTIONS)
                if (page != COLLECTIONS || collectionRows.isEmpty()) return
                // the first rows land the remote on them; later ones join in place without moving it
                if (first) showPage(COLLECTIONS) else render()
            }
            val featured = async { Collections.featuredItems().also { f = it; publish() } }
            val catalogs = listOf("popular" to "Popular", "topRated" to "Top rated", "newReleases" to "New releases").map { (id, name) ->
                async { Collections.catalog(id).also { lists[name] = it; publish() } }
            }
            featured.await(); catalogs.awaitAll()
            // started collections: the featured ones and the first of each catalog
            candidates = f + lists.values.flatMap { it.take(20) }
            keep = Collections.keepGoing(candidates)
            publish()
            collectionsLoading = false
            if (page == COLLECTIONS && collectionRows.isEmpty()) showPage(COLLECTIONS)
        }
    }

    override fun listChanged() { placeLibraryRows(); render() }

    override fun onResume() {
        super.onResume()
        // the Play build opens signed out: Stremio add-ons are optional there
        if (Api.authKey == null && !BuildConfig.PLAY && !Api.preview) { signIn(); return }
        if (loaded && loadedWith.isNotEmpty() && loadedWith != catalogSettings()) { recreate(); return }
        if (!loaded) { loaded = true; startLoad() } else {
            menu.shown()
            if (!menu.visible(page)) page = HOME
            menu.mark(page)
            render()
            placeLibraryRows()
            refocusOpened()
            lifecycleScope.launch { refreshLibrary(); refreshLive(); refreshKeepGoing() }
            if (Plugins.on.isNotEmpty()) lifecycleScope.launch { loadPlugins(Session.addons) }
        }
        // reads what the server offers (downloads, ratings) before a title page asks
        MarqueeServer.has("radarr")
        // back on Home: Trakt's rows and watch state again (another TV may have changed them); keys and profiles from the server
        if (loadedOnce) { refreshTrakt(); lifecycleScope.launch { Household.pull(); DeadSources.pull() } }
        if (Trakt.signedIn || MarqueeServer.connected) lifecycleScope.launch { WatchState.refresh() }
        loadedOnce = true
        // a page picked from Live TV's side menu opens once Live has closed
        Live.goTo?.let { k -> Live.goTo = null; rowsView.post { go(k) } }
    }

    private fun signIn() {
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    private fun loadAll() = lifecycleScope.launch {
        status.visibility = View.VISIBLE
        status.text = "Loading your catalogs…"
        // the page's rows as placeholders from the first frame, before anything has answered
        render()
        val addons = if (BuildConfig.PLAY && Api.authKey == null) emptyList<Addon>() else try { Api.addons() } catch (e: Exception) {
            if (Api.authKey == null && BuildConfig.PLAY) emptyList<Addon>() // the session ended: carry on signed out
            else {
                if (Api.authKey == null) { signIn(); return@launch }
                status.text = "Couldn't reach Stremio (${e.message}). Open Home again to retry."
                splash?.done()
                loaded = false
                return@launch
            }
        }
        Session.addons = addons
        // the library first: the top rows are placed only from the whole library, never from what was in memory
        refreshLibrary()
        refreshLive()
        loadedWith = catalogSettings()
        // Settings → Local library: Emby's recently added rows, after Continue watching and My List
        if (Prefs.embyRows && Emby.signedIn) launch {
            val got = withTimeoutOrNull(15_000) { try { Emby.rows() } catch (_: Exception) { null } }.orEmpty()
            if (got.isEmpty()) return@launch
            addFront(got)
        }
        // Trakt (your watchlist, picks for you), then TMDB's browsing rows: after Continue watching and My List
        if (Trakt.available && Trakt.rowsOn || Tmdb.enabled && Prefs.on("tmdb_rows", true)) launch {
            val trakt = withTimeoutOrNull(20_000) { try { Trakt.rows() } catch (_: Exception) { null } }.orEmpty()
            traktTitles = trakt.map { it.title }
            if (BuildConfig.DEBUG) android.util.Log.i("MarqueeTrakt", "home rows: " + trakt.joinToString(" | ") { "${it.title}:${it.items.firstOrNull()?.name}" })
            if (trakt.isNotEmpty()) addFront(trakt)
            if (!Prefs.on("tmdb_rows", true)) return@launch
            val tmdb = withTimeoutOrNull(25_000) { try { Tmdb.rows() } catch (_: Exception) { null } }.orEmpty()
            if (tmdb.isNotEmpty()) addFront(tmdb)
        }
        // Settings → Plugins: each turned-on plugin's rows, for its own page
        launch { loadPlugins(addons) }
        val catalogs = addons.filter { Prefs.catalogsOn(it.id) && !Plugins.owns(it) }.flatMap { it.homeCatalogs() }
            .filter { it.type == "movie" || it.type == "series" || it.type == "anime" }.take(Prefs.homeRows)
        // every catalog is asked at once; rows still appear in the add-ons' order
        val asked = catalogs.map { c ->
            c to async {
                withTimeoutOrNull(20_000) {
                    try {
                        Api.read(c.addon.url("catalog", c.type, c.id)) { j -> j.optJSONArray("metas").objects()
                            .map(Item::from).filter { it.id.isNotEmpty() && it.poster.isNotEmpty() }
                            .map { if (it.type.isEmpty()) it.copy(type = c.type) else it } }
                    } catch (_: Exception) { null }
                }
            }
        }
        for ((c, answer) in asked) {
            val items = answer.await() ?: continue
            if (items.isEmpty()) continue
            val kind = if (c.type == "anime" || c.addon.name.contains("anime", ignoreCase = true)) ANIME else c.type
            var title = "${c.name} ${if (kind == ANIME && c.type != "anime") "Anime" else typeName(c.type)}"
            if (allRows.any { it.title == title }) title = "$title · ${c.addon.name}"
            val row = Row(title, items, kind = kind)
            allRows.add(row)
            render()
            landFirst()
        }
        if (allRows.isEmpty()) status.text = if (Api.authKey == null) "Marquee comes empty. Add a channel playlist, your Jellyfin server, a Marquee server or a TMDB key in Settings, or sign in to Stremio there to use your add-ons."
            else "None of your add-ons had a catalog to show"
        splash?.done()
    }

    /**
     * The rows of each turned-on plugin (Up next, its shows), for its page in the side menu; never on Home.
     * Asked again each time Home comes back, so Up next moves on after an episode.
     */
    private suspend fun loadPlugins(addons: List<Addon>) {
        for (a in addons.filter { Plugins.owns(it) }) {
            val kind = Plugins.PAGE + Plugins.pluginOf(a)
            val got = a.homeCatalogs().mapNotNull { c ->
                val items = withTimeoutOrNull(20_000) {
                    try { Api.read(c.addon.url("catalog", c.type, c.id)) { j -> j.optJSONArray("metas").objects().map(::pluginCard) } } catch (_: Exception) { null }
                } ?: return@mapNotNull null
                // an episode row (Up next) is wide, with the episode's picture
                Row(c.name, items.map { it.first }, wide = items.isNotEmpty() && items.all { it.second }, kind = kind)
            }
            val at = allRows.indexOfFirst { it.kind == kind }
            allRows.removeAll { it.kind == kind }
            allRows.addAll(if (at < 0) allRows.size else at.coerceAtMost(allRows.size), got.filter { it.items.isNotEmpty() })
            render()
        }
    }

    /** A plugin's card, and whether it is an episode (landscape): "S2 E964  ·  Dec 1" under the show's name */
    private fun pluginCard(m: JSONObject): Pair<Item, Boolean> {
        val episode = m.optString("posterShape") == "landscape"
        val item = Item.from(m)
        if (!episode) return item to false
        val video = m.optJSONObject("behaviorHints")?.optString("defaultVideoId").orEmpty()
        val label = Regex("""^S\d+ E\d+""").find(item.description)?.value.orEmpty()
        val day = try {
            java.time.LocalDate.parse(item.year.take(10)).format(java.time.format.DateTimeFormatter.ofPattern("MMM d", java.util.Locale.US))
        } catch (_: Exception) { "" }
        return item.copy(videoId = video, subtitle = label, year = day) to true
    }

    /** Rows that go above the add-ons' rows: Emby, Trakt and TMDB, each set after the ones already placed */
    private val frontTitles = mutableSetOf<String>()
    /** Back on Home: Trakt's rows again, swapped in where the old ones were */
    private fun refreshTrakt() = lifecycleScope.launch {
        if (!loaded || !Trakt.available || !Trakt.rowsOn) return@launch
        val got = withTimeoutOrNull(20_000) { try { Trakt.rows() } catch (_: Exception) { null } } ?: return@launch
        fun sig(list: List<Row>) = list.joinToString("|") { r -> r.title + ":" + r.items.joinToString(",") { it.id } }
        val current = allRows.filter { it.title in traktTitles }
        if (sig(got) == sig(current)) return@launch
        val at = allRows.indexOfFirst { it.title in traktTitles }
        allRows.removeAll { it.title in traktTitles }
        frontTitles -= traktTitles.toSet()
        traktTitles = got.map { it.title }
        if (at < 0) { addFront(got); return@launch }
        allRows.addAll(at.coerceAtMost(allRows.size), got)
        frontTitles += traktTitles
        render()
    }

    override fun onPause() {
        super.onPause()
    }

    private fun addFront(got: List<Row>) {
        val fresh = got.filter { g -> allRows.none { it.title == g.title } }
        if (fresh.isEmpty()) return
        val at = allRows.indexOfLast { it.title == CONTINUE || it.title == MY_LIST_ROW || it.title == LIVE_ROW || it.title in frontTitles } + 1
        frontTitles += fresh.map { it.title }
        allRows.addAll(at, fresh)
        render()
        landFirst()
    }

    /** Set once the library was read (or could not be): until then the top rows are not placed from a partial one */
    private var libraryRead = false

    private suspend fun refreshLibrary() {
        val lib = try { Api.library() } catch (_: Exception) { libraryRead = true; placeLibraryRows(); return }
        Play.library = lib.associateBy { it.optString("_id") }.toMutableMap()
        libraryRead = true
        placeLibraryRows()
    }

    /** The channels watched most recently, for the Live TV row (Home only, never over Live TV) */
    private suspend fun refreshLive() {
        if (overLive) return
        liveCards = try { Live.recentCards(this) } catch (_: Exception) { return }
        placeLibraryRows()
    }

    /** Continue watching, the Live TV row right under it, and My List go first; they change only when what's in them changed */
    private fun placeLibraryRows() {
        if (!libraryRead) return
        val cw = Session.continueWatching(Play.library.values).takeIf { it.isNotEmpty() }?.let { Row(CONTINUE, it, wide = true) }
        val live = liveCards.takeIf { it.isNotEmpty() }?.let { Row(LIVE_ROW, it, wide = true, kind = Live.TYPE) }
        val mine = Session.watchlist(Play.library.values).takeIf { it.isNotEmpty() }?.let { Row(MY_LIST_ROW, it) }
        val wanted = (if (Prefs.continueFirst) listOf(cw, live, mine) else listOf(mine, cw, live)).filterNotNull()
        val current = allRows.filter { it.title == CONTINUE || it.title == MY_LIST_ROW || it.title == LIVE_ROW }
        fun sig(list: List<Row>) = list.joinToString("|") { r -> r.title + ":" + r.items.joinToString(",") { "${it.id}/${it.videoId}/${(it.progress * 100).toInt()}" } }
        if (sig(wanted) == sig(current)) return
        allRows.removeAll { it.title == CONTINUE || it.title == MY_LIST_ROW || it.title == LIVE_ROW }
        allRows.addAll(0, wanted)
        render()
        landFirst()
    }

    /**
     * Until the first key, the remote stays on the first card of the top row (Continue watching) with that
     * row at the top, however the rows load in or move (Bikram, 2026-11-30: Home opened on a lower row)
     */
    private fun landFirst() {
        if (rows.rows.isNotEmpty()) splash?.done()
        // never while the profile cards are up: Home's rows are hidden, but a card in them can still take the remote
        if (userMoved || rows.rows.isEmpty() || cards != null) return
        rowsView.postDelayed({ if (!userMoved && cards == null) focusRow(0) }, 150)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // the profile cards take the remote: Left, Right and OK move between and pick them, Back keeps the last profile
        if (cards != null) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP) pickProfile(Plugins.profile); return true }
            // unhandled (Left, Right): the window moves the focus between the cards
            return window.superDispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && !covered()) userMoved = true
        return super.dispatchKeyEvent(event)
    }

    private fun focusRow(index: Int) = focusCard(index, 0)


    private fun focusCard(row: Int, col: Int) = focusCard(rowsView, row, col)

    /** The hero follows the remote: the focused title's logo, meta, plot and art */
    private fun show(item: Item) = if (item.type == RowPlan.TYPE) hero.clear() else hero.show(item)

    /** Your pinned collections, newest pin first */
    private fun pinnedRow(): List<Row> = Collections.pinned().takeIf { it.isNotEmpty() }
        ?.let { listOf(Row(PINNED, it.map(Collections::marked), wide = true, kind = COLLECTIONS)) }.orEmpty()

    /** Keeps the focused row at the top, as Netflix does */
    companion object {
        const val CONTINUE = "Continue watching"
        const val MY_LIST_ROW = "My List"
        const val LIVE_ROW = "Live TV"
        const val PINNED = "Pinned collections"
        const val HOME = "home"
        const val SHOWS = "shows"
        const val MOVIES = "movies"
        const val ANIME = "anime"
        const val MY_LIST = "mylist"
        const val COLLECTIONS = "collections"
        const val KEEP_GOING = "Keep going"
    }
}
