package com.notdxbi.dxbi.tv.marquee

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.notdxbi.dxbi.tv.BuildConfig
import com.notdxbi.dxbi.tv.BuildConfigVersion
import com.nuvio.tv.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings, as mocked: sections on the left, the chosen section's rows on the right.
 * Up and Down move; Right goes into the rows; Left and Right change a value there; OK toggles or
 * opens; Back (or Left on a row with nothing to change) returns to the sections.
 * Everything is kept on the TV in the "marquee" preferences ([Prefs]).
 */
open class SettingsActivity : PageActivity() {
    override val area = "settings"
    override val pageBackground: Int get() = if (overLive) Ui.OVER_LIVE else Ui.BG

    /** Opened from Live TV's side menu (LiveSettingsActivity): see-through, the channel keeps playing behind */
    protected open val overLive = false

    /** One row of a section */
    private sealed class Row(val title: String, val desc: String = "") {
        class Head(t: String) : Row(t)
        class Opt(t: String, d: String, val key: String, val options: List<String>, val default: Int, val after: () -> Unit = {}) : Row(t, d)
        class Sw(t: String, d: String, val key: String, val default: Boolean, val after: () -> Unit = {}) : Row(t, d)
        class Chips(t: String, d: String, val options: List<String>, val get: (Int) -> Boolean, val put: (Int, Boolean) -> Unit) : Row(t, d)
        class Info(t: String, d: String, val value: () -> String) : Row(t, d)
        class Action(t: String, d: String, val button: String, val run: (Row) -> Unit) : Row(t, d)
        /** Shown so the page matches the plan, but not working yet */
        class Soon(t: String, d: String) : Row(t, d)
        class AddonLine(val addon: Addon) : Row(addon.name)
        class Meter : Row("")
    }

    private class Section(val name: String, val icon: Int, val lede: String, val rows: () -> List<Row>)

    private lateinit var rail: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var ledeView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var list: LinearLayout
    private val railItems = mutableListOf<LinearLayout>()
    private var current = 0
    private var rows: List<Row> = emptyList()
    /** The views of [rows], same order (null for rows the remote skips) */
    private val rowViews = mutableListOf<View?>()
    /** In a chips row or an add-on line: which chip or switch the remote is on */
    private var cell = 0
    private var inRows = false
    /** Settings → Add-ons: the add-on picked up with OK on its number, moved with Up and Down until OK or Back drops it */
    private var moving: String? = null
    /** While a section's rows are rebuilt, focus passes through the rail for a moment: ignore that */
    private var rebuilding = false

    private val sections by lazy { listOf(
        Section("Playback", R.drawable.ic_mq_play, "How far ahead Marquee loads, and what happens between episodes.") { listOf(
            Row.Head("Buffer"),
            Row.Opt("Load ahead", "Stop filling at whichever limit comes first", "buf_sec", Prefs.LOAD_AHEAD.map { "$it s" }, 1) { refreshMeter() },
            Row.Opt("Memory cap", "", "buf_mb", Prefs.MEMORY_CAP.map { "$it MB" }, 1) { refreshMeter() },
            Row.Meter(),
            Row.Opt("Start playing after", "Seconds loaded before the picture starts", "buf_start", Prefs.START_AFTER.map { "$it s" }, 0),
            Row.Head("Timeline"),
            Row.Chips("Scrub steps", "A press of Left or Right moves the smallest one on; holding the key moves up to the next every 1.5 s", listOf("5 s", "10 s", "30 s", "1 min", "2 min"),
                { i -> Prefs.SCRUB_STEPS[i] in Prefs.scrubSteps },
                { i, on -> Prefs.setScrubStep(Prefs.SCRUB_STEPS[i], on) }),
            Row.Head("Episodes"),
            Row.Sw("Autoplay next episode", "A countdown on the last 30 s of the credits", "autoplay", true),
            Row.Soon("Skip intros", "Needs intro times for each episode: coming in a later release"),
            Row.Opt("Stop after", "Ask \"Still watching?\" after this many episodes with no button press", "still", listOf("Never", "2 episodes", "3 episodes", "5 episodes"), 2),
            Row.Opt("Resume where I left off", "", "resume", listOf("Always", "Ask", "Never"), 0),
        ) },
        Section("Sources", R.drawable.ic_mq_search, "Limits Marquee applies on the TV after the add-ons answer. Your add-ons are not changed.") { listOf(
            Row.Head("Defaults for the Filter button"),
            Row.Opt("Resolution", "", "src_res", listOf("All", "4K", "1080p"), 0),
            Row.Chips("Must have", "A source needs every one that is on", listOf("DV", "Atmos", "Instant"),
                { i -> listOf("DV", "Atmos", "Instant")[i] in Prefs.defaultMust },
                { i, on -> val n = listOf("DV", "Atmos", "Instant")[i]; Prefs.setSet("src_must", Prefs.defaultMust.let { if (on) it + n else it - n }) }),
            Row.Head("Limits"),
            Row.Opt("Sources per resolution", "The best ones by the ranking; the rest stay behind \"More\"", "src_per_res", listOf("3", "5", "10", "All"), 1),
            Row.Opt("Largest 4K file", "Bigger files go to the end of the list (under More), never hidden", "src_max4k_v2", Prefs.MAX_4K.map { if (it == 0) "No limit" else "$it GB" }, 6),
            Row.Opt("Largest 1080p file", "Bigger files go to the end of the list (under More), never hidden", "src_max1080", Prefs.MAX_1080.map { if (it == 0) "No limit" else "$it GB" }, 2),
            *(if (BuildConfig.PLAY) emptyArray() else arrayOf<Row>(Row.Sw("Hide CAM, TS and screeners", "", "src_hide_cam", true))),
            Row.Sw("Hide 720p when 1080p exists", "", "src_hide_720", true),
            Row.Sw("Instant sources first", "Within the same picture and sound", "src_instant_first", true),
        ) },
        Section("Add-ons", R.drawable.ic_mq_add, "Your Stremio account's add-ons. Switches change Marquee only. Sources rank by resolution, then this order: OK on a number moves it.") {
            // the add-ons that give sources first, in their order (Settings → Add-ons order), then the rest as the account lists them
            val ordered = Prefs.addonOrder(Session.addons)
            listOf<Row>(Row.Head("Add-on")) + (ordered + (Session.addons - ordered.toSet())).map { Row.AddonLine(it) }
                .ifEmpty { listOf(Row.Info("Loading your add-ons…", "") { "" }) }
        },
        Section("Home & categories", R.drawable.ic_mq_home, "What you see on Home and in the side menu.") { listOf(
            Row.Head("Side menu"),
            Row.Chips("Pages", "Shown in the side menu. Anime also brings its rows to Home", listOf("Movies", "Shows", "Anime", "My List"),
                { i -> Prefs.on(PAGE_KEYS[i], i != 2) }, { i, on -> Prefs.setOn(PAGE_KEYS[i], on); render() }),
            Row.Head("Home rows"),
            Row.Sw("Continue watching first", "", "cw_first", true),
            Row.Opt("Rows on Home", "Fewer rows load faster and use less memory", "home_rows", Prefs.HOME_ROWS.map { "$it" }, 1),
            Row.Soon("Arrange rows", "Move, hide or show each catalog row: coming in a later release"),
            Row.Sw("Hide what I've watched", "In catalog rows (not in My List)", "hide_watched", false),
            Row.Soon("Play the trailer in the banner", "Coming in a later release"),
        ) },
        Section("Ratings", R.drawable.ic_mq_bookmark, "Scores under posters and on the title page.") { listOf(
            Row.Head("Show"),
            Row.Sw("IMDb", "From Cinemeta, no key needed", "r_imdb", true),
            Row.Sw("Rotten Tomatoes", "Critics score, from OMDb", "r_rt", true),
            Row.Sw("Metacritic", "From OMDb, same key", "r_mc", true),
            Row.Opt("Under posters show", "", "r_under", listOf("IMDb", "Rotten Tomatoes"), 0),
            Row.Head("OMDb key"),
            Row.Action("Key", if (MarqueeServer.has("omdb")) "Your Marquee server has one: this key is only used without it" else "Free at omdbapi.com · stored on this TV only", "Enter key") { askKey(it) },
            Row.Opt("Keep scores for", "Saves lookups: most rows reuse the cache", "r_cache", Prefs.CACHE_DAYS.map { if (it == 1) "1 day" else "$it days" }, 1),
        ) },
        Section("Audio & subtitles", R.drawable.ic_mq_tv, "Defaults for every title. The player's menu changes them for one film.") { listOf(
            Row.Head("Audio"),
            Row.Opt("Audio language", "", "a_lang", listOf("English", "Original", "Hindi", "Spanish"), 0),
            Row.Sw("Convert TrueHD", "On: decoded and sent as Dolby Digital 5.1, for TVs that won't pass TrueHD to the soundbar (Sony). Off: sent as it is, for a Fire TV and a soundbar that plays TrueHD", "conv_truehd", true),
            Row.Sw("Convert DTS", "On: DTS and DTS-HD decoded and sent as Dolby Digital 5.1, for soundbars that can't play DTS (Bose). Off: sent as it is, for soundbars that play DTS", "conv_dts", true),
            Row.Opt("Sound output", "Always: stereo becomes Dolby Digital too, so the TV never switches its HDMI sound (the switch can leave the Bravia silent)", "sound_out", listOf("Auto", "Always Dolby Digital"), 0),
            Row.Sw("Night mode", "Quieter explosions, louder voices (on sound the TV mixes, not on Dolby sent as is)", "night", false),
            Row.Head("Subtitles"),
            Row.Opt("Subtitles", "", "subs", listOf("Off", "Forced only", "Always"), 1),
            Row.Opt("Subtitle language", "", "sub_lang", listOf("English", "Hindi", "Spanish"), 0),
            Row.Sw("In the file first", "A subtitle track inside the video starts before an add-on's: it's timed to this exact release", "sub_file_first", true),
            Row.Sw("SDH first", "Subtitles that also describe sounds and music (for the hard of hearing) start before plain ones", "sub_sdh_first", true),
            Row.Opt("Size", "", "sub_size", listOf("Small", "Medium", "Large"), 0),
            Row.Opt("Background", "", "sub_bg", listOf("Shadow", "Box"), 0),
            Row.Head("Picture"),
            Row.Sw("Match frame rate", "Switches the TV to 24p for films, where it can", "match_fps", true),
        ) },
        Section("Local library", R.drawable.ic_mq_movie, "Your own server, shown beside the add-ons.") { listOf(
            Row.Info("Media server", "Jellyfin") { Emby.server.removePrefix("http://").ifEmpty { "Not set: sign in to add it" } },
            if (Emby.signedIn) Row.Action("${Emby.serverName} account", "Signed in as ${Emby.userName} · stored on this TV only", "Sign out") { embySignOut() }
            else Row.Action("Media server account", "Sign in to Jellyfin to list your copies as sources and show their rows", "Sign in") { embySignIn() },
            Row.Sw("Show ${Emby.serverName} rows on Home", "Recently added movies and shows", "emby_rows", true),
            Row.Opt("Prefer my copy", "Put your own file first: when its resolution and picture match the best source, or always", "emby_prefer", listOf("Off", "When as good", "Always"), 1),
            Row.Head("Marquee server"),
            Row.Action("Server address", MarqueeServer.address.removePrefix("https://").removePrefix("http://").let { a ->
                if (a.isEmpty()) "Not set · your own Marquee server adds preview pictures to streams" else "$a · preview pictures for streams"
            }, if (MarqueeServer.connected) "Change" else "Add") {
                pasteKey("Marquee server", "server_url", "Your Marquee server's address, such as https://my-server.local:8098. Marquee checks that it answers before saving it.") { u ->
                    MarqueeServer.test(u)
                }
            },
            // (the Play build has no Download button)
            *(if (BuildConfig.PLAY || !MarqueeServer.connected) emptyArray() else arrayOf<Row>(
                Row.Info("Downloads", "Through Radarr on your Marquee server: films your library doesn't have get a Download button") {
                    if (MarqueeServer.has("radarr")) "On" else "Off · set up Radarr on the server's Settings page"
                },
            )),
            *pluginRows().toTypedArray(),
            Row.Head("Live TV"),
            Row.Action("Channel playlist", Prefs.text("live_playlist").ifEmpty { BuildConfig.LIVE_PLAYLIST }.ifEmpty { "None · paste an M3U address to fill Live TV" }, "Paste") {
                pasteKey("Channel playlist", "live_playlist", "The address of an M3U channel playlist (http or https). Live TV lists its channels.") { u ->
                    if (!u.startsWith("http://") && !u.startsWith("https://")) "That isn't an http or https address" else null
                }
            },
            Row.Action("Channel guide", Prefs.text("live_epg").ifEmpty { BuildConfig.LIVE_EPG }.ifEmpty { "None · paste an XMLTV address for what's on" }, "Paste") {
                pasteKey("Channel guide", "live_epg", "The address of an XMLTV guide (.xml or .xml.gz) for the playlist's channels.") { u ->
                    if (!u.startsWith("http://") && !u.startsWith("https://")) "That isn't an http or https address" else null
                }
            },
        ) },
        Section("Trakt & TMDB", R.drawable.ic_mq_discover, "What to watch next: your Trakt lists, and TMDB's browsing rows.") { listOfNotNull(
            Row.Head("Trakt"),
            Row.Action("Trakt app", if (Trakt.available) masked(Trakt.clientId, "") else "Not set up · add your own Trakt app's Client ID and secret", if (Trakt.available) "Change" else "Set up") { traktApp() },
            // each profile signs in to its own Trakt account, once on each TV
            if (Trakt.available) Row.Action("Trakt account", "${Plugins.profileLabel(Plugins.profile)}'s account on this TV · " +
                Trakt.userName.ifEmpty { "not signed in" }, if (Trakt.userName.isEmpty()) "Sign in" else "Sign out") { if (Trakt.userName.isEmpty()) traktSignIn() else { Trakt.signOut(); render() } } else null,
            if (Trakt.available) Row.Sw("Show Trakt rows on Home", "Watchlist, Recommended and Trending from your Trakt account", "trakt_rows", true) else null,
            Row.Head("TMDB"),
            Row.Action("TMDB key", health("tmdb_key") { Tmdb.test(it) } ?: masked(Prefs.text("tmdb_key"), "Free at themoviedb.org > Settings > API · paste it from the Google TV app"), "Paste") {
                pasteKey("TMDB key", "tmdb_key", "Your TMDB API Key (32 characters) or API Read Access Token. Paste it with the Google TV app's keyboard on your phone. Marquee tests it before saving it.") { k -> Tmdb.test(k) }
            },
            if (Tmdb.enabled) Row.Sw("Browse rows on Home", "Trending, top rated, the best of each genre, and season trailers", "tmdb_rows", true) else null,
        ) },
        Section("Account & app", R.drawable.ic_mq_settings, "") { listOf(
            if (Api.authKey == null) Row.Action("Stremio account", "Not signed in: sign in to use your add-ons", "Sign in") { startActivity(Intent(this, LoginActivity::class.java)) }
            else Row.Action("Stremio account", "Signed in on this TV", "Sign out") { signOut() },
            *profileRows().toTypedArray(),
            Row.Opt("Screensaver", "Dim the screen when paused", "screensaver", listOf("Off", "5 min", "10 min"), 1),
            Row.Sw("Stream stats overlay", "Open Stream stats when a video starts (also on the player's Info button)", "stats_overlay", false),
            Row.Soon("Send log", "For a bug report: coming in a later release"),
            Row.Info("Version", "") { "Marquee ${BuildConfigVersion.name(this)}" },
        ) },
    ) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        lifecycleScope.launch { val shared = Household.pull(); if (Trakt.refresh() || shared) render() }
        lifecycleScope.launch { loadPlugins() }
        // a browse page: the side menu's icons on the left, Settings' own sections beside them (mock: Settings is reached from the menu, Back opens it)
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(Ui.RAIL), 0, 0, 0) }
        rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(Ui.EDGE - Ui.RAIL - 12), dp(28), dp(14), dp(20))
            setBackgroundColor(if (overLive) Ui.SETTINGS_RAIL_LIVE else Ui.SETTINGS_RAIL)
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(dp(8), 0, 0, dp(18)) }
        brand.addView(label("Settings", 22f, bold = true))
        brand.addView(label("Marquee ${BuildConfigVersion.name(this)}", 11f, Ui.MUTED).apply { setPadding(dp(8), 0, 0, dp(3)) })
        rail.addView(brand)
        sections.forEachIndexed { i, s -> rail.addView(railItem(i, s)) }
        root.addView(rail, LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.MATCH_PARENT))

        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(32), dp(28), dp(32), 0) }
        titleView = label("", 26f, bold = true)
        ledeView = label("", 12f, Ui.MUTED, lines = 2, reserve = true)
        panel.addView(titleView)
        panel.addView(ledeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(14) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(48)); clipToPadding = false }
        scroll = vScroll(this, list).apply { isFocusable = false; clipToPadding = false }
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(panel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setFrame(root)
        // the zones (nav-spec.md): the section names beside their rows; both step on their own
        val sections = zone("sections", rail) {
            step = { f, dir, _ -> stepKeys(f, dir) }
            right = Exit.Do { enterRows() }
            entry = { railItems.getOrNull(current) }
        }
        val options = zone("options", list) {
            step = { f, dir, _ -> stepKeys(f, dir) }
            left = Exit.Do { if (!drop()) toRail() }
            back = Exit.Do { if (!drop()) toRail() }
        }
        zones(sections, sections, options)
        show(0)
        railItems[0].requestFocus()
        // the add-ons are read again when Settings opened before Home loaded them
        if (Session.addons.isEmpty()) lifecycleScope.launch { Session.ensureAddons(); if (current == 2) render() }
    }

    /** Back: from a section's rows to its name; from the names, the side menu (then "Press Back again to exit") */


    private fun railItem(i: Int, s: Section): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isFocusable = true
        isClickable = true
        contentDescription = s.name
        val ic = ImageView(context).apply { setImageResource(s.icon) }
        addView(ic, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
        val t = context.label(s.name, 15f, bold = true)
        addView(t)
        setOnFocusChangeListener { _, has -> if (rebuilding) return@setOnFocusChangeListener; if (has) { inRows = false; if (current != i) show(i) }; paintRail() }
        setOnClickListener { enterRows() }
        railItems.add(this)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) }
    }

    private fun paintRail() {
        railItems.forEachIndexed { i, item ->
            val focused = item.isFocused
            val here = i == current
            item.background = when {
                focused -> round(Color.WHITE, 8, this, 2, Ui.ACCENT)
                here -> round(Ui.SURFACE, 8, this)
                else -> null
            }
            val fg = if (focused) Ui.BG else if (here) Ui.TEXT else Ui.MUTED
            (item.getChildAt(0) as ImageView).imageTintList = android.content.res.ColorStateList.valueOf(fg)
            (item.getChildAt(1) as TextView).setTextColor(fg)
        }
    }

    private fun show(i: Int) {
        current = i
        moving = null
        titleView.text = sections[i].name
        ledeView.text = sections[i].lede
        ledeView.visibility = if (sections[i].lede.isEmpty()) View.GONE else View.VISIBLE
        render()
        scroll.scrollTo(0, 0)
        paintRail()
    }

    /** Builds the section's rows again (after a change that alters them), keeping the remote's place */
    private fun render() {
        val focusedIndex = rowViews.indexOfFirst { it?.isFocused == true }
        val stay = inRows && focusedIndex >= 0
        rebuilding = stay
        rows = sections[current].rows()
        // debug: what the Trakt rows say and which users this TV knows, for tools/screens/tests/trakt-app.sh
        if (BuildConfig.DEBUG) sections.firstOrNull { it.name == "Trakt & TMDB" }?.let { s -> android.util.Log.i("MarqueeTrakt", "settings: " +
            s.rows().filter { it.title.startsWith("Trakt") }.joinToString(" | ") { "${it.title}=${it.desc}" } + " | profiles=" + (listOf("") + Plugins.profiles).joinToString(",") { Plugins.profileLabel(it) }) }
        if (BuildConfig.DEBUG && rows.any { it is Row.AddonLine }) android.util.Log.i("MarqueeOrder", "rows: " + rows.filterIsInstance<Row.AddonLine>().joinToString(" | ") { r ->
            val n = Prefs.addonOrder(Session.addons).indexOfFirst { it.id == r.addon.id }
            "${if (n >= 0) "${n + 1}" else "·"} ${r.addon.name}${if (moving == r.addon.id) " (moving)" else ""}" })
        list.removeAllViews()
        rowViews.clear()
        if (rows.any { it is Row.AddonLine }) list.addView(addonHeader())
        for (r in rows) {
            val v = viewFor(r)
            rowViews.add(if (r is Row.Head || r is Row.Meter) null else v)
            if (r is Row.Head && rows.any { it is Row.AddonLine }) continue
            list.addView(v)
        }
        if (stay) {
            val keep = cell
            // an add-on being moved keeps the remote on it at its new place
            val movedAt = moving?.let { id -> rows.indexOfFirst { it is Row.AddonLine && it.addon.id == id } }?.takeIf { it >= 0 }
            (rowViews.getOrNull(movedAt ?: focusedIndex) ?: rowViews.lastOrNull { it != null })?.requestFocus()
            cell = keep
            inRows = true
        }
        rebuilding = false
    }

    private fun addonHeader(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(14), 0, dp(14), dp(6))
        addView(View(context), LinearLayout.LayoutParams(dp(NUM), 1))
        addView(label("Add-on (sources in this order)", 11f, Ui.MUTED), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(label("Home catalogs", 11f, Ui.MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(COL), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(label("Sources & subtitles", 11f, Ui.MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(COL), ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // ---- Rows ----
    private fun rowBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(10))
        isFocusable = true
        isClickable = true
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(Ui.SURFACE_2, 8, this@SettingsActivity, 2, Ui.ACCENT))
            addState(intArrayOf(), round(Ui.SURFACE, 8, this@SettingsActivity))
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) }
        setOnFocusChangeListener { v, has -> if (has) { inRows = true; cell = cell.coerceAtLeast(0); paintCells(v) } else paintCells(v) }
    }

    private fun words(box: LinearLayout, title: String, desc: String, dim: Boolean = false) {
        val w = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        w.addView(label(title, 14f, if (dim) Ui.MUTED else Ui.TEXT, bold = true))
        if (desc.isNotEmpty()) w.addView(label(desc, 11f, Ui.MUTED, lines = 2).apply { setPadding(0, dp(3), 0, 0) })
        box.addView(w, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun valueText(text: String, color: Int = Ui.PEACH) = label(text, 13f, color, bold = true).apply {
        setPadding(dp(12), dp(5), dp(12), dp(5))
        background = round(Ui.BG, 14, this@SettingsActivity)
    }

    private fun viewFor(r: Row): View = when (r) {
        is Row.Head -> label(r.title.uppercase(), 11f, Ui.PEACH, bold = true).apply { letterSpacing = 0.08f; setPadding(dp(4), dp(12), 0, dp(6)) }
        is Row.Opt -> rowBox().apply {
            words(this, r.title, r.desc.ifEmpty { if (r.key == "buf_mb") capNote() else "" })
            val i = Prefs.choice(r.key, r.default).coerceIn(0, r.options.size - 1)
            addView(label("‹", 18f, Ui.ACCENT, bold = true).apply { tag = "arrow"; setPadding(0, 0, dp(8), 0) })
            addView(valueText(r.options[i], if (r.key == "buf_mb" && Prefs.MEMORY_CAP[i] >= 256) Ui.WARN else Ui.PEACH))
            addView(label("›", 18f, Ui.ACCENT, bold = true).apply { tag = "arrow"; setPadding(dp(8), 0, 0, 0) })
            setOnClickListener { change(r, +1) }
        }
        is Row.Sw -> rowBox().apply {
            words(this, r.title, r.desc)
            addView(switchView(Prefs.on(r.key, r.default)))
            setOnClickListener { Prefs.setOn(r.key, !Prefs.on(r.key, r.default)); r.after(); render() }
        }
        is Row.Chips -> rowBox().apply {
            words(this, r.title, r.desc)
            val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; tag = "cells" }
            r.options.forEachIndexed { i, o ->
                val on = r.get(i)
                chips.addView(label(o, 12f, if (on) Ui.BG else Ui.MUTED, bold = true).apply {
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = round(if (on) Ui.PEACH else Ui.BG, 5, this@SettingsActivity, 1, if (on) Ui.PEACH else Ui.TAG)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
            }
            addView(chips)
            setOnClickListener { r.put(cell, !r.get(cell)); render() }
        }
        is Row.Info -> rowBox().apply {
            words(this, r.title, r.desc)
            addView(label(r.value(), 13f, Ui.MUTED, bold = true))
        }
        is Row.Action -> rowBox().apply {
            words(this, r.title, if (r.title == "Key") keyNote() else r.desc)
            addView(valueText(r.button, Ui.ACCENT))
            setOnClickListener { r.run(r) }
        }
        is Row.Soon -> rowBox().apply {
            words(this, r.title, r.desc, dim = true)
            addView(soonChip())
        }
        is Row.AddonLine -> rowBox().apply {
            val a = r.addon
            val rank = Prefs.addonOrder(Session.addons).indexOfFirst { it.id == a.id }
            val lifted = moving == a.id
            // the number: the add-on's place in the order (only add-ons that give sources have one)
            addView(label(if (rank >= 0) "${rank + 1}" else "·", 12f, if (lifted) Ui.BG else Ui.PEACH, bold = true).apply {
                tag = "num"
                gravity = Gravity.CENTER
                background = round(if (lifted) Ui.ACCENT else Ui.BG, 12, this@SettingsActivity)
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(NUM - 24) })
            words(this, a.name, if (lifted) "▲ ▼ to move · OK to drop" else addonNote(a))
            if (lifted) background = round(Ui.SURFACE_2, 8, this@SettingsActivity, 2, Ui.ACCENT)
            val cells = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; tag = "cells" }
            cells.addView(cellView(if (a.homeCatalogs().isEmpty()) null else Prefs.catalogsOn(a.id)), LinearLayout.LayoutParams(dp(COL), ViewGroup.LayoutParams.WRAP_CONTENT))
            cells.addView(cellView(if (!hasSources(a)) null else Prefs.streamsOn(a.id)), LinearLayout.LayoutParams(dp(COL), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(cells)
            setOnClickListener {
                if (moving != null) { drop(); return@setOnClickListener }
                if (cell == 0 && rank >= 0) moving = a.id
                if (cell == 1 && a.homeCatalogs().isNotEmpty()) Prefs.setCatalogs(a.id, !Prefs.catalogsOn(a.id))
                if (cell == 2 && hasSources(a)) Prefs.setStreams(a.id, !Prefs.streamsOn(a.id))
                render()
            }
        }
        is Row.Meter -> meterView()
    }

    private fun hasSources(a: Addon) = listOf("stream", "subtitles").any { res -> a.manifest.optJSONArray("resources")?.let { arr ->
        (0 until arr.length()).any { val x = arr.opt(it); (x as? String ?: (x as? org.json.JSONObject)?.optString("name")) == res } } == true }

    private fun addonNote(a: Addon): String = listOfNotNull(
        "Catalogs".takeIf { a.homeCatalogs().isNotEmpty() },
        "Sources".takeIf { a.supportsAny("stream") },
        "Subtitles".takeIf { a.supportsAny("subtitles") },
        "Details".takeIf { a.supportsAny("meta") },
    ).joinToString(", ").ifEmpty { a.manifest.optString("description").take(60) }

    private fun Addon.supportsAny(res: String) = manifest.optJSONArray("resources")?.let { arr ->
        (0 until arr.length()).any { val x = arr.opt(it); (x as? String ?: (x as? org.json.JSONObject)?.optString("name")) == res } } == true

    private fun switchView(on: Boolean): View = FrameLayout(this).apply {
        background = round(if (on) Ui.ACCENT else Ui.SWITCH_OFF, 12, this@SettingsActivity)
        addView(View(context).apply { background = round(if (on) Color.WHITE else Ui.KNOB_OFF, 9, this@SettingsActivity) },
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER_VERTICAL or if (on) Gravity.END else Gravity.START).apply { marginStart = dp(3); marginEnd = dp(3) })
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(24))
    }

    private fun cellView(on: Boolean?): View = FrameLayout(this).apply {
        if (on == null) addView(label("—", 14f, Ui.DASH).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        else addView(switchView(on).apply { layoutParams = FrameLayout.LayoutParams(dp(42), dp(24), Gravity.CENTER) })
        setPadding(0, dp(3), 0, dp(3))
    }

    /** The remote's cell in a chips row or an add-on line gets a ring (an add-on line's number is its cell 0) */
    private fun paintCells(row: View) {
        val cells = row.findViewWithTag<LinearLayout>("cells") ?: return
        val num = row.findViewWithTag<View>("num")
        val first = if (num != null) 1 else 0
        num?.foreground = if (row.isFocused && cell == 0 && moving == null) round(Color.TRANSPARENT, 12, this, 2, Color.WHITE) else null
        for (i in 0 until cells.childCount) {
            val c = cells.getChildAt(i)
            c.foreground = if (row.isFocused && i + first == cell) round(Color.TRANSPARENT, 6, this, 2, Color.WHITE) else null
        }
    }

    /** Drops the add-on being moved where it is (its order was saved at each step); false when none was */
    private fun drop(): Boolean {
        if (moving == null) return false
        moving = null
        render()
        return true
    }

    /** Moves the picked-up add-on one place up ([by] -1) or down (+1) in the order, and saves it */
    private fun move(by: Int) {
        val id = moving ?: return
        val order = Prefs.addonOrder(Session.addons).toMutableList()
        val at = order.indexOfFirst { it.id == id }
        val to = at + by
        if (at < 0 || to !in order.indices) return
        order.add(to, order.removeAt(at))
        Prefs.setAddonOrder(order)
        if (BuildConfig.DEBUG) android.util.Log.i("MarqueeOrder", "order: ${order.joinToString(",") { it.id }}")
        render()
    }

    // ---- Buffer memory ----
    private fun freeMb(): Long {
        val info = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return info.availMem / 1_048_576
    }

    private fun capNote(): String {
        val mb = Prefs.memoryCapMb
        return if (mb >= 256) "Risky on the Bravia: it may close other apps or Marquee itself" else "A 100 Mbps remux fills $mb MB in about ${(mb / 12.5).toInt()} s"
    }

    private fun meterView(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        tag = "meter"
        setPadding(dp(14), dp(2), dp(14), dp(10))
        fillMeter(this)
    }

    private fun fillMeter(box: LinearLayout) {
        box.removeAllViews()
        val free = freeMb().coerceAtLeast(1)
        val cap = Prefs.memoryCapMb
        val risky = cap >= 256
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = round(Ui.BG, 4, this@SettingsActivity); clipToOutline = true }
        val share = (cap.toFloat() / free).coerceIn(0.02f, 1f)
        bar.addView(View(this).apply { background = round(if (risky) Ui.WARN else Ui.ACCENT, 4, this@SettingsActivity) }, LinearLayout.LayoutParams(0, dp(8), share))
        bar.addView(View(this), LinearLayout.LayoutParams(0, dp(8), 1f - share))
        box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)))
        val webS = minOf(Prefs.loadAheadS, cap) // an 8 Mbps file is 1 MB a second
        box.addView(label("Buffer up to $cap MB of the $free MB the TV has free now · remux ≈ ${(cap / 12.5).toInt()} s ahead · 8 Mbps web file: ${webS} s",
            11f, if (cap > free) Ui.WARN else Ui.MUTED, lines = 2).apply { setPadding(0, dp(5), 0, 0) })
    }

    private fun refreshMeter() { list.findViewWithTag<LinearLayout>("meter")?.let { fillMeter(it) } }

    // ---- Changing values ----
    private fun change(r: Row.Opt, by: Int) {
        val now = Prefs.choice(r.key, r.default).coerceIn(0, r.options.size - 1)
        val next = (now + by).coerceIn(0, r.options.size - 1)
        if (next == now) return
        Prefs.setChoice(r.key, next)
        r.after()
        render()
    }

    private fun enterRows() {
        val first = rowViews.indexOfFirst { it != null }
        if (first < 0) return
        cell = 0
        rowViews[first]?.requestFocus()
    }

    private fun toRail() {
        inRows = false
        railItems[current].requestFocus()
    }

    /** The section names and the rows step on their own (a row's ◀ ▶ change its value); false: the zone's exit */
    private fun stepKeys(f: View, dir: Int): Boolean? {
        val code = when (dir) {
            View.FOCUS_UP -> KeyEvent.KEYCODE_DPAD_UP
            View.FOCUS_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            View.FOCUS_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            else -> KeyEvent.KEYCODE_DPAD_RIGHT
        }
        val railIndex = railItems.indexOf(f)
        if (railIndex >= 0) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> railItems.getOrNull(railIndex - 1)?.requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> railItems.getOrNull(railIndex + 1)?.requestFocus()
                else -> return false
            }
            return true
        }
        val i = rowViews.indexOf(f)
        if (i < 0) return null
        val r = rows[i]
        // an add-on picked up: Up and Down move it, Left and Right do nothing
        if (moving != null && r is Row.AddonLine) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> move(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> move(+1)
            }
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> (i - 1 downTo 0).firstOrNull { rowViews[it] != null }?.let { cell = 0; rowViews[it]?.requestFocus() }
                ?: scroll.smoothScrollTo(0, 0)
            KeyEvent.KEYCODE_DPAD_DOWN -> (i + 1 until rowViews.size).firstOrNull { rowViews[it] != null }?.let { cell = 0; rowViews[it]?.requestFocus() }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val by = if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                // ◀ past a row's first value is the zone's edge: back to the section names
                val edge = when (r) {
                    is Row.Opt -> if (by < 0 && Prefs.choice(r.key, r.default) <= 0) true else { change(r, by); false }
                    is Row.Sw -> { val want = by > 0; if (Prefs.on(r.key, r.default) != want) { Prefs.setOn(r.key, want); r.after(); render(); false } else by < 0 }
                    is Row.Chips -> { val n = cell + by; if (n in r.options.indices) { cell = n; paintCells(f); false } else n < 0 }
                    is Row.AddonLine -> { val n = cell + by; if (n in 0..2) { cell = n; paintCells(f); false } else n < 0 }
                    else -> by < 0
                }
                if (edge) return false
            }
            else -> return false
        }
        return true
    }

    // ---- Actions ----
    private fun keyNote(): String {
        val k = Prefs.omdbKey
        val test = Prefs.text("omdb_test")
        return if (k.isEmpty()) "Free at omdbapi.com · stored on this TV only" else "${k.take(2)}••••${k.takeLast(2)} · ${test.ifEmpty { "saved" }}"
    }

    private fun askKey(row: Row) {
        val input = EditText(this).apply {
            setText(Prefs.omdbKey)
            hint = "OMDb API key (8 letters and digits)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle("OMDb key")
            .setMessage("Get a free key at omdbapi.com/apikey.aspx (it comes by email), then type it here. Marquee tests it with one lookup before saving it.")
            .setView(box)
            .setPositiveButton("Save") { _, _ -> testKey(input.text.toString().trim()) }
            .setNeutralButton("Remove") { _, _ -> Prefs.omdbKey = ""; Prefs.setText("omdb_test", ""); Omdb.clear(this); render() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun testKey(key: String) {
        if (key.isEmpty()) return
        Toast.makeText(this, "Testing the key…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            when (val r = Omdb.test(key)) {
                is Omdb.Test.Works -> {
                    Prefs.omdbKey = key
                    val note = "Key works" + (r.rt?.let { " · Rotten Tomatoes $it" } ?: "")
                    Prefs.setText("omdb_test", note)
                    Toast.makeText(this@SettingsActivity, note, Toast.LENGTH_LONG).show()
                }
                is Omdb.Test.Rejected -> Toast.makeText(this@SettingsActivity, "OMDb rejected this key (${r.why}). Nothing was saved.", Toast.LENGTH_LONG).show()
                is Omdb.Test.Unreachable -> Toast.makeText(this@SettingsActivity, "Couldn't reach OMDb (${r.why}). Nothing was saved.", Toast.LENGTH_LONG).show()
            }
            render()
        }
    }

    // ---- Plugins and profiles (shown only when the Marquee server has plugins: otherwise Settings is as before) ----
    /** The server's plugins, and whether each turned-on one is signed in */
    private var plugins: List<Plugins.Info> = emptyList()
    private val pluginSigned = HashMap<String, Pair<Boolean, String>>()

    private suspend fun loadPlugins() {
        plugins = Plugins.list()
        for (p in plugins) if (Plugins.isOn(p.id) && p.signIn) pluginSigned[p.id] = Plugins.signedIn(p.id)
        if (plugins.isNotEmpty() || Plugins.profile.isNotEmpty()) render()
    }

    /** Settings → Local library → Plugins: each plugin on or off, and its sign-in */
    private fun pluginRows(): List<Row> {
        if (plugins.isEmpty()) return emptyList()
        val out = mutableListOf<Row>(Row.Head("Plugins"))
        for (p in plugins) {
            val on = Plugins.isOn(p.id)
            val state = when {
                !p.up -> "Not answering on the server"
                !on -> "Off · its rows get their own page in the side menu"
                !p.signIn -> "On · its page is in the side menu"
                else -> pluginSigned[p.id]?.let { (yes, who) -> if (yes) "On · signed in" + (if (who.isNotEmpty()) " as $who" else "") else "On · not signed in" } ?: "On · checking…"
            }
            out += Row.Action(p.name, state, if (on) "Turn off" else "Turn on") {
                Plugins.setOn(p.id, p.name, !on)
                Session.addons = emptyList() // Home asks for the add-ons again, with this plugin or without it
                if (!on && p.signIn) lifecycleScope.launch { pluginSigned[p.id] = Plugins.signedIn(p.id); render() }
                render()
            }
            if (on && p.signIn && pluginSigned[p.id]?.first == false)
                out += Row.Action("Sign in to ${p.name}", "Shows a code to enter on ${p.name}'s activation page, on your phone", "Sign in") { pluginSignIn(p) }
        }
        return out
    }

    /** Settings → Account & app → Profiles: this TV's profile, and the manager */
    private fun profileRows(): List<Row> =
        listOf(Row.Action("Profiles", "Names, Trakt accounts, add and remove · shared with the server", Plugins.profileLabel(Plugins.profile)) { ProfileUi.manage(this) { render() } })

    private fun traktSignIn() = lifecycleScope.launch {
        val c = Trakt.startSignIn() ?: run {
            Toast.makeText(this@SettingsActivity, "Trakt didn't give a sign-in code. Check the Trakt app's Client ID.", Toast.LENGTH_LONG).show(); return@launch
        }
        codeDialog("Sign in to Trakt", c.user, c.url, c.intervalS) { Trakt.pollSignIn(c) }
    }

    /** The household's own Trakt app (Marquee ships none): its Client ID and secret, typed or pasted once */
    private fun traktApp() {
        fun field(value: String, hintText: String) = EditText(this).apply {
            setText(value)
            hint = hintText
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_NEXT
            isSingleLine = true
        }
        val id = field(Prefs.text("trakt_client_id"), "Client ID")
        val secret = field(Prefs.text("trakt_client_secret"), "Client secret").apply { imeOptions = EditorInfo.IME_ACTION_DONE }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(id); addView(secret)
        }
        AlertDialog.Builder(this)
            .setTitle("Trakt app")
            .setMessage("Set up your Trakt app once: on trakt.tv/oauth/applications choose New application, give it any name and the redirect URI urn:ietf:wg:oauth:2.0:oob, then paste its Client ID and Client secret here." +
                if (MarqueeServer.connected) " Your Marquee server passes them on to your other TVs." else "")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                fun clean(e: EditText) = e.text.toString().replace(Regex("""\s"""), "")
                Trakt.setApp(clean(id), clean(secret))
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pluginSignIn(p: Plugins.Info) = lifecycleScope.launch {
        val c = Plugins.signInStart(p.id) ?: run {
            Toast.makeText(this@SettingsActivity, "${p.name} didn't give a sign-in code", Toast.LENGTH_LONG).show(); return@launch
        }
        codeDialog("Sign in to ${p.name}", c.code, c.url, c.intervalS) {
            Plugins.signInPoll(p.id).also { if (it == "done") pluginSigned[p.id] = Plugins.signedIn(p.id) }
        }
    }

    /** A device code to enter on a phone; [poll] says "pending", "done" or anything else (stop) every [everyS] seconds */
    private fun codeDialog(title: String, code: String, url: String, everyS: Int, poll: suspend () -> String) {
        var job: Job? = null
        val d = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("On your phone, open\n$url\nand enter\n\n$code")
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { job?.cancel() }
            .show()
        job = lifecycleScope.launch {
            repeat(120) {
                delay(everyS * 1000L)
                when (poll()) {
                    "pending" -> {}
                    "done" -> { d.dismiss(); Toast.makeText(this@SettingsActivity, "Signed in", Toast.LENGTH_SHORT).show(); render(); return@launch }
                    else -> { d.dismiss(); Toast.makeText(this@SettingsActivity, "The code ran out. Try again.", Toast.LENGTH_LONG).show(); return@launch }
                }
            }
            d.dismiss()
        }
    }

    /** Server, user and password typed on the TV; only the token the server gives back is kept */
    private fun embySignIn() {
        fun field(text: String, hint: String, password: Boolean = false) = EditText(this).apply {
            setText(text)
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            // isSingleLine resets the transformation, which would show the password in clear
            if (password) transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        val server = field(Emby.server.removePrefix("http://"), "Server, such as 192.168.1.10:8096")
        val user = field(Emby.userName, "User name")
        val password = field("", "Password", password = true).apply { imeOptions = EditorInfo.IME_ACTION_DONE }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(server); addView(user); addView(password)
        }
        AlertDialog.Builder(this)
            .setTitle("Sign in to Jellyfin")
            .setMessage("Your Jellyfin server and user. The password goes to that server only; Marquee keeps the session it gives back, on this TV.")
            .setView(box)
            .setPositiveButton("Sign in") { _, _ ->
                Toast.makeText(this, "Signing in…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    try {
                        Emby.signIn(server.text.toString(), user.text.toString().trim(), password.text.toString())
                        Toast.makeText(this@SettingsActivity, "Signed in to ${Emby.serverName} as ${Emby.userName}", Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Toast.makeText(this@SettingsActivity, "Sign-in failed (${e.message}).", Toast.LENGTH_LONG).show()
                    }
                    render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        user.requestFocus()
    }

    /** Each saved key's last check: null while it runs, "" when it works, else why not */
    private val checked = HashMap<String, String?>()

    /** A saved key's line with its health: checked once each time Settings opens (and after a paste) */
    private fun health(pref: String, test: suspend (String) -> String?): String? {
        val k = Prefs.text(pref).ifEmpty { return null }
        val shown = "${k.take(3)}••••${k.takeLast(3)}"
        if (pref !in checked) {
            checked[pref] = null
            lifecycleScope.launch { checked[pref] = test(k).orEmpty(); render() }
        }
        val r = checked[pref]
        return when {
            r == null -> "$shown · checking…"
            r.isEmpty() -> "$shown · ✓ working"
            else -> "$shown · ✗ $r"
        }
    }

    private fun masked(k: String, empty: String) = if (k.isEmpty()) empty else "${k.take(3)}••••${k.takeLast(3)} · saved on this TV"

    /** A pasted key: [check] says why it's wrong (null when it's fine); only a good key is saved */
    private fun pasteKey(title: String, pref: String, message: String, check: suspend (String) -> String?) {
        val input = EditText(this).apply {
            setText(Prefs.text(pref))
            hint = "Paste here"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val key = input.text.toString().trim().replace(Regex("""\s"""), "")
                if (key.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val why = check(key)
                    if (why == null) {
                        Prefs.setText(pref, key)
                        checked[pref] = ""
                        Toast.makeText(this@SettingsActivity, "$title saved", Toast.LENGTH_SHORT).show()
                    } else Toast.makeText(this@SettingsActivity, "$why. Nothing was saved.", Toast.LENGTH_LONG).show()
                    render()
                }
            }
            .setNeutralButton("Remove") { _, _ -> Prefs.setText(pref, ""); checked.remove(pref); render() }
            .setNegativeButton("Cancel", null)
            .show()
            .also { d ->
                // Done on the keyboard saves, as Save does (a full-screen keyboard can hide the buttons)
                input.setOnEditorActionListener { _, action, e ->
                    if (action == EditorInfo.IME_ACTION_DONE || (e?.keyCode == android.view.KeyEvent.KEYCODE_ENTER && e.action == android.view.KeyEvent.ACTION_DOWN)) { d.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.performClick(); true } else false
                }
            }
    }

    private fun embySignOut() {
        AlertDialog.Builder(this)
            .setTitle("Sign out of ${Emby.serverName} on this TV?")
            .setMessage("${Emby.serverName} rows and sources go away until you sign in again.")
            .setPositiveButton("Sign out") { _, _ -> Emby.signOut(); render() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun signOut() {
        AlertDialog.Builder(this)
            .setTitle("Sign out of Stremio on this TV?")
            .setMessage("Your account, add-ons and library stay as they are. You'll sign in again with your phone.")
            .setPositiveButton("Sign out") { _, _ ->
                Api.authKey = null
                Play.library.clear()
                Session.addons = emptyList()
                startActivity(Intent(this, if (BuildConfig.PLAY) HomeActivity::class.java else LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        private const val COL = 120
        /** An add-on line's number column */
        private const val NUM = 36
        val PAGE_KEYS = listOf("page_movies", "page_shows", "anime", "page_library")
    }
}
