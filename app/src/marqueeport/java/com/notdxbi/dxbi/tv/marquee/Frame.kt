package com.notdxbi.dxbi.tv.marquee

import coil3.asDrawable
import coil3.request.transformations
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import com.nuvio.tv.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The frame every screen sits in, as approved in the UI system (Bikram, 2026-11-27):
 *
 *   ┌──────┬────────────────────────────────────────────────┬─────────┐
 *   │ side │ page line (browse pages with controls)         │ filter  │
 *   │ menu │ hero, then rows or a grid   (browse pages)     │ sheet   │
 *   │ 76dp │ header + list | sources     (title pages)      │ 330 dp  │
 *   └──────┴────────────────────────────────────────────────┴─────────┘
 *
 * Screens never build their own menu, sheet, page line, hero or keys: they give the frame their
 * content and answer two questions (what the menu marks as "here", and which sheet ▶ opens at the
 * right edge of a list). The keys are the same on every screen, handled here from the screen's
 * declared zones (the full table: /mnt/project-files/marquee/nav/nav-spec.md):
 *   inside a zone            -> the remote steps item to item; it never jumps to another zone by itself
 *   at a zone's edge         -> that zone's exit: a neighbour zone, the side menu (◀), the filter sheet (▶), or nothing
 *   menu / sheet             -> each owns the remote while open; closing puts it back exactly where it was
 *   Back -> closes the sheet or menu; leaves a title page; on a browse page opens the menu,
 *           and from the menu asks "Press Back again to exit"
 */

/** What a direction (or Back) does where a zone runs out of room (nav-spec.md, section 3) */
sealed interface Exit {
    /** Nothing happens */
    object Stay : Exit
    /** The side menu (a fresh ◀ only, never while racing along a row) */
    object ToMenu : Exit
    /** The zone's filter sheet, if it has one (a fresh press only) */
    object ToSheet : Exit
    /** Another zone; when it is hidden or empty, that zone's own exit the same way is taken */
    class To(val zone: () -> Zone?) : Exit
    /** Something the screen does (leave Download) */
    class Do(val run: () -> Unit) : Exit
}

/**
 * A part of a page the remote moves inside: the page line, a grid, rows, a title page's icons or its
 * sources. Inside a zone the remote steps from item to item; at an edge the zone's exit for that way
 * decides, never Android's guess at whatever sits nearest on the screen. A zone remembers where the
 * remote was, so coming back lands there.
 */
class Zone(val name: String, val root: View) {
    var left: Exit = Exit.ToMenu
    var right: Exit = Exit.Stay
    var up: Exit = Exit.Stay
    var down: Exit = Exit.Stay
    /** null: the frame's Back (the menu on a browse page, leaving a title page) */
    var back: Exit? = null
    /** What [Exit.ToSheet] opens from here */
    var sheet: () -> Sheet? = { null }
    /** Where the remote lands when the zone has no memory (or what it remembers is gone) */
    var entry: () -> View? = { firstFocusable(root) }
    /** The zone's own stepping (rows by position, a value changer): true handled, false at its edge (the exit), null not its kind of view (the plain search inside the zone) */
    var step: ((from: View, dir: Int, e: KeyEvent) -> Boolean?)? = null

    internal var last: View? = null
    internal var lastPos = androidx.recyclerview.widget.RecyclerView.NO_POSITION
    internal var at = 0L

    fun exit(dir: Int): Exit = when (dir) { View.FOCUS_LEFT -> left; View.FOCUS_RIGHT -> right; View.FOCUS_UP -> up; else -> down }
    fun contains(v: View): Boolean = isWithin(root, v)

    companion object {
        fun isWithin(parent: View, v: View): Boolean {
            var p: View? = v
            while (p != null) { if (p === parent) return true; p = p.parent as? View }
            return false
        }
        fun firstFocusable(root: View): View? {
            if (!root.isShown) return null
            val all = ArrayList<View>()
            root.addFocusables(all, View.FOCUS_DOWN)
            return all.firstOrNull { it.isShown }
        }
    }
}

/** Every screen: the side menu, the sheet, the zones, the keys and Back */
abstract class PageActivity : AppCompatActivity() {
    /** The menu item drawn in gold */
    protected abstract val area: String
    /** A browse page (Back goes to the menu) or a title page (Back leaves it) */
    protected open val topLevel: Boolean = true

    lateinit var menu: SideMenu
        private set
    private lateinit var root: FrameLayout
    private lateinit var shade: View
    private lateinit var exitNote: TextView
    private var sheet: Sheet? = null
    /** When the remote last moved: the menu opens on a fresh ◀ only, never while racing along a row */
    private var movedAt = 0L
    /** The chip the remote was last on in the open sheet */
    private var sheetLast: View? = null
    /** The menu has the remote because [openMenu] gave it */
    private var menuOpen = false

    // ---- the page's zones (nav-spec.md): declared once by each screen ----
    private val zoneList = mutableListOf<Zone>()
    private var startZone: Zone? = null
    private var lastZone: Zone? = null
    /** Where the remote was when the menu or a sheet took it; closing puts it back there */
    private var returnTo: View? = null
    private var returnZone: Zone? = null

    /** The screen's content goes in the frame, under the menu and the sheets */
    /** The page's ground: navy, or see-through over a playing Live TV channel */
    protected open val pageBackground: Int get() = Ui.BG

    protected fun setFrame(content: View) {
        root = FrameLayout(this).apply { setBackgroundColor(pageBackground) }
        root.addView(content, match())
        shade = View(this).apply { setBackgroundColor(Ui.SCRIM); visibility = View.GONE }
        root.addView(shade, match())
        menu = SideMenu(this, area) { go(it) }
        root.addView(menu.view, FrameLayout.LayoutParams(dp(Ui.RAIL), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        exitNote = label("Press Back again to exit Marquee", 16f, Ui.TEXT, bold = true).apply {
            background = round(Ui.SURFACE, 24, this@PageActivity, 1, Ui.ACCENT)
            setPadding(dp(26), dp(14), dp(26), dp(14))
            visibility = View.GONE
            elevation = dp(12).toFloat()
        }
        root.addView(exitNote, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(56) })
        setContentView(root)
        root.viewTreeObserver.addOnGlobalFocusChangeListener { old, now ->
            movedAt = android.os.SystemClock.uptimeMillis()
            val inMenu = now != null && menu.contains(now)
            if (now != null && !inMenu) menuOpen = false
            menu.open(inMenu)
            val s = sheet
            when {
                now == null -> {}
                // the menu is entered only through openMenu: focus Android dropped there goes back to the page
                inMenu -> if (!menuOpen) root.post { if (!menuOpen && currentFocus.let { it == null || menu.contains(it) }) back2page() }
                // an open sheet keeps the remote: focus that slipped out (a rebuilt chip) goes back to its last chip
                s != null -> if (s.contains(now)) sheetLast = now else s.view.post { if (sheet === s && currentFocus.let { it == null || !s.contains(it) }) refocusSheet(s) }
                // the card under the remote was removed or hidden (rows replaced as new ones load): Android drops the
                // remote on whatever it finds first in the window (Discover's Browse tab). That is not a move of the
                // user's: it is not remembered, and the remote goes back into the zone the card was in.
                old != null && (!old.isAttachedToWindow || !old.isShown) -> keepZone(old, now)
                // only moves on the page itself are remembered, never the menu's or a sheet's
                else -> zoneOf(now)?.let { remember(it, now) }
            }
            paintShade()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
    }

    /**
     * The remote's card [old] went away under it and Android put the remote on [dropped]. If [old] was in a
     * zone, the remote goes back there (its spot, else its entry), once the layout that removed [old] is
     * done. A screen that moves the remote itself after removing a card wins: nothing happens unless the
     * remote is still where Android dropped it. Content changing never moves the remote to another zone.
     */
    private fun keepZone(old: View, dropped: View) {
        val z = zoneList.firstOrNull { it.last === old } ?: return
        if (z.contains(dropped)) return
        root.post {
            if (sheet != null || menuOpen || (currentFocus != null && currentFocus !== dropped)) return@post
            if (!focus(z)) dropped.takeIf { it.isAttachedToWindow }?.requestFocus()
        }
    }

    /** A zone over [root]; [set] gives its exits, entry and stepping */
    protected fun zone(name: String, root: View, set: Zone.() -> Unit = {}): Zone = Zone(name, root).apply(set)

    /** The page's zones, the remote starting in [start] */
    protected fun zones(start: Zone, vararg all: Zone) {
        zoneList.clear()
        zoneList += all
        if (start !in zoneList) zoneList += start
        startZone = start
    }

    /** a over b over c: ▲ ▼ link each to the next, both ways */
    protected fun stack(vararg z: Zone) {
        for (i in z.indices) {
            if (i > 0) { val above = z[i - 1]; z[i].up = Exit.To { above } }
            if (i < z.size - 1) { val below = z[i + 1]; z[i].down = Exit.To { below } }
        }
    }

    /**
     * Rows of posters (Home, Search): ▲ ▼ go to the same spot in the row above or below (that row
     * moves to the top), ◀ ▶ one poster along; past the first or last, the zone's exits.
     */
    protected fun rowsZone(name: String, rows: RecyclerView, set: Zone.() -> Unit = {}): Zone = zone(name, rows) {
        entry = { firstCard(rows) }
        step = { f, dir, _ -> stepRows(rows, f, dir) }
        set()
    }

    private fun innerList(box: View?): RecyclerView? =
        (box as? ViewGroup)?.let { b -> (0 until b.childCount).map { b.getChildAt(it) }.firstOrNull { it is RecyclerView } as? RecyclerView }

    private fun firstCard(rows: RecyclerView): View? {
        val lm = rows.layoutManager as? LinearLayoutManager ?: return null
        val p = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        return innerList(lm.findViewByPosition(p))?.getChildAt(0)
    }

    private fun stepRows(rows: RecyclerView, f: View, dir: Int): Boolean? {
        val box = rows.findContainingItemView(f) ?: return null
        val r = rows.getChildAdapterPosition(box)
        val list = innerList(box) ?: return null
        val card = list.findContainingItemView(f) ?: return null
        val c = list.getChildAdapterPosition(card)
        if (r == RecyclerView.NO_POSITION || c == RecyclerView.NO_POSITION) return true
        val rowCount = rows.adapter?.itemCount ?: 0
        val count = list.adapter?.itemCount ?: 0
        return when (dir) {
            View.FOCUS_UP -> (r > 0).also { if (it) focusCard(rows, r - 1, c) }
            View.FOCUS_DOWN -> (r < rowCount - 1).also { if (it) focusCard(rows, r + 1, c) }
            View.FOCUS_LEFT -> (c > 0).also { if (it) focusAt(list, c - 1) }
            else -> (c < count - 1).also { if (it) focusAt(list, c + 1) }
        }
    }

    /** Puts the remote on item [pos] of [list], scrolling to it first when it isn't laid out */
    protected fun focusAt(list: RecyclerView, pos: Int) {
        val v = list.findViewHolderForAdapterPosition(pos)?.itemView
        if (v != null && v.requestFocus()) return
        list.scrollToPosition(pos)
        list.post { list.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    /** Puts the remote on poster [col] of row [row] (or the row's last one), with that row at the top */
    protected fun focusCard(rows: RecyclerView, row: Int, col: Int) {
        val n = rows.adapter?.itemCount ?: 0
        if (row !in 0 until n) return
        fun inRow(list: RecyclerView): Boolean {
            val target = col.coerceIn(0, ((list.adapter?.itemCount ?: 1) - 1).coerceAtLeast(0))
            val v = list.findViewHolderForAdapterPosition(target)?.itemView ?: return false
            return v.requestFocus()
        }
        val box = rows.layoutManager?.findViewByPosition(row)
        val list = innerList(box)
        if (list != null && box!!.top == rows.paddingTop && inRow(list)) return
        (rows.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(row, 0)
        rows.post {
            val l = innerList(rows.layoutManager?.findViewByPosition(row)) ?: return@post
            if (inRow(l)) return@post
            val target = col.coerceIn(0, ((l.adapter?.itemCount ?: 1) - 1).coerceAtLeast(0))
            l.scrollToPosition(target)
            l.post { if (!inRow(l)) l.getChildAt(0)?.requestFocus() }
        }
    }

    /** Of these zones, the one the remote was in most recently (null when it was in none) */
    protected fun lastOf(vararg z: Zone): Zone? = z.filter { it.at > 0 && it.root.isShown }.maxByOrNull { it.at }

    /** The zone's content was replaced: the next visit uses its entry */
    protected fun forget(z: Zone) {
        z.last = null
        z.lastPos = androidx.recyclerview.widget.RecyclerView.NO_POSITION
        // a sheet or the menu closing over replaced content lands on the zone's entry, not the old card
        if (returnZone === z) returnTo = null
    }

    private fun back2page() { (lastZone ?: startZone)?.let { if (focus(it)) return }; firstFocus()?.requestFocus() }

    private fun refocusSheet(s: Sheet) { val l = sheetLast; if (l != null && l.isAttachedToWindow && l.isShown && s.contains(l) && l.requestFocus()) return; s.focusFirst() }

    private fun zoneOf(v: View): Zone? = zoneList.filter { it.contains(v) }.maxByOrNull { depth(it.root) }

    private fun depth(v: View): Int { var n = 0; var p: View? = v; while (p != null) { n++; p = p.parent as? View }; return n }

    private fun remember(z: Zone, v: View) {
        z.last = v
        z.at = android.os.SystemClock.uptimeMillis()
        (z.root as? androidx.recyclerview.widget.RecyclerView)?.let { rv ->
            rv.findContainingItemView(v)?.let { z.lastPos = rv.getChildAdapterPosition(it) }
        }
        lastZone = z
    }

    /** Puts the remote in [z]: where it was, else the zone's entry. False when the zone has nothing to land on. */
    fun focus(z: Zone): Boolean {
        if (!z.root.isShown) return false
        val l = z.last
        if (l != null && l.isAttachedToWindow && l.isShown && z.contains(l) && l.requestFocus()) return true
        val rv = z.root as? androidx.recyclerview.widget.RecyclerView
        val n = rv?.adapter?.itemCount ?: 0
        if (rv != null && z.lastPos in 0 until n) {
            val pos = z.lastPos
            rv.findViewHolderForAdapterPosition(pos)?.itemView?.let { if (it.requestFocus()) return true }
            rv.scrollToPosition(pos)
            rv.post { rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() ?: z.entry()?.requestFocus() }
            return true
        }
        return z.entry()?.requestFocus() == true
    }

    /** Takes [exit] from zone [from] going [dir]; [fresh] is a first press (not a held key) */
    private fun take(exit: Exit, dir: Int, from: Zone?, fresh: Boolean, depth: Int = 0) {
        when (exit) {
            Exit.Stay -> {}
            Exit.ToMenu -> if (fresh) openMenu()
            Exit.ToSheet -> if (fresh) from?.sheet?.invoke()?.let { openSheet(it) }
            is Exit.To -> {
                // a held ▲ ▼ stops at the zone's edge: leaving it takes a fresh press
                if (!fresh && (dir == View.FOCUS_UP || dir == View.FOCUS_DOWN) && !legacyHold()) return
                val z = exit.zone() ?: return
                if (!focus(z) && depth < 6) take(z.exit(dir), dir, z, fresh, depth + 1)
            }
            is Exit.Do -> exit.run()
        }
    }

    /** Something over the whole frame (Home's splash) */
    protected fun overlay(v: View) = root.addView(v, match())

    /** Adds a sheet (filters) to the frame; it opens from a zone whose ▶ exit is [Exit.ToSheet] */
    protected fun addSheet(s: Sheet) {
        root.addView(s.view, FrameLayout.LayoutParams(dp(Ui.SHEET_W), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END))
    }

    /** A sheet opened or closed: a panel beside it may change its surface */
    protected open fun onSheet(open: Boolean) {}

    fun openSheet(s: Sheet) {
        capture()
        sheet = s
        sheetLast = null
        s.show(true)
        paintShade()
        onSheet(true)
        s.focusFirst()
    }

    /** The remote goes back first, then the sheet hides: hidden while it held the remote, Android would drop it anywhere */
    fun closeSheet() {
        val s = sheet ?: return
        sheet = null
        sheetLast = null
        onSheet(false)
        restore()
        s.show(false)
        paintShade()
    }

    val sheetOpen get() = sheet != null

    /** The menu's entries again (the profile entry appears or changes with the household) */
    fun refreshMenu() { if (::menu.isInitialized) menu.shown() }

    fun openMenu() {
        capture()
        menuOpen = true
        menu.focus()
    }

    fun closeMenu() { menuOpen = false; restore() }

    private fun capture() {
        val f = currentFocus ?: return
        if (menu.contains(f) || sheet?.contains(f) == true) return
        returnTo = f
        returnZone = zoneOf(f)
    }

    /** Back where the remote was before the menu or a sheet took it */
    private fun restore() {
        val v = returnTo
        val z = returnZone
        returnTo = null
        returnZone = null
        if (v != null && v.isAttachedToWindow && v.isShown && v.requestFocus()) return
        if (z != null && focus(z)) return
        (lastZone ?: startZone)?.let { if (focus(it)) return }
        firstFocus()?.requestFocus()
    }

    /** A cover over the whole page (the splash): every key is swallowed while it shows */
    protected open fun covered(): Boolean = false

    /** Where the remote lands when the page has nothing to go back to */
    protected open fun firstFocus(): View? = startZone?.let { it.last?.takeIf { v -> v.isShown } ?: it.entry() }

    /** Whether an open sheet darkens the page (Discover); a title page moves its panel beside the sheet instead */
    protected open val sheetShade = true

    private fun paintShade() {
        shade.visibility = if (menu.isOpen || (sheet != null && sheetShade)) View.VISIBLE else View.GONE
    }

    /** A menu item: the Home pages switch in place on Home, the rest open their screen */
    protected open fun showArea(key: String): Boolean = false

    protected fun go(key: String) {
        if (showArea(key)) return
        when (key) {
            "profile" -> { ProfileUi.picker(this); return }
            "search" -> startActivity(Intent(this, SearchActivity::class.java))
            "discover" -> startActivity(Intent(this, DiscoverActivity::class.java))
            "live" -> { Live.open(this); return }
            "settings" -> startActivity(Intent(this, SettingsActivity::class.java))
            else -> startActivity(Intent(this, HomeActivity::class.java).putExtra("page", key).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        // one browse page replaces another; Home stays underneath them all
        if (topLevel && this !is HomeActivity) finish()
    }

    open fun back() {
        val f = currentFocus
        when {
            sheet != null -> closeSheet()
            menu.isOpen && !topLevel -> closeMenu()
            menu.isOpen -> askExit()
            else -> {
                val z = f?.let { zoneOf(it) }
                val b = z?.back
                when {
                    b != null -> take(b, View.FOCUS_LEFT, z, fresh = true)
                    topLevel -> openMenu()
                    else -> finish()
                }
            }
        }
    }

    private val hideExit = Runnable { exitNote.animate().alpha(0f).setDuration(200).withEndAction { exitNote.visibility = View.GONE }.start() }

    private fun askExit() {
        if (exitNote.visibility == View.VISIBLE) {
            // a clean close: the next launch starts fresh
            finishAffinity()
            exitNote.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
            return
        }
        exitNote.alpha = 0f
        exitNote.visibility = View.VISIBLE
        exitNote.animate().alpha(1f).setDuration(150).start()
        exitNote.removeCallbacks(hideExit)
        exitNote.postDelayed(hideExit, 3_000)
    }

    /**
     * Every arrow press is decided here, from the declared zones (nav-spec.md): inside a zone the remote
     * steps; at its edge the zone's exit decides. Android's search across the whole window never does.
     */
    /** Debug builds: the key's wait for the main thread, and the time until the next frame is drawn, as trace sections */
    private fun keyWait(event: KeyEvent) {
        val now = android.os.SystemClock.uptimeMillis()
        val wait = now - event.eventTime
        android.os.Trace.beginSection("mq.key ${event.keyCode} wait=${wait}ms"); android.os.Trace.endSection()
        val root = window.decorView
        val cookie = (now % Int.MAX_VALUE).toInt()
        android.os.Trace.beginAsyncSection("mq.keyToDraw", cookie)
        val l = object : android.view.ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                android.os.Trace.endAsyncSection("mq.keyToDraw", cookie)
                android.util.Log.i("Marquee", "key ${event.keyCode} pressed at ${event.eventTime}: waited $wait ms, drawn ${android.os.SystemClock.uptimeMillis() - event.eventTime} ms after the press")
                root.post { root.viewTreeObserver.removeOnDrawListener(this) }
            }
        }
        root.viewTreeObserver.addOnDrawListener(l)
        root.invalidate()
    }

    /**
     * Debug builds only: `am broadcast -a com.bchoor.marquee.HOLD --es key DOWN --ei n 8 --ei ms 60` holds the key like a remote:
     * one press, then n repeats (repeatCount 1..n) every ms, then the release. Each repeat logs what had the remote when it arrived
     * (tag MarqueeHold), so a held key that finds the remote nowhere shows as focus=null.
     */
    private fun legacyHold() = com.notdxbi.dxbi.tv.BuildConfig.DEBUG && debugProp("legacyhold") == "1"

    private var holdReceiver: android.content.BroadcastReceiver? = null
    override fun onStart() { super.onStart(); if (::menu.isInitialized) menu.shown(); if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) registerHold() }
    override fun onStop() { holdReceiver?.let { unregisterReceiver(it) }; holdReceiver = null; super.onStop() }

    private fun registerHold() {
        if (holdReceiver != null) return
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                val code = if (i.getStringExtra("key") == "UP") KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
                val n = i.getIntExtra("n", 8); val ms = i.getIntExtra("ms", 60).toLong()
                val t0 = android.os.SystemClock.uptimeMillis()
                for (k in 0..n) h.postDelayed({
                    val f = currentFocus
                    android.util.Log.i("MarqueeHold", "step $k focus=${if (f == null) "null" else (f.contentDescription ?: f.javaClass.simpleName)}")
                    dispatchKeyEvent(KeyEvent(t0, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, k))
                }, k * ms)
                h.postDelayed({
                    dispatchKeyEvent(KeyEvent(t0, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
                    android.util.Log.i("MarqueeHold", "done focus=${currentFocus?.let { it.contentDescription ?: it.javaClass.simpleName }}")
                }, (n + 1) * ms + 300)
            }
        }
        holdReceiver = r
        val f = android.content.IntentFilter("com.bchoor.marquee.HOLD")
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, android.content.Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // a cover (the splash) takes every key while it shows
        if (covered()) return true
        if (event.action != KeyEvent.ACTION_DOWN || !::menu.isInitialized) return super.dispatchKeyEvent(event)
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) keyWait(event)
        val code = event.keyCode
        val dir = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return super.dispatchKeyEvent(event)
        }
        // nothing has the remote (a removed card, rows still loading): the page puts it back, Android never picks
        var f = currentFocus
        // the remote on a bare list (Android parks it there while a card hands over its buttons) is as good as nowhere
        if (f is androidx.recyclerview.widget.RecyclerView && event.repeatCount > 0 && !legacyHold()) f = null
        if (f == null) {
            if (zoneList.isEmpty()) return super.dispatchKeyEvent(event)
            back2page()
            // a held key arriving while a card hands the remote over (a few ms) is not lost: the remote goes back and the step runs
            f = currentFocus?.takeIf { event.repeatCount > 0 && !legacyHold() && (dir == View.FOCUS_UP || dir == View.FOCUS_DOWN) } ?: return true
        }
        if (menu.contains(f)) return menu.key(code) { closeMenu() } || super.dispatchKeyEvent(event)
        val s = sheet
        if (s != null) {
            if (!s.contains(f)) { s.focusFirst(); return true }
            val next = s.next(f, dir)
            when {
                next != null -> next.requestFocus(dir)
                dir == View.FOCUS_LEFT && event.repeatCount == 0 -> closeSheet()
            }
            return true
        }
        if (zoneList.isEmpty()) return super.dispatchKeyEvent(event)
        val z = zoneOf(f) ?: run { (lastZone ?: startZone)?.let { focus(it) }; return true }
        // a text field keeps ◀ ▶ while its caret can still move
        if (f is android.widget.EditText && ((dir == View.FOCUS_LEFT && f.selectionStart > 0) || (dir == View.FOCUS_RIGHT && f.selectionEnd < f.length())))
            return super.dispatchKeyEvent(event)
        when (z.step?.invoke(f, dir, event)) {
            true -> return true
            false -> { take(z.exit(dir), dir, z, fresh = event.repeatCount == 0 && (dir != View.FOCUS_LEFT || event.eventTime - movedAt > 250)); return true }
            null -> {}
        }
        val next = f.focusSearch(dir)
        if (next != null && z.contains(next)) { next.requestFocus(dir); return true }
        val inner = (z.root as? ViewGroup)?.let { android.view.FocusFinder.getInstance().findNextFocus(it, f, dir) }
        if (inner != null) { inner.requestFocus(dir); return true }
        take(z.exit(dir), dir, z, fresh = event.repeatCount == 0 && (dir != View.FOCUS_LEFT || event.eventTime - movedAt > 250))
        return true
    }
}

/**
 * The side menu: icons on every page; ◀ at the left edge opens it with names. The current area is gold.
 * Search, Discover, Home, Live TV, Shows, Movies, Collections, My List, each plugin turned on in Settings
 * (its first letter in a ring), Settings.
 */
class SideMenu(private val act: PageActivity, private var here: String, private val pick: (String) -> Unit) {
    class Entry(val key: String, val icon: Int, val name: String, val drawable: android.graphics.drawable.Drawable? = null)

    private val entries = listOf(
        Entry("profile", 0, Plugins.profileLabel(Plugins.profile), LetterIcon(Plugins.profileLabel(Plugins.profile), act)),
        Entry("search", R.drawable.ic_mq_search, "Search"),
        Entry("discover", R.drawable.ic_mq_discover, "Discover"),
        Entry(HomeActivity.HOME, R.drawable.ic_mq_home, "Home"),
        Entry("live", R.drawable.ic_mq_live, "Live TV"),
        Entry(HomeActivity.SHOWS, R.drawable.ic_mq_tv, "Shows"),
        Entry(HomeActivity.MOVIES, R.drawable.ic_mq_movie, "Movies"),
        Entry(HomeActivity.COLLECTIONS, R.drawable.ic_mq_collections, "Collections"),
        Entry(HomeActivity.ANIME, R.drawable.ic_mq_anime, "Anime"),
        Entry(HomeActivity.MY_LIST, Icons.MY_LIST, "My List"),
    ) + Plugins.on.map { (id, name) -> Entry(Plugins.PAGE + id, 0, name, LetterIcon(name, act)) } + listOf(
        Entry("settings", R.drawable.ic_mq_settings, "Settings"),
    )
    private val items = LinkedHashMap<String, LinearLayout>()
    var isOpen = false
        private set

    val view: LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        // the icons sit centred in the 76 dp rail: 16 + 10 + 24 + 10 + 16
        setPadding(act.dp(16), 0, act.dp(16), 0)
        background = shutBackground()
        clipChildren = false
    }

    init {
        for (e in entries) {
            val item = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(act.dp(10), act.dp(7), act.dp(10), act.dp(7))
                isFocusable = true
                isClickable = true
                contentDescription = e.name
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), round(Ui.MENU_FOCUS, 6, act))
                    addState(intArrayOf(), round(Color.TRANSPARENT, 6, act))
                }
                addView(ImageView(act).apply { if (e.drawable != null) setImageDrawable(e.drawable) else setImageResource(e.icon) }, LinearLayout.LayoutParams(act.dp(24), act.dp(24)))
                addView(act.label(e.name, 17f, bold = true).apply { visibility = View.GONE; isDuplicateParentStateEnabled = true },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = act.dp(12) })
                setOnClickListener { pick(e.key) }
            }
            items[e.key] = item
            view.addView(item, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        shown()
        paint()
        avatar()
    }

    /** The active profile's Trakt picture in place of its letter ring */
    private fun avatar() {
        val url = Trakt.avatar(Plugins.profile).takeIf { it.isNotEmpty() } ?: return
        val img = items["profile"]?.getChildAt(0) as? ImageView ?: return
        coil3.SingletonImageLoader.get(act).enqueue(coil3.request.ImageRequest.Builder(act).data(url).size(act.dp(24))
            .transformations(coil3.transform.CircleCropTransformation())
            .target(onSuccess = { i -> img.setImageDrawable(i.asDrawable(act.resources)); img.imageTintList = null }).build())
    }

    private fun shutBackground() = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Ui.MENU_SHUT, Color.TRANSPARENT))
    private fun openBackground() = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Ui.MENU_OPEN, Ui.MENU_OPEN_MID, Color.TRANSPARENT))

    /** The menu's pages, as chosen in Settings (Shows, Movies, Collections, Anime, My List) */
    fun shown() {
        val prefs = act.getSharedPreferences("marquee", android.content.Context.MODE_PRIVATE)
        items["profile"]?.let { item ->
            item.visibility = if (Plugins.profiles.isNotEmpty()) View.VISIBLE else View.GONE
            val label = Plugins.profileLabel(Plugins.profile)
            item.contentDescription = label
            (item.getChildAt(1) as TextView).text = label
            if (Trakt.avatar(Plugins.profile).isEmpty()) (item.getChildAt(0) as ImageView).setImageDrawable(LetterIcon(label, act))
            else avatar()
        }
        for ((key, on) in listOf(HomeActivity.MOVIES to Prefs.showMovies, HomeActivity.COLLECTIONS to Prefs.showMovies, HomeActivity.SHOWS to Prefs.showShows,
            HomeActivity.ANIME to prefs.getBoolean("anime", false), HomeActivity.MY_LIST to Prefs.showLibrary))
            items[key]?.visibility = if (on) View.VISIBLE else View.GONE
    }

    fun mark(key: String) { here = key; paint() }

    /** Whether a page is in the menu (Settings can hide Shows, Movies, My List…) */
    fun visible(key: String) = items[key]?.visibility == View.VISIBLE

    /** Here is gold; the rest white, names grey until the remote is on them */
    private fun paint() {
        for ((key, item) in items) {
            val gold = key == here
            if (!(key == "profile" && Trakt.avatar(Plugins.profile).isNotEmpty())) (item.getChildAt(0) as ImageView).imageTintList = ColorStateList.valueOf(if (gold) Ui.WARN else Color.WHITE)
            (item.getChildAt(1) as TextView).setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(Color.WHITE, if (gold) Ui.WARN else Ui.MUTED)))
        }
    }

    fun contains(v: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === view) return true; p = p.parent as? View }
        return false
    }

    fun open(on: Boolean) {
        if (on == isOpen) return
        isOpen = on
        view.layoutParams = view.layoutParams.apply { width = act.dp(if (on) Ui.RAIL_OPEN else Ui.RAIL) }
        view.background = if (on) openBackground() else shutBackground()
        for (item in items.values) item.getChildAt(1).visibility = if (on) View.VISIBLE else View.GONE
    }

    /** The remote goes to the item for this page */
    fun focus() { (items[here]?.takeIf { it.visibility == View.VISIBLE } ?: items.values.first { it.visibility == View.VISIBLE }).requestFocus() }

    /** ▲ ▼ move through the items, ▶ goes back to the page */
    fun key(code: Int, close: () -> Unit): Boolean {
        val list = items.values.filter { it.visibility == View.VISIBLE }
        val i = list.indexOfFirst { it.isFocused }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> if (i > 0) list[i - 1].requestFocus()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (i in 0 until list.size - 1) list[i + 1].requestFocus()
            KeyEvent.KEYCODE_DPAD_RIGHT -> close()
            KeyEvent.KEYCODE_DPAD_LEFT -> {}
            else -> return false
        }
        return true
    }
}

/** A plugin's menu icon: its first letter in a ring, coloured by the menu's tint like the other icons */
internal class LetterIcon(name: String, ctx: android.content.Context) : android.graphics.drawable.Drawable() {
    private val letter = name.trim().take(1).lowercase()
    private val stroke = ctx.dp(2).toFloat()
    private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = stroke; color = Color.WHITE }
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = android.graphics.Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        val r = minOf(b.width(), b.height()) / 2f - stroke
        c.drawCircle(b.exactCenterX(), b.exactCenterY(), r, ring)
        text.textSize = r * 1.15f
        c.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.descent() + text.ascent()) / 2, text)
    }
    // the menu paints its icons with imageTintList (gold for the current page)
    private var tint: ColorStateList? = null
    override fun setTintList(t: ColorStateList?) { tint = t; paintTint(); invalidateSelf() }
    override fun isStateful() = tint?.isStateful == true
    override fun onStateChange(state: IntArray): Boolean { paintTint(); return true }
    private fun paintTint() { val c = tint?.getColorForState(state, Color.WHITE) ?: Color.WHITE; ring.color = c; text.color = c }
    override fun setAlpha(alpha: Int) { ring.alpha = alpha; text.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { ring.colorFilter = cf; text.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * The page line, at the top of a browse page that has controls (Search, Discover): every part on one
 * centre line, 11 dp apart, starting at the content edge. A part given [push] goes to the right end.
 */
class PageLine(private val ctx: android.content.Context) {
    val view: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    fun add(v: View, push: Boolean = false, width: Int = ViewGroup.LayoutParams.WRAP_CONTENT): PageLine {
        // bare words on the line ("43 results", "Recent") sit on the hero's art: a soft shadow keeps them readable on bright art
        if (v is TextView && v.background == null) v.setShadowLayer(ctx.dp(4).toFloat(), 0f, 0f, android.graphics.Color.argb(230, 0, 0, 0))
        if (push) view.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        view.addView(v, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (view.childCount > 0 && !push) marginStart = ctx.dp(11)
        })
        return this
    }
}

/** The page's name on the page line (Discover) */
fun android.content.Context.pageTitle(text: String) = label(text, 20f, bold = true)

/**
 * Tabs: one rounded track, the chosen tab peach (Discover: Browse · Like these).
 * [pick] gets the tab's index on OK.
 */
class Tabs(ctx: android.content.Context, names: List<String>, chosen: Int, private val pick: (Int) -> Unit) {
    private val tabs = mutableListOf<TextView>()
    val view: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = round(Ui.FILL, 19, ctx)
        setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
        clipChildren = false
        clipToPadding = false
    }

    init {
        names.forEachIndexed { i, n ->
            val t = ctx.label(n, 12f, bold = true).apply {
                setPadding(ctx.dp(10), ctx.dp(3), ctx.dp(10), ctx.dp(3))
                background = ringed(Color.TRANSPARENT, Ui.PEACH, 19, ctx)
                setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(Ui.BG, Ui.MUTED)))
                setOnClickListener { choose(i); pick(i) }
                focusGrow(Ui.PILL_GROW)
            }
            tabs += t
            view.addView(t)
        }
        choose(chosen)
    }

    fun choose(i: Int) { tabs.forEachIndexed { j, t -> t.isSelected = j == i } }
    fun focus() { tabs.firstOrNull { it.isSelected }?.requestFocus() }
}

/**
 * A pill on a line: Discover's filter summary ("Movies · Sci-Fi · 2010s ▶"), the sources' filter
 * ("All · Any quality ▶"), a recent search. Parts are joined by muted dots; [arrow] adds the ▶ that
 * says it opens a sheet. [on] paints it peach (a filter is set).
 */
fun android.content.Context.pill(parts: List<String>, arrow: Boolean = false, sizeSp: Float = 12f, on: Boolean = false, icon: Int? = null, quiet: Boolean = false): TextView =
    label("", sizeSp, bold = true).apply {
        // the room around the words grows with them: 12 sp -> 10 / 4 dp, 10 sp -> 9 / 3 dp
        val h = kotlin.math.round(sizeSp * 0.85f).toInt()
        val v = kotlin.math.round(sizeSp / 3f).toInt()
        setPadding(dp(h), dp(v), dp(h), dp(v))
        // quiet: muted words at rest (the sources' filter summary), the text colour once a filter is on
        if (quiet) tag = QUIET
        isFocusable = true
        isClickable = true
        if (icon != null) {
            val d = androidx.core.content.ContextCompat.getDrawable(context, icon)!!.mutate()
            val size = (sizeSp * resources.displayMetrics.scaledDensity).toInt()
            d.setBounds(0, 0, size, size)
            setCompoundDrawablesRelative(d, null, null, null)
            compoundDrawablePadding = dp(7)
        }
        setPillText(parts, arrow, on)
        focusGrow(Ui.PILL_GROW)
    }

private const val QUIET = "marquee-quiet-pill"

fun TextView.setPillText(parts: List<String>, arrow: Boolean = false, on: Boolean = false) {
    val fg = if (on) Ui.BG else if (tag == QUIET) Ui.MUTED else Ui.TEXT
    val soft = if (on) Ui.BG else Ui.MUTED
    val s = SpannableStringBuilder()
    parts.filter { it.isNotEmpty() }.forEachIndexed { i, p ->
        if (i > 0) { val a = s.length; s.append("  ·  "); s.setSpan(ForegroundColorSpan(soft), a, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        s.append(p)
    }
    if (arrow) { val a = s.length; s.append("  ▶"); s.setSpan(ForegroundColorSpan(if (on) Ui.BG else Ui.PEACH), a, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    text = s
    setTextColor(fg)
    compoundDrawablesRelative[0]?.setTint(if (on) Ui.BG else Ui.MUTED)
    background = ringed(if (on) Ui.PEACH else Ui.FILL, if (on) Ui.PEACH else Ui.FILL, 19, context)
}

/** A chip in a sheet or a pill row: [on] is the chosen one (peach). Focused: the white ring. */
fun android.content.Context.chipOf(text: String, sizeSp: Float = 13f): TextView = label(text, sizeSp, bold = true).apply {
    setPadding(dp(11), dp(5), dp(11), dp(5))
    background = ringed(Ui.CHIP, Ui.PEACH, 19, this@chipOf)
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(Ui.BG, Ui.TEXT)))
    focusGrow(Ui.PILL_GROW)
}

/** A background that is [rest] (or [chosen] when selected) with the 2 dp white focus ring when the remote is on it */
fun ringed(rest: Int, chosen: Int, radiusDp: Int, ctx: android.content.Context) = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_selected), round(chosen, radiusDp, ctx, 2, Color.WHITE))
    addState(intArrayOf(android.R.attr.state_focused), round(Ui.FILL_FOCUSED, radiusDp, ctx, 2, Color.WHITE))
    addState(intArrayOf(android.R.attr.state_selected), round(chosen, radiusDp, ctx))
    addState(intArrayOf(), round(rest, radiusDp, ctx))
}

/** Lays its children out in lines that wrap, like words (a sheet's chips) */
class Flow(ctx: android.content.Context, private val gapDp: Int = 5) : ViewGroup(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val gap = dp(gapDp)
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            measureChild(c, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), heightMeasureSpec)
            if (x > 0 && x + c.measuredWidth > max) { x = 0; y += line + gap; line = 0 }
            x += c.measuredWidth + gap
            line = maxOf(line, c.measuredHeight)
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), y + line + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val max = r - l - paddingLeft - paddingRight
        val gap = dp(gapDp)
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            if (x > 0 && x + c.measuredWidth > max) { x = 0; y += line + gap; line = 0 }
            c.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + c.measuredWidth, paddingTop + y + c.measuredHeight)
            x += c.measuredWidth + gap
            line = maxOf(line, c.measuredHeight)
        }
    }
}

/**
 * The filter sheet: 330 dp from the right, flat (no shadow), the page darkened and showing through. A title,
 * then groups of chips (each group's label in small capitals). The list behind updates as chips are picked.
 * The same sheet for sources and for Discover.
 */
class Sheet(private val ctx: android.content.Context, title: String) {
    private val holder = View(ctx).apply { isFocusable = false }
    private val heading = ctx.label(title, 18f, bold = true)
    private val body = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3))
    }
    val view: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setBackgroundColor(Ui.SHEET)
        setPadding(ctx.dp(18), ctx.dp(22), ctx.dp(18), ctx.dp(22))
        tag = TAG
        addView(heading)
        addView(vScroll(ctx, body), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = ctx.dp(12) })
        // holds the remote while the chips are rebuilt, so it never slips out to the page
        addView(holder, LinearLayout.LayoutParams(1, 1))
    }
    /** "Filter sources", or "Filter releases" in Download */
    fun title(text: String) { heading.text = text }
    /** The chip the remote was on when the sheet was rebuilt: (group, option) */
    private var keep: Pair<String, Int>? = null
    private val groupsBuilt = mutableListOf<Pair<String, List<View>>>()

    /** Empties the sheet to rebuild it; the chip the remote is on gets it back once its group is added again */
    fun clear() {
        val f = view.findFocus()
        keep = f?.let { v -> groupsBuilt.firstNotNullOfOrNull { (g, chips) -> chips.indexOf(v).takeIf { it >= 0 }?.let { g to it } } }
        if (f != null) { holder.isFocusable = true; holder.requestFocus() }
        groupsBuilt.clear()
        body.removeAllViews()
        if (f != null) view.post {
            if (holder.isFocused) focusFirst()
            holder.isFocusable = false
        }
    }

    /**
     * One group: its label, then its chips. [isOn] says which are chosen; [pick] runs on OK and the
     * group is repainted (single choice or switches, as the screen decides in [pick]).
     */
    fun group(name: String, options: List<String>, isOn: (Int) -> Boolean, pick: (Int) -> Unit) {
        body.addView(ctx.label(name.uppercase(), 10f, Ui.MUTED, bold = true).apply { letterSpacing = 0.1f },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = if (body.childCount == 0) 0 else ctx.dp(12) })
        val flow = Flow(ctx).apply { clipChildren = false; clipToPadding = false }
        val chips = options.mapIndexed { i, o -> ctx.chipOf(o).apply { isSelected = isOn(i) } }
        chips.forEachIndexed { i, c ->
            c.setOnClickListener { pick(i); chips.forEachIndexed { j, other -> other.isSelected = isOn(j) } }
            flow.addView(c)
        }
        body.addView(flow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(5) })
        groupsBuilt += name to chips
        keep?.let { (g, i) -> if (g == name) { keep = null; chips.getOrNull(i.coerceAtMost(chips.size - 1))?.requestFocus(); holder.isFocusable = false } }
    }

    /**
     * A multi-select group (Bikram, 2026-11-29: the filter framework). Nothing ticked means all; OK
     * ticks or unticks one chip, any number per group, and the ticked chips are an include list.
     * [ticked] reads what's ticked now; [changed] gets the new set. No "Any" chip: none ticked is all.
     */
    fun multi(name: String, options: List<String>, ticked: () -> Set<String>, changed: (Set<String>) -> Unit) =
        group(name, options, { options[it] in ticked() }) { i ->
            val now = ticked().toMutableSet()
            if (!now.remove(options[i])) now.add(options[i])
            changed(now)
        }

    /**
     * A single-option group (the filter framework): exactly one chip is chosen. The first option is the
     * catch-all ("Any year", "Any score") and is where the group starts. [chosen] is the chosen index.
     */
    fun single(name: String, options: List<String>, chosen: () -> Int, choose: (Int) -> Unit) =
        group(name, options, { it == chosen() }) { i -> if (i != chosen()) choose(i) }

    /**
     * The next chip going [dir] from [from], never outside the sheet: ◀ ▶ along a line, ▲ ▼ to the
     * nearest chip on the line above or below. Null at an edge.
     */
    fun next(from: View, dir: Int): View? {
        val all = ArrayList<View>().also { body.addFocusables(it, View.FOCUS_DOWN) }.filter { it.visibility == View.VISIBLE && it !== from }
        // positions in the body's own layout, so chips scrolled out of view are measured whole
        fun box(v: View) = android.graphics.Rect(0, 0, v.width, v.height).also { body.offsetDescendantRectToMyCoords(v, it) }
        val r = box(from)
        val n = when (dir) {
            // along the chip line only: a chip whose middle sits within this one's height
            View.FOCUS_LEFT, View.FOCUS_RIGHT -> all.map { it to box(it) }
                .filter { (_, b) -> b.centerY() in r.top..r.bottom && (if (dir == View.FOCUS_LEFT) b.centerX() < r.centerX() else b.centerX() > r.centerX()) }
                .minByOrNull { (_, b) -> kotlin.math.abs(b.centerX() - r.centerX()) }?.first
            // the nearest line above or below, then the chip on it nearest in x
            else -> {
                val side = all.map { it to box(it) }.filter { (_, b) -> if (dir == View.FOCUS_UP) b.bottom <= r.top else b.top >= r.bottom }
                val lineY = (if (dir == View.FOCUS_UP) side.maxOfOrNull { it.second.centerY() } else side.minOfOrNull { it.second.centerY() })
                side.filter { lineY != null && kotlin.math.abs(it.second.centerY() - lineY) < r.height() / 2 }
                    .minByOrNull { (_, b) -> kotlin.math.abs(b.centerX() - r.centerX()) }?.first
            }
        }
        if (n == null && dir == View.FOCUS_UP) (body.parent as? android.widget.ScrollView)?.smoothScrollTo(0, 0)
        return n
    }

    /** Any other line in the sheet (a picker that opens a list) */
    fun line(v: View) { body.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(12) }) }

    fun show(on: Boolean) { view.visibility = if (on) View.VISIBLE else View.GONE }

    fun focusFirst() {
        fun first(g: ViewGroup): View? {
            for (i in 0 until g.childCount) {
                val c = g.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                if (c.isFocusable && c.isSelected) return c
                if (c is ViewGroup) first(c)?.let { return it }
            }
            for (i in 0 until g.childCount) {
                val c = g.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                if (c.isFocusable) return c
                if (c is ViewGroup) first(c)?.let { return it }
            }
            return null
        }
        first(body)?.requestFocus()
    }

    fun contains(v: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === view) return true; p = p.parent as? View }
        return false
    }

    companion object {
        private const val TAG = "marquee-sheet"
        fun isSheet(v: View): Boolean {
            var p: View? = v
            while (p != null) { if (p.tag == TAG) return true; p = p.parent as? View }
            return false
        }
    }
}

/**
 * One meta line: the parts side by side, 9 dp apart, all on one centre line. The year is white,
 * the rest muted; an IMDb or TMDB score has its number in white; Rotten Tomatoes is red.
 */
class MetaLine(private val ctx: android.content.Context, private val sizeSp: Float = 13f) {
    val view: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // its height is kept while empty, so nothing under it moves
        minimumHeight = (sizeSp * ctx.resources.displayMetrics.scaledDensity * 1.2f).toInt()
    }

    /** [lead]: the first part (a year, "8 films") in white; an episode's running time stays muted */
    fun set(parts: List<String>, lead: Boolean = true) {
        view.removeAllViews()
        parts.filter { it.isNotBlank() }.forEachIndexed { i, p ->
            val t = when {
                i == 0 && lead && p.first().isDigit() -> ctx.label(p, sizeSp, Ui.TEXT, bold = true)
                p.startsWith("🍅") -> ctx.label(p, sizeSp, Ui.RT, bold = true)
                // Metacritic as a small MC chip and its score, so it fits a long line (Bikram, 2026-11-29)
                p.startsWith("Metacritic ") -> LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(ctx.badge("MC", Badge.MC))
                    addView(ctx.label(p.removePrefix("Metacritic "), sizeSp, Ui.TEXT, bold = true),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(4) })
                }
                p.startsWith("EXT ") -> ctx.badge(p, Badge.EXTENDED)
                p.startsWith("IMDb ") || p.startsWith("TMDB ") -> ctx.label(SpannableStringBuilder(p).apply {
                    setSpan(ForegroundColorSpan(Ui.TEXT), p.indexOf(' ') + 1, p.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), p.indexOf(' ') + 1, p.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }, sizeSp, Ui.MUTED)
                else -> ctx.label(p, sizeSp, Ui.MUTED)
            }
            view.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = ctx.dp(9) })
        }
    }

    companion object {
        /** "2024 · 2h 46m · PG-13 · IMDb 8.5 · 🍅 92%" from a title's details and its OMDb scores */
        fun of(year: String, runtime: String, cert: String, imdb: String, item: Item?, scoreName: String = "IMDb"): List<String> {
            val o = item?.let { Omdb.known(it.id) }
            // a show's details often carry no IMDb rating: OMDb's, then the catalog's
            val score = imdb.takeIf { it.isNotEmpty() && it != "null" } ?: o?.imdb?.takeIf { it.isNotEmpty() } ?: item?.rating.orEmpty()
            return listOf(year, runtime, cert,
                score.takeIf { it.isNotEmpty() && it != "null" && Prefs.showImdb }?.let { "$scoreName $it" }.orEmpty(),
                o?.rt?.takeIf { it.isNotEmpty() && Prefs.showRt }?.let { "🍅 $it" }.orEmpty(),
                o?.mc?.takeIf { it.isNotEmpty() && Prefs.showMc }?.let { "Metacritic $it" }.orEmpty())
        }
    }
}

/**
 * The hero on every browse page (Home, Search, Discover): the focused title's art top right, fading
 * into the page, and on the left its logo (or name), one meta line, a two-line plot and the three
 * keys. Every line keeps its height, so the rows under it never move.
 */
class Hero(private val act: AppCompatActivity, private val tmdbScore: Boolean = false) {
    private val backdrop = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    /** The art, for the frame's top right corner */
    val art: FrameLayout = FrameLayout(act).apply {
        addView(backdrop, match())
        // the mock-up's fades: navy at the left edge to clear by 55%, and navy at the bottom to clear by 45%
        addView(View(act).apply { background = fade(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Ui.BG, Ui.ART_FADE, Color.TRANSPARENT), floatArrayOf(0f, 0.22f, 0.55f)) }, match())
        addView(View(act).apply { background = fade(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Ui.BG, Color.TRANSPARENT), floatArrayOf(0f, 0.45f)) }, match())
    }
    private val name = act.label("", 34f, bold = true).apply { letterSpacing = 0.18f; isAllCaps = true }
    private val logo = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.INVISIBLE }
    private val meta = MetaLine(act)
    private val plot = act.label("", 14f, lines = 2, reserve = true).apply { setLineSpacing(0f, 1.15f) }
    val keys = act.keyHints("OK" to "Details", "PLAY" to "Play now", "Hold OK" to "Trailer & more")

    val view: LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        val head = FrameLayout(act)
        head.addView(name, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        head.addView(logo, FrameLayout.LayoutParams(act.dp(230), act.dp(64), Gravity.BOTTOM or Gravity.START))
        addView(head, LinearLayout.LayoutParams(act.dp(Ui.HERO_W), act.dp(64)))
        addView(meta.view, LinearLayout.LayoutParams(act.dp(Ui.HERO_W), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(6) })
        addView(plot, LinearLayout.LayoutParams(act.dp(440), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(6) })
        addView(keys, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(8) })
    }

    private var shown: String? = null
    private var job: Job? = null

    fun clear(hint: String = "") {
        shown = null
        job?.cancel()
        name.text = hint
        logo.visibility = View.INVISIBLE
        name.visibility = View.VISIBLE
        meta.set(emptyList())
        plot.text = ""
        backdrop.setImageDrawable(null)
        // no title, no keys to name: hidden, not gone, so the rows under the hero never move
        keys.visibility = View.INVISIBLE
    }

    /** What the card knows shows at once; runtime, rating and plot come from its details after a short rest */
    fun show(item: Item) {
        // a person's talk-show appearances are several episodes of one show: same id, own videoId
        val key = item.id + "|" + item.videoId
        if (shown == key) return
        shown = key
        job?.cancel()
        keys.visibility = View.VISIBLE
        name.text = item.name
        name.visibility = View.VISIBLE
        logo.visibility = View.INVISIBLE
        val id = item.id.substringBefore(':')
        if (id.startsWith("tt")) logo.load("https://images.metahub.space/logo/medium/$id/img") {
            listener(onSuccess = { _, _ -> if (shown == key) { logo.visibility = View.VISIBLE; name.visibility = View.INVISIBLE } })
        }
        if (item.type == Live.TYPE) { showLive(item); return }
        backdrop.load(backdropFor(item))
        plot.text = item.description
        if (item.type == Collections.TYPE) { showCollection(item); return }
        val scoreName = if (tmdbScore) "TMDB" else "IMDb"
        meta.set(MetaLine.of(Session.yearOf(item), "", "", item.rating, item, scoreName) + item.subtitle)
        job = act.lifecycleScope.launch {
            delay(250)
            val m = Session.meta(item.type, item.id) ?: return@launch
            if (shown != key) return@launch
            // the card's own note (the episode, "Coming") stays after the details arrive
            fun paint() {
                meta.set(MetaLine.of(m.optString("releaseInfo", m.optString("year")).takeIf { it != "null" }.orEmpty().ifEmpty { Session.yearOf(item) },
                    m.optString("runtime").takeIf { it != "null" }.orEmpty(), "",
                    if (tmdbScore) item.rating else m.optString("imdbRating").takeIf { it.isNotEmpty() && it != "null" } ?: item.rating, item, scoreName) + item.subtitle)
            }
            paint()
            Omdb.fetch(item.id) { if (shown == key) paint() }
            if (plot.text.isNullOrEmpty()) m.optString("description").takeIf { it.isNotEmpty() && it != "null" }?.let { plot.text = it }
        }
    }

    /** A Live TV channel: its group and what's on now (when the guide has it); OK plays it */
    private fun showLive(item: Item) {
        backdrop.setImageDrawable(null)
        val now = Live.byId(item.id)?.let { Epg.nowNext(it.tvg).first }
        meta.set(listOfNotNull(item.subtitle.ifEmpty { null }, now?.let { "Now: ${it.title}" }))
        plot.text = now?.sub.orEmpty()
        keys.visibility = View.INVISIBLE
    }

    /** A collection: how many films, their years, and how far you are */
    private fun showCollection(item: Item) {
        meta.set(emptyList())
        job = act.lifecycleScope.launch {
            val films = Collections.films(item.id)
            if (shown != item.id + "|" + item.videoId || films.isEmpty()) return@launch
            val s = Collections.standing(films)
            meta.set(listOf("${s.total} films", Collections.years(films)))
            if (plot.text.isNullOrEmpty()) plot.text = Collections.known(item.id)?.description.orEmpty()
        }
    }
}

/**
 * A browse page's layout: the hero's art top right, then down the left from the content edge (92 dp):
 * the page line (if any), the hero, and 12 dp under it the page's rows or grid, to the bottom.
 */
fun PageActivity.browseLayout(line: PageLine?, hero: Hero, body: View, second: View? = null): FrameLayout = FrameLayout(this).apply {
    val artH = dp(if (line == null) Ui.ART_H else Ui.ART_H_LINE)
    addView(hero.art, FrameLayout.LayoutParams(dp(Ui.ART_W), artH, Gravity.TOP or Gravity.END))
    val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
    if (line != null) column.addView(line.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(Ui.LINE_H)).apply {
        topMargin = dp(Ui.LINE_TOP); marginStart = dp(Ui.EDGE); marginEnd = dp(Ui.LINE_END)
    })
    // a second line under the page line (Like these: the titles picked), the hero lower by as much
    if (second != null) column.addView(second, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(Ui.SECOND_H)).apply {
        topMargin = dp(Ui.SECOND_TOP - Ui.LINE_TOP - Ui.LINE_H); marginStart = dp(Ui.EDGE); marginEnd = dp(Ui.LINE_END)
    })
    val heroTop = when {
        line == null -> Ui.HERO_TOP
        second == null -> Ui.HERO_TOP_LINE - Ui.LINE_TOP - Ui.LINE_H
        else -> Ui.HERO_TOP_SECOND - Ui.SECOND_TOP - Ui.SECOND_H
    }
    column.addView(hero.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(heroTop); marginStart = dp(Ui.EDGE)
    })
    // rows and grids lay out their own first item at the content edge (they scroll under the menu's icons)
    column.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(Ui.ROWS_GAP); marginStart = dp(Ui.RAIL) })
    addView(column, match())
}

/** A fade with its colours at given points (0 to 1) along it, as the mock-up's gradients are drawn */
fun fade(o: GradientDrawable.Orientation, colors: IntArray, at: FloatArray) = GradientDrawable(o, colors).apply {
    if (android.os.Build.VERSION.SDK_INT >= 29) setColors(colors, at)
}

/** A text that says what a page is doing ("Searching…", "Nothing found"): in the hero's place */
fun android.content.Context.statusLabel() = label("", 14f, Ui.MUTED)


/**
 * A row of pills to pick one from (a show's seasons): up to 6 they read "Season 2"; from 7 on they
 * read "S12" and the one under the remote is spelled out, with "16 of 36" after the row. The row
 * scrolls inside its own width and keeps room on every side for the focused pill's ring and grow.
 */
class PillRow(private val ctx: android.content.Context, private val pick: (Int) -> Unit) {
    private val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // room for the focused pill: (grow - 1) x height / 2 + the 2 dp ring, on every side
        setPadding(0, ctx.dp(4), 0, ctx.dp(4))
    }
    private val scroller = hScroll(ctx, row, edge = EDGE)
    private val count = ctx.label("", 11f, Ui.MUTED)
    private var names: List<String> = emptyList()
    private var short: List<String> = emptyList()
    private var chosen = 0
    private val shortened get() = names.size >= SHORT_FROM

    val view: LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // the first pill starts at the column's edge: the scroller's fade sits outside it
        addView(scroller, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = -ctx.dp(EDGE) })
        addView(count, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(4) })
    }

    /** [names] spelled out ("Season 16", "Specials"), [short] the same in brief ("S16", "Specials") */
    fun set(names: List<String>, short: List<String>, chosen: Int) {
        this.names = names; this.short = short; this.chosen = chosen
        row.removeAllViews()
        names.forEachIndexed { i, n ->
            row.addView(ctx.chipOf(if (shortened) short[i] else n, 12f).apply {
                setPadding(ctx.dp(11), ctx.dp(4), ctx.dp(11), ctx.dp(4))
                isSelected = i == chosen
                setOnClickListener { pick(i) }
                val grow = onFocusChangeListener
                setOnFocusChangeListener { v, has ->
                    grow?.onFocusChange(v, has)
                    if (shortened) (v as TextView).text = if (has) n else short[i]
                    if (has) { paintCount(i); pick(i) }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = ctx.dp(6) })
        }
        paintCount(chosen)
        row.post { row.getChildAt(chosen)?.let { scroller.scrollTo((it.left - it.width - ctx.dp(6)).coerceAtLeast(0), 0) } }
    }

    fun choose(i: Int) {
        chosen = i
        for (j in 0 until row.childCount) row.getChildAt(j).isSelected = j == i
        paintCount(i)
    }

    /** The chosen pill, for the remote to land on */
    fun chosenView(): View? = row.getChildAt(chosen)

    fun contains(v: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === view) return true; p = p.parent as? View }
        return false
    }

    private fun paintCount(i: Int) {
        count.text = if (shortened) "${i + 1} of ${names.size}" else ""
        count.visibility = if (shortened) View.VISIBLE else View.GONE
    }

    companion object {
        private const val EDGE = 12
        const val SHORT_FROM = 7
    }
}
