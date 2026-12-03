package com.notdxbi.dxbi.tv.marquee

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.nuvio.tv.R
import android.widget.TextView

/**
 * Live TV's own layers over the full-screen channel, worked with TiviMate's keys:
 * OK = info banner, Left = channel list (Left again = groups), Up = previous channel,
 * Down = recent channels (Down again = the player menu), Right = the side panel, Channel +/- = next/previous.
 * Everything is see-through: the channel keeps playing full screen behind it.
 */
class LiveOverlay(private val act: Activity, parent: FrameLayout, private val host: Host) {
    interface Host {
        fun play(url: String, title: String)
        /** How far behind live, in ms (0 when live) */
        fun behindMs(): Long
        fun showMenu()
        fun leave()
        /** A Marquee page picked from the side menu, opened over the playing channel */
        fun browse(key: String) { Live.goTo = key; leave() }
        fun flash(text: String)
    }

    private enum class S { NONE, BANNER, LIST, GROUPS, RECENT, SIDE, RAIL, SOURCES, GUIDE }
    private var s = S.NONE
    private val handler = Handler(Looper.getMainLooper())
    private val eaten = HashSet<Int>()

    var playing: Live.Channel? = null; private set
    private var copy = 0
    private var previous: Live.Channel? = null
    private var group = 0
    private var listIdx = 0
    private var groupIdx = 0
    private var recentIdx = 0
    private var sideIdx = 0
    private var railIdx = 0
    /** The Sources panel: whose sources, the one the remote is on, and where Back returns */
    private var srcChannel: Live.Channel? = null
    private var srcIdx = 0
    private var srcFrom = S.NONE
    private var guideIdx = 0

    private val SEE = Ui.PANEL
    private val SEE_2 = Ui.LIVE_SEE_2

    private val root = FrameLayout(act).apply { isClickable = false; isFocusable = false }
    private val groupsBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(SEE); setPadding(act.dp(14), act.dp(28), act.dp(14), act.dp(20)); visibility = View.GONE }
    private val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(SEE_2); setPadding(act.dp(12), act.dp(24), act.dp(12), act.dp(20)); clipToPadding = false; visibility = View.GONE }
    private val banner = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = round(Ui.SHEET, 14, act); setPadding(act.dp(28), act.dp(20), act.dp(28), act.dp(20)); visibility = View.GONE }
    private val sideBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(SEE); setPadding(act.dp(18), act.dp(28), act.dp(18), act.dp(20)); visibility = View.GONE }
    private val railBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.MENU_SHUT); setPadding(act.dp(14), act.dp(24), act.dp(14), act.dp(24)); visibility = View.GONE }
    private val guideBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.SHEET); setPadding(act.dp(40), act.dp(28), act.dp(40), act.dp(24)); visibility = View.GONE }
    private val recentBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(act.dp(48), act.dp(60), act.dp(48), act.dp(28)) }

    init {
        val w = act.resources.displayMetrics.widthPixels
        root.addView(groupsBox, FrameLayout.LayoutParams((w * 0.2).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        root.addView(listBox, FrameLayout.LayoutParams((w * 0.36).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        root.addView(railBox, FrameLayout.LayoutParams(act.dp(240), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        root.addView(sideBox, FrameLayout.LayoutParams((w * 0.26).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END))
        root.addView(guideBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(banner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(act.dp(40), 0, act.dp(40), act.dp(32)) })
        recentBox.background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Ui.NAVY_CLEAR, Ui.MENU_SHUT))
        root.addView(recentBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        parent.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    /** Loads the playlist and starts the last channel watched */
    fun start() {
        val first = Live.channels.isEmpty()
        Live.load(act) { fresh ->
            if (playing == null) startFirst()
            else if (!fresh && Live.channels.isEmpty()) host.flash("Couldn't load the live playlist")
        }
        if (!first || Live.channels.isNotEmpty()) startFirst()
        // what's on: the guide is read in the background, and open lists redraw once it's in
        Epg.load(act) { if (s != S.NONE) render() }
    }

    private fun startFirst() {
        if (playing != null || Live.groups.isEmpty()) return
        val c = Live.byId(Live.lastId)?.takeIf { it.copies.isNotEmpty() } ?: Live.groups.first().channels.first()
        group = Live.groups.indexOfFirst { it.name == c.group }.coerceAtLeast(0)
        tune(c)
    }

    fun tune(c: Live.Channel, at: Int = 0) {
        if (playing?.id != c.id) previous = playing
        playing = c
        copy = at.coerceIn(0, (c.copies.size - 1).coerceAtLeast(0))
        Live.watched(c)
        c.copies.getOrNull(copy)?.let { host.play(it.url, c.name) }
        showBanner()
    }

    /** The playing copy failed: the next copy takes over (true), or there is none left (false) */
    fun failed(): Boolean {
        val c = playing ?: return false
        if (copy + 1 >= c.copies.size) { host.flash("${c.name}: no working source right now"); return false }
        copy++
        host.flash("${c.name}: trying source ${copy + 1} of ${c.copies.size}")
        host.play(c.copies[copy].url, c.name)
        return true
    }

    private fun groupChannels(): List<Live.Channel> = groupAt(group)
    private fun groupAt(i: Int): List<Live.Channel> = if (i >= Live.groups.size) Live.recent() else Live.groups[i].channels
    private fun groupName(i: Int) = if (i >= Live.groups.size) Live.RECENT else Live.groups[i].name
    private val groupCount get() = Live.groups.size + 1

    private fun zap(d: Int) {
        val now = playing ?: return
        var list = groupChannels()
        if (list.none { it.id == now.id }) list = Live.groups.firstOrNull { g -> g.channels.any { it.id == now.id } }?.channels ?: return
        val i = list.indexOfFirst { it.id == now.id }
        tune(list[(i + d + list.size) % list.size])
    }

    /** Back: closes what's open (true), or nothing was open (false) */
    fun back(): Boolean = when (s) {
        // Back while watching opens Marquee's side menu over the channel (Bikram, 2026-11-27); a page picked there leaves Live
        S.NONE, S.BANNER -> { openRail(fromPlayback = true); true }
        S.GROUPS -> { s = S.LIST; render(); true }
        S.RAIL -> { if (railFromPlayback) close() else { s = S.GROUPS; render() }; true }
        S.SOURCES -> { if (srcFrom == S.LIST) { s = S.LIST; render() } else close(); true }
        else -> { close(); true }
    }

    fun close() { s = S.NONE; render() }

    /** True when Back opened the side menu over the playing channel: Back or Right shuts it again */
    private var railFromPlayback = false

    private fun openRail(fromPlayback: Boolean) {
        railFromPlayback = fromPlayback
        railIdx = railItems().indexOfFirst { it.first == "home" }.coerceAtLeast(0)
        s = S.RAIL
        render()
    }

    /** The remote while the player menu is down. True when the key was Live's */
    fun key(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (e.action == KeyEvent.ACTION_UP) return eaten.remove(code)
        if (e.action != KeyEvent.ACTION_DOWN) return false
        val took = handle(code, e.repeatCount)
        if (took) eaten.add(code)
        return took
    }

    private fun handle(code: Int, repeat: Int): Boolean {
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
        val chUp = code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP
        val chDown = code == KeyEvent.KEYCODE_CHANNEL_DOWN || code == KeyEvent.KEYCODE_PAGE_DOWN
        when (s) {
            S.NONE, S.BANNER -> when {
                ok -> { if (repeat == 0) { if (s == S.BANNER) close() else showBanner() } }
                code == KeyEvent.KEYCODE_DPAD_LEFT -> openList()
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> { if (repeat == 0) { sideIdx = 0; s = S.SIDE; render() } }
                code == KeyEvent.KEYCODE_DPAD_UP -> { if (repeat == 0) previous?.let { tune(it) } }
                code == KeyEvent.KEYCODE_DPAD_DOWN -> { if (repeat == 0) openRecent() }
                chUp -> zap(+1)
                chDown -> zap(-1)
                else -> return false
            }
            S.LIST -> {
                val list = groupChannels()
                val n = list.size
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP && n > 0 -> listIdx = (listIdx - 1 + n) % n
                    code == KeyEvent.KEYCODE_DPAD_DOWN && n > 0 -> listIdx = (listIdx + 1) % n
                    chUp && n > 0 -> listIdx = (listIdx - 8).coerceAtLeast(0)
                    chDown && n > 0 -> listIdx = (listIdx + 8).coerceAtMost(n - 1)
                    ok && n > 0 -> { val c = list[listIdx]; if (c.id == playing?.id) { close(); return true } else { tune(c); s = S.LIST } }
                    code == KeyEvent.KEYCODE_DPAD_LEFT -> { groupIdx = group; s = S.GROUPS }
                    // Right on a channel: its sources
                    code == KeyEvent.KEYCODE_DPAD_RIGHT && n > 0 -> { if (repeat == 0) openSources(list[listIdx], S.LIST); return true }
                    code == KeyEvent.KEYCODE_DPAD_RIGHT -> { close(); return true }
                    else -> return ok || code in DPAD
                }
                render()
            }
            S.SOURCES -> {
                val c = srcChannel ?: run { close(); return true }
                val n = c.copies.size
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP && n > 0 -> srcIdx = (srcIdx - 1 + n) % n
                    code == KeyEvent.KEYCODE_DPAD_DOWN && n > 0 -> srcIdx = (srcIdx + 1) % n
                    ok && n > 0 -> { if (repeat == 0) { val again = c.id == playing?.id && srcIdx == copy; if (!again) tune(c, srcIdx); close() }; return true }
                    code == KeyEvent.KEYCODE_DPAD_LEFT -> { back(); return true }
                    code == KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
                    else -> return false
                }
                render()
            }
            S.GUIDE -> {
                val list = groupChannels()
                val n = list.size
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP && n > 0 -> guideIdx = (guideIdx - 1 + n) % n
                    code == KeyEvent.KEYCODE_DPAD_DOWN && n > 0 -> guideIdx = (guideIdx + 1) % n
                    chUp && n > 0 -> guideIdx = (guideIdx - 8).coerceAtLeast(0)
                    chDown && n > 0 -> guideIdx = (guideIdx + 8).coerceAtMost(n - 1)
                    ok && n > 0 -> { if (repeat == 0) { tune(list[guideIdx]); close() }; return true }
                    code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
                    else -> return false
                }
                render()
            }
            S.GROUPS -> {
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP -> { groupIdx = (groupIdx - 1 + groupCount) % groupCount; group = groupIdx; listIdx = 0 }
                    code == KeyEvent.KEYCODE_DPAD_DOWN -> { groupIdx = (groupIdx + 1) % groupCount; group = groupIdx; listIdx = 0 }
                    code == KeyEvent.KEYCODE_DPAD_RIGHT || ok -> { group = groupIdx; listIdx = groupChannels().indexOfFirst { it.id == playing?.id }.coerceAtLeast(0); s = S.LIST }
                    // Left from the groups: Marquee's side menu, over the channel that keeps playing
                    code == KeyEvent.KEYCODE_DPAD_LEFT -> { railFromPlayback = false; railIdx = railItems().indexOfFirst { it.first == "home" }.coerceAtLeast(0); s = S.RAIL }
                    else -> return ok || code in DPAD
                }
                render()
            }
            S.SIDE -> {
                val items = sideItems()
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP -> sideIdx = (sideIdx - 1 + items.size) % items.size
                    code == KeyEvent.KEYCODE_DPAD_DOWN -> sideIdx = (sideIdx + 1) % items.size
                    ok -> { if (repeat == 0) items[sideIdx].go(); return true }
                    code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT -> { close(); return true }
                    chUp -> { close(); zap(+1); return true }
                    chDown -> { close(); zap(-1); return true }
                    else -> return false
                }
                render()
            }
            S.RAIL -> {
                val items = railItems()
                when {
                    code == KeyEvent.KEYCODE_DPAD_UP -> railIdx = (railIdx - 1).coerceAtLeast(0)
                    code == KeyEvent.KEYCODE_DPAD_DOWN -> railIdx = (railIdx + 1).coerceAtMost(items.size - 1)
                    // only picking a page closes Live
                    ok -> { if (repeat == 0) { close(); host.browse(items[railIdx].first) }; return true }
                    code == KeyEvent.KEYCODE_DPAD_RIGHT -> { if (railFromPlayback) { close(); return true }; s = S.GROUPS }
                    code == KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                    else -> return false
                }
                render()
            }
            S.RECENT -> {
                val list = recentList()
                when {
                    code == KeyEvent.KEYCODE_DPAD_LEFT -> recentIdx = (recentIdx - 1).coerceAtLeast(0)
                    code == KeyEvent.KEYCODE_DPAD_RIGHT -> recentIdx = (recentIdx + 1).coerceAtMost((list.size - 1).coerceAtLeast(0))
                    ok -> { list.getOrNull(recentIdx)?.let { tune(it) }; return true }
                    // Down again: the player menu (play, pause, back to live, audio, subtitles)
                    code == KeyEvent.KEYCODE_DPAD_DOWN -> { close(); host.showMenu(); return true }
                    code == KeyEvent.KEYCODE_DPAD_UP -> { close(); return true }
                    chUp -> { close(); zap(+1); return true }
                    chDown -> { close(); zap(-1); return true }
                    else -> return false
                }
                render()
            }
        }
        return true
    }

    private val DPAD = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)

    private fun openList() {
        val now = playing
        if (now != null && groupChannels().none { it.id == now.id }) group = Live.groups.indexOfFirst { it.name == now.group }.coerceAtLeast(0)
        listIdx = groupChannels().indexOfFirst { it.id == now?.id }.coerceAtLeast(0)
        s = S.LIST
        render()
    }

    private fun openSources(c: Live.Channel, from: S) {
        srcChannel = c
        srcFrom = from
        srcIdx = if (c.id == playing?.id) copy else 0
        s = S.SOURCES
        render()
    }

    private fun openGuide() {
        val now = playing
        if (now != null && groupChannels().none { it.id == now.id }) group = Live.groups.indexOfFirst { it.name == now.group }.coerceAtLeast(0)
        guideIdx = groupChannels().indexOfFirst { it.id == now?.id }.coerceAtLeast(0)
        s = S.GUIDE
        render()
    }

    private class Side(val name: String, val note: String, val enabled: Boolean = true, val go: () -> Unit)

    /** The side panel (Right while watching): where to go from the channel */
    private fun sideItems() = listOf(
        Side("Channels", groupName(group)) { openList() },
        Side("Sources", playing?.let { "${it.copies.size} for ${it.name}" } ?: "Nothing playing", enabled = playing != null) { playing?.let { openSources(it, S.NONE) } },
        Side("Groups", "${groupCount} groups") { openList(); groupIdx = group; s = S.GROUPS; render() },
        Side("TV guide", "What's on in ${groupName(group)}") { openGuide() },
        Side("Recent channels", "${recentList().size} channels") { openRecent() },
        Side("Player menu", "Pause, back to live, audio, subtitles") { close(); host.showMenu() },
        Side("Leave Live TV", "Back to Marquee") { close(); host.leave() },
    )

    /** Marquee's side menu, the pages shown on Home (Live TV itself left out) */
    private fun railItems(): List<Triple<String, Int, String>> = listOfNotNull(
        Triple("search", R.drawable.ic_mq_search, "Search"),
        Triple("discover", R.drawable.ic_mq_discover, "Discover"),
        Triple("home", R.drawable.ic_mq_home, "Home"),
        Triple("shows", R.drawable.ic_mq_tv, "Shows").takeIf { Prefs.showShows },
        Triple("movies", R.drawable.ic_mq_movie, "Movies").takeIf { Prefs.showMovies },
        Triple("collections", R.drawable.ic_mq_collections, "Collections").takeIf { Prefs.showMovies },
        Triple("mylist", Icons.MY_LIST, "My List").takeIf { Prefs.showLibrary },
        Triple("settings", R.drawable.ic_mq_settings, "Settings"),
    )

    private fun recentList() = Live.recent().filter { it.id != playing?.id }.take(8)

    private fun openRecent() { recentIdx = 0; s = S.RECENT; render() }

    private val autoHide = Runnable { if (s == S.BANNER || s == S.RECENT) close() }

    fun showBanner() { if (s == S.LIST || s == S.GROUPS) { render(); return }; s = S.BANNER; render() }

    /** Redraws the banner's LIVE / behind mark (the player calls it as the position moves) */
    fun refresh() { if (s == S.BANNER) render() }

    private fun render() {
        handler.removeCallbacks(autoHide)
        groupsBox.visibility = if (s == S.GROUPS) View.VISIBLE else View.GONE
        listBox.visibility = if (s == S.LIST || s == S.GROUPS) View.VISIBLE else View.GONE
        // the list slides right to make room for the groups, and back when they close
        val shift = if (s == S.GROUPS) groupsBox.layoutParams.width.toFloat() else 0f
        if (listBox.translationX != shift) {
            if (listBox.visibility == View.VISIBLE && s != S.NONE) listBox.animate().translationX(shift).setDuration(160).start()
            else { listBox.animate().cancel(); listBox.translationX = shift }
        }
        sideBox.visibility = if (s == S.SIDE || s == S.SOURCES) View.VISIBLE else View.GONE
        guideBox.visibility = if (s == S.GUIDE) View.VISIBLE else View.GONE
        // the Sources panel opened from the list keeps the list beside it
        if (s == S.SOURCES && srcFrom == S.LIST) { listBox.visibility = View.VISIBLE; drawList() }
        railBox.visibility = if (s == S.RAIL) View.VISIBLE else View.GONE
        banner.visibility = if (s == S.BANNER) View.VISIBLE else View.GONE
        recentBox.visibility = if (s == S.RECENT) View.VISIBLE else View.GONE
        when (s) {
            S.BANNER -> { drawBanner(); handler.postDelayed(autoHide, 5_000) }
            S.LIST, S.GROUPS -> { drawList(); if (s == S.GROUPS) drawGroups() }
            S.RECENT -> { drawRecent(); handler.postDelayed(autoHide, 8_000) }
            S.SIDE -> drawSide()
            S.SOURCES -> drawSources()
            S.GUIDE -> drawGuide()
            S.RAIL -> drawRail()
            S.NONE -> Unit
        }
    }

    private fun focusBg(v: View, focused: Boolean) { v.background = if (focused) round(Color.WHITE, 8, act) else null }

    private fun drawGroups() {
        groupsBox.removeAllViews()
        groupsBox.addView(act.label("GROUPS", 12f, Ui.MUTED, bold = true).apply { setPadding(act.dp(10), 0, 0, act.dp(10)) })
        for (i in 0 until groupCount) {
            val f = i == groupIdx
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(act.dp(10), act.dp(8), act.dp(10), act.dp(8)) }
            row.addView(act.label(groupName(i), 15f, if (f) Ui.BG else Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(act.label(groupAt(i).size.toString(), 13f, if (f) Ui.BG else Ui.MUTED))
            focusBg(row, f)
            groupsBox.addView(row)
        }
    }

    private fun drawList() {
        listBox.removeAllViews()
        val list = groupChannels()
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(act.dp(10), 0, act.dp(10), act.dp(12)) }
        head.addView(act.label(groupName(group), 17f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(act.label("${list.size} channels", 13f, Ui.MUTED))
        listBox.addView(head)
        if (list.isEmpty()) { listBox.addView(act.label("Nothing here yet", 15f, Ui.MUTED).apply { setPadding(act.dp(10), 0, 0, 0) }); return }
        // as many rows as really fit the screen's height: each row is measured, so the list reaches the
        // bottom edge and the last row is never cut off (a fixed row height left ~15% empty)
        val boxW = (act.resources.displayMetrics.widthPixels * 0.36).toInt()
        val wSpec = View.MeasureSpec.makeMeasureSpec(boxW - listBox.paddingLeft - listBox.paddingRight, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        head.measure(wSpec, hSpec)
        val room = (listBox.height.takeIf { it > 0 } ?: act.resources.displayMetrics.heightPixels) - listBox.paddingTop - listBox.paddingBottom - head.measuredHeight
        fun row(i: Int): View {
            val c = list[i]
            val f = s == S.LIST && i == listIdx
            val fg = if (f) Ui.BG else Ui.TEXT
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(act.dp(10), act.dp(9), act.dp(10), act.dp(9)) }
            row.addView(act.label((i + 1).toString(), 14f, if (f) Ui.BG else Ui.MUTED).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(act.dp(30), LinearLayout.LayoutParams.WRAP_CONTENT))
            val mid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(act.dp(14), 0, act.dp(8), 0) }
            mid.addView(act.label(c.name, 16f, fg, bold = true).apply { ellipsize = TextUtils.TruncateAt.END })
            // the programme on now, from the guide
            val (now, _) = Epg.nowNext(c.tvg)
            mid.addView(act.label(now?.title ?: if (Epg.ready) "No guide for this channel" else "", 13f, if (f) Ui.ON_WHITE_ACCENT else if (now != null) Ui.PEACH else Ui.MUTED).apply { setPadding(0, act.dp(3), 0, 0) })
            if (f && now != null) mid.addView(progress(now, true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, act.dp(3)).apply { topMargin = act.dp(6) })
            row.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (c.id == playing?.id) row.addView(act.label("▶", 14f, Ui.ACCENT, bold = true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = act.dp(8) })
            row.addView(count(c, f))
            focusBg(row, f)
            return row
        }
        val gap = act.dp(2)
        // the focused row is the tallest (it carries a progress bar): reserve it, then fill with plain rows
        val focusH = row(listIdx.coerceIn(0, list.size - 1)).also { it.measure(wSpec, hSpec) }.measuredHeight + gap
        val plainH = row(if (listIdx == 0 && list.size > 1) 1 else 0).also { it.measure(wSpec, hSpec) }.measuredHeight + gap
        val vis = (1 + (room - focusH) / plainH.coerceAtLeast(1)).coerceIn(3, 20)
        val start = (listIdx - vis / 2).coerceIn(0, (list.size - vis).coerceAtLeast(0))
        // one more row than fits: it runs off the bottom edge, so the list looks complete (Bikram 2026-11-28)
        for (i in start until minOf(list.size, start + vis + 1))
            listBox.addView(row(i), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = gap })
    }

    /** The round badge with how many sources a channel has (red when none works) */
    private fun count(c: Live.Channel, focused: Boolean): TextView = act.label(c.copies.size.toString(), 12f, Color.WHITE, bold = true).apply {
        gravity = Gravity.CENTER
        minWidth = act.dp(26); minHeight = act.dp(26)
        setPadding(act.dp(7), 0, act.dp(7), 0)
        background = round(if (c.copies.isEmpty()) Ui.LIVE_RED else if (focused) Ui.BG else Ui.LIVE_CHIP, 13, act)
    }

    /** How far into its programme the channel is */
    private fun progress(p: Epg.Prog, focused: Boolean): View {
        val frac = ((System.currentTimeMillis() - p.start).toFloat() / (p.stop - p.start).coerceAtLeast(1)).coerceIn(0f, 1f)
        return LinearLayout(act).apply {
            background = round(if (focused) Ui.LIVE_BAR_ON else Ui.LIVE_BAR, 2, act)
            addView(View(act).apply { background = round(Ui.ACCENT, 2, act) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, frac))
            addView(View(act), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - frac))
        }
    }

    private fun mark(): TextView {
        val behind = host.behindMs()
        val live = behind < 15_000
        val t = if (live) "LIVE" else "−" + (behind / 60_000).toString() + ":" + ((behind / 1000) % 60).toString().padStart(2, '0')
        return act.label(t, 12f, Color.WHITE, bold = true).apply {
            background = round(if (live) Ui.LIVE_RED else Ui.MENU_FOCUS, 4, act)
            setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        }
    }

    private fun drawBanner() {
        banner.removeAllViews()
        val c = playing ?: return
        val num = (Live.groups.firstOrNull { it.name == c.group }?.channels?.indexOfFirst { it.id == c.id } ?: -1) + 1
        banner.addView(act.label(if (num > 0) num.toString() else "", 34f, Ui.ACCENT, bold = true), LinearLayout.LayoutParams(act.dp(80), LinearLayout.LayoutParams.WRAP_CONTENT))
        val mid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(act.label(c.name, 22f, Ui.TEXT, bold = true))
        top.addView(mark(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = act.dp(14) })
        mid.addView(top)
        val (now, next) = Epg.nowNext(c.tvg)
        if (now != null) mid.addView(act.label("Now · ${now.title} · ${Epg.clock(now.start)}–${Epg.clock(now.stop)}", 16f, Ui.PEACH, bold = true).apply { setPadding(0, act.dp(8), 0, 0) })
        if (next != null) mid.addView(act.label("Next · ${next.title} · ${Epg.clock(next.start)}", 14f, Ui.MUTED).apply { setPadding(0, act.dp(4), 0, 0) })
        val bits = listOfNotNull(c.group, c.copies.getOrNull(copy)?.res?.ifEmpty { null },
            if (c.copies.size > 1) "source ${copy + 1} of ${c.copies.size}" else null,
            if (c.down > 0) "${c.down} down, hidden" else null)
        mid.addView(act.label(bits.joinToString("  ·  "), 13f, Ui.MUTED).apply { setPadding(0, act.dp(6), 0, 0) })
        banner.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val clock = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
        banner.addView(act.label(clock, 20f, Ui.TEXT, bold = true))
    }

    private fun drawRail() {
        railBox.removeAllViews()
        railItems().forEachIndexed { i, (_, icon, name) ->
            val f = i == railIdx
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)) }
            row.addView(ImageView(act).apply { setImageResource(icon); if (f) setColorFilter(Ui.BG) }, LinearLayout.LayoutParams(act.dp(24), act.dp(24)))
            row.addView(act.label(name, 17f, if (f) Ui.BG else Ui.TEXT, bold = true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = act.dp(18) })
            focusBg(row, f)
            railBox.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(4); bottomMargin = act.dp(4) })
        }
    }

    private fun drawSide() {
        sideBox.removeAllViews()
        sideBox.addView(act.label("LIVE TV", 12f, Ui.MUTED, bold = true).apply { setPadding(act.dp(12), 0, 0, act.dp(12)) })
        sideItems().forEachIndexed { i, it ->
            val f = i == sideIdx
            val row = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)) }
            row.addView(act.label(it.name, 17f, if (f) Ui.BG else if (it.enabled) Ui.TEXT else Ui.MUTED, bold = true))
            row.addView(act.label(it.note, 12f, if (f) Ui.NOTE_ON_WHITE else Ui.MUTED))
            focusBg(row, f)
            sideBox.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = act.dp(4) })
        }
    }

    private fun drawSources() {
        sideBox.removeAllViews()
        val c = srcChannel ?: return
        sideBox.addView(act.label("SOURCES · ${c.name.uppercase()}", 12f, Ui.MUTED, bold = true).apply { setPadding(act.dp(12), 0, 0, act.dp(12)) })
        val vis = 7
        val start = (srcIdx - 3).coerceIn(0, (c.copies.size - vis).coerceAtLeast(0))
        for (i in start until minOf(c.copies.size, start + vis)) {
            val f = i == srcIdx
            val on = c.id == playing?.id && i == copy
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(act.dp(12), act.dp(10), act.dp(12), act.dp(10)) }
            val words = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            words.addView(act.label(listOf("Source ${i + 1}", c.copies[i].res).filter { it.isNotEmpty() }.joinToString(" · "), 17f, if (f) Ui.BG else Ui.TEXT, bold = true))
            words.addView(act.label(if (on) "Playing now" else if (i == 0) "Best picture" else "Backup", 12f, if (f) Ui.NOTE_ON_WHITE else Ui.MUTED))
            row.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (on) row.addView(act.label("▶", 14f, Ui.ACCENT, bold = true))
            focusBg(row, f)
            sideBox.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = act.dp(4) })
        }
        if (c.copies.size > start + vis) sideBox.addView(act.label("… ${c.copies.size - start - vis} more", 13f, Ui.MUTED).apply { setPadding(act.dp(12), act.dp(4), 0, 0) })
        sideBox.addView(act.label("OK switches. A failed source moves to the next one by itself.", 12f, Ui.MUTED, lines = 3).apply { setPadding(act.dp(12), act.dp(14), act.dp(8), 0) })
    }

    /** The TV guide: the group's channels and the next 2 hours, see-through over the channel */
    private fun drawGuide() {
        guideBox.removeAllViews()
        val list = groupChannels()
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, act.dp(12)) }
        head.addView(act.label("TV guide · ${groupName(group)}", 20f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(act.label(Epg.clock(System.currentTimeMillis()), 16f, Ui.MUTED))
        guideBox.addView(head)
        val nameW = act.dp(200)
        val t0 = System.currentTimeMillis() / (30 * 60_000L) * (30 * 60_000L)
        val span = 2 * 60 * 60_000L
        val times = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(nameW, 0, 0, act.dp(6)) }
        for (k in 0 until 4) times.addView(act.label(Epg.clock(t0 + k * 30 * 60_000L), 12f, Ui.MUTED), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        guideBox.addView(times)
        if (!Epg.ready) { guideBox.addView(act.label("Loading the guide…", 15f, Ui.MUTED)); return }
        val vis = 9
        val start = (guideIdx - 4).coerceIn(0, (list.size - vis).coerceAtLeast(0))
        val nowT = System.currentTimeMillis()
        for (i in start until minOf(list.size, start + vis)) {
            val c = list[i]
            val f = i == guideIdx
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(act.label((if (c.id == playing?.id) "▶ " else "") + c.name, 14f, if (f) Ui.BG else Ui.TEXT, bold = true).apply {
                setPadding(act.dp(10), act.dp(9), act.dp(10), act.dp(9))
                background = round(if (f) Color.WHITE else Ui.CHIP, 6, act)
            }, LinearLayout.LayoutParams(nameW - act.dp(6), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = act.dp(6) })
            val cells = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            val progs = Epg.around(c.tvg, t0, t0 + span)
            if (progs.isEmpty()) cells.addView(act.label("No guide for this channel", 13f, Ui.MUTED).apply { setPadding(act.dp(10), act.dp(9), act.dp(10), act.dp(9)); background = round(Ui.GUIDE_EMPTY, 6, act) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            var at = t0
            for (p in progs) {
                val a = maxOf(p.start, t0); val b = minOf(p.stop, t0 + span)
                if (a > at) cells.addView(View(act), LinearLayout.LayoutParams(0, 1, (a - at).toFloat()))
                val on = p.start <= nowT && nowT < p.stop
                cells.addView(act.label(p.title, 13f, if (f && on) Ui.BG else if (on) Ui.PEACH else Ui.TEXT, bold = on).apply {
                    setPadding(act.dp(10), act.dp(9), act.dp(10), act.dp(9))
                    background = round(if (f && on) Color.WHITE else if (on) Ui.BUTTON_MAIN else Ui.TAG, 6, act)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, (b - a).toFloat()).apply { marginEnd = act.dp(3) })
                at = b
            }
            if (progs.isNotEmpty() && at < t0 + span) cells.addView(View(act), LinearLayout.LayoutParams(0, 1, (t0 + span - at).toFloat()))
            row.addView(cells, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            guideBox.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = act.dp(4) })
        }
        guideBox.addView(act.label("OK tunes · Back closes", 12f, Ui.MUTED).apply { setPadding(0, act.dp(10), 0, 0) })
    }

    private fun drawRecent() {
        recentBox.removeAllViews()
        val list = recentList()
        recentBox.addView(act.label("RECENT CHANNELS", 12f, Ui.MUTED, bold = true).apply { setPadding(0, 0, 0, act.dp(10)) })
        val strip = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        if (list.isEmpty()) strip.addView(act.label("Channels you watch show here", 15f, Ui.MUTED))
        list.forEachIndexed { i, c ->
            val f = i == recentIdx
            val tile = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(act.dp(16), act.dp(12), act.dp(16), act.dp(12)) }
            tile.addView(act.label(c.name, 15f, if (f) Ui.BG else Ui.TEXT, bold = true))
            tile.addView(act.label(c.group, 12f, if (f) Ui.NOTE_ON_WHITE else Ui.MUTED))
            tile.background = round(if (f) Color.WHITE else Ui.BUTTON, 8, act)
            strip.addView(tile, LinearLayout.LayoutParams(act.dp(190), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = act.dp(10) })
        }
        recentBox.addView(strip)
        recentBox.addView(act.label("▼ Menu: pause, back to live, audio, subtitles", 13f, Ui.MUTED).apply { setPadding(0, act.dp(12), 0, 0) })
    }
}
