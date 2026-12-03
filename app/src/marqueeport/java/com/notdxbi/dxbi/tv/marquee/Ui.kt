package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.nuvio.tv.R

/** Marquee's look, in one place */
object Ui {
    const val BG = 0xFF0B1026.toInt() // brand navy
    const val SURFACE = 0xFF141A36.toInt()
    const val SURFACE_2 = 0xFF1F2647.toInt()
    const val TEXT = 0xFFF2F3F5.toInt()
    const val MUTED = 0xFFA3A8B3.toInt()
    const val ACCENT = 0xFFFF8A3D.toInt() // brand tangerine
    const val PEACH = 0xFFFFD9C2.toInt()
    const val GO = 0xFF6FE3BC.toInt()
    const val GO_BG = 0xFF173A30.toInt()
    const val WARN = 0xFFF5C46A.toInt()
    const val WARN_BG = 0xFF3A2F1E.toInt()
    /** A source found dead: the red DOWN chip on its card */
    const val DOWN = 0xFFD64545.toInt()
    /** Every button at rest: one see-through grey, the same everywhere (focused buttons turn white) */
    const val BUTTON = 0x7376808A
    /** The main action (Play) and a chosen chip: lighter, with the same see-through */
    const val BUTTON_MAIN = 0x73B4BCC8
    /** A panel over the page, the picture showing through (lists, the quick menu) */
    const val PANEL = 0xB30B1026.toInt()
    /** A side sheet over a list (filters): darker, the picture still showing through */
    const val SHEET = 0xCC0B1026.toInt()
    /** A panel beside an open sheet: almost solid, so the list under it never shows through */
    const val SHEET_PANEL = 0xF50B1026.toInt()
    // the add-on a source came from, one colour each (Bikram, 2026-11-27)
    const val EMBY = 0xFF2E7D5B.toInt()
    const val TORRENTIO = 0xFF5B4BB5.toInt()
    const val AIOSTREAMS = 0xFF1E6E8C.toInt()
    const val DOWNLOADS = 0xFF9A5B12.toInt()
    /** Source cards: one chip colour per provider (Bikram, 2026-11-30) */
    const val REAL_DEBRID = 0xFF2A5FA8.toInt()
    const val TORBOX = 0xFF5B4BB5.toInt()
    const val EASYNEWS = 0xFF1E6E8C.toInt()
    const val USENET = 0xFF9A5B12.toInt()
    /** How much a focused poster or card grows: little, so it never crowds the row's title */
    const val GROW = 1.04f
    /** How much a focused pill, tab or chip grows */
    const val PILL_GROW = 1.06f

    // ---- Surfaces: nothing outside Ui.kt and Frame.kt picks a colour ----
    /** A pill or tab track at rest (Discover's summary, the tabs) */
    const val FILL = 0x12FFFFFF
    /** A chip at rest (sheets, season pills, recent searches) */
    const val CHIP = 0x14FFFFFF
    /** A pill or chip with the remote on it (under the white ring) */
    const val FILL_FOCUSED = 0x22FFFFFF
    /** The page behind an open menu */
    const val SCRIM = 0x99000000.toInt()
    /** The menu item with the remote on it */
    const val MENU_FOCUS = 0x33FFFFFF
    /** The shut menu's fade, and the open menu's */
    const val MENU_SHUT = 0xE60B1026.toInt()
    const val MENU_OPEN = 0xFA0B1026.toInt()
    const val MENU_OPEN_MID = 0xEE0B1026.toInt()
    /** The hero art's fade at 22% of its width */
    const val ART_FADE = 0xCC0B1026.toInt()
    /** A list row at rest (episodes, films): the panel's navy */
    const val ROW = 0xB30B1026.toInt()
    /** Rotten Tomatoes red */
    const val RT = 0xFFFF6B5B.toInt()
    /** IMDb's own yellow, for the IMDb chip on a collection's films (mock A2) */
    const val IMDB = 0xFFF5C518.toInt()
    /** Metacritic's green, for its MC chip */
    const val MC = 0xFF66CC33.toInt()
    /** Small words on a white (focused) pill: "· Your copy · 4K DV" */
    const val SUB_ON_WHITE = 0xFF5A6080.toInt()
    /** Title pages: the header icons, the sources panel and the left column */
    const val TITLE_ICON = 34
    const val PANEL_W = 420
    const val PANEL_W_BESIDE = 400
    const val PANEL_MARGIN = 16
    const val TITLE_LEFT_W = 408
    /** A collection (mock A2): the films' list, from the page line down, and the narrower sources panel */
    const val COLL_LIST_W = 510
    const val COLL_LIST_TOP = 44
    /** A collection's banner (mock A3): its artwork, shown while the first film is chosen */
    const val COLL_BANNER_H = 124
    const val COLL_LIST_BOTTOM = 28
    const val COLL_PANEL_W = 330
    /** The movie page (mock 2026-11-28): a wider left column under a 16:9 banner, a narrower sources panel */
    const val TITLE_LEFT_W_MOVIE = 456
    const val PANEL_W_MOVIE = 380
    const val MOVIE_BANNER_H = 256
    /** Thumbs up (green) and thumbs down (red), filled while set */
    const val THUMB_UP = GO
    const val THUMB_DOWN = 0xFFFF5A5A.toInt()
    /** Title pages: the poster in the header, and the left column's top and bottom */
    const val TITLE_POSTER_W = 92
    const val TITLE_POSTER_H = 138
    const val TITLE_TOP = 18
    const val TITLE_BOTTOM = 16
    /** The picture under a title page: navy on the left, clearing to the right, and navy at the bottom */
    val TITLE_FADE = intArrayOf(BG, 0xF00B1026.toInt(), 0x990B1026.toInt(), 0x330B1026, 0x550B1026)
    val TITLE_FADE_AT = floatArrayOf(0f, 0.30f, 0.52f, 0.75f, 1f)
    const val TITLE_FADE_BOTTOM = 0xCC0B1026.toInt()
    /** The foot of a collection's banner, under its words (mock A3) */
    const val BANNER_FADE = 0xF20B1026.toInt()
    /** Long words on a title page (a plot), and a show's short description */
    const val DESC = 0xFFDFE2EA.toInt()
    const val SDESC = 0xFFD5D8E0.toInt()
    /** A progress bar's track: under a collection's header, and on an episode's picture */
    const val TRACK = 0x22FFFFFF
    /** Loading bars (skeletons) */
    const val SKELETON = 0x1AFFFFFF
    const val TRACK_ON_PICTURE = 0x33FFFFFF
    /** Source cards: the picture pills, the tags, and your own copy's green card */
    const val HDR = 0xFF7FB2FF.toInt()
    const val SDR_PILL = 0x22FFFFFF
    const val TAG = 0x1AFFFFFF
    const val TAG_STRONG = 0x2AFFFFFF
    const val IMAX = 0xFF7B5CFF.toInt()
    const val EMBY_CARD_END = 0xFF14302A.toInt()
    const val EMBY_CARD_LINE = 0x556FE3BC
    // ---- Live TV, Settings and the splash (moved here from their screens) ----
    const val OVER_LIVE = 0xD90B1026.toInt()
    const val LIVE_SEE_2 = 0x990B1026.toInt()
    const val ON_WHITE_ACCENT = 0xFF7A3D12.toInt()
    const val LIVE_RED = 0xFFE5484D.toInt()
    const val LIVE_CHIP = 0x24FFFFFF
    const val LIVE_BAR_ON = 0xFFD9DCE6.toInt()
    const val LIVE_BAR = 0x2EFFFFFF
    const val NOTE_ON_WHITE = 0xFF41475E.toInt()
    const val HERO_TRACK = 0x40FFFFFF
    const val SETTINGS_RAIL_LIVE = 0xE60E1430.toInt()
    const val SETTINGS_RAIL = 0xFF0E1430.toInt()
    const val SWITCH_OFF = 0xFF3A4166.toInt()
    const val KNOB_OFF = 0xFFCFD3DE.toInt()
    const val DASH = 0x30FFFFFF
    const val NAVY_CLEAR = 0x000B1026
    const val GUIDE_EMPTY = 0x0AFFFFFF
    const val CLEAR = 0x00000000
    const val SPLASH_TOP = 0xFF3A4A8C.toInt()
    const val SPLASH_LEFT = 0xFF1F2A5C.toInt()
    const val SPLASH_EDGE = 0xFF6F7FC4.toInt()
    const val SPLASH_GOLD = 0xFFFFB35C.toInt()
    const val SPLASH_GLOW_CORE = 0xFFFFF7D6.toInt()
    const val SPLASH_GLOW_MID = 0xE6FFD27A.toInt()
    const val SPLASH_GLOW_EDGE = 0x00FF6A00
    const val SPLASH_SPARK = 0xFFFFF3C4.toInt()
    const val SPLASH_EMBER = 0xFFFF6A00.toInt()
    /** The quick menu's line */
    const val QUICK_LINE = 0x22FFFFFF

    // ---- The frame, in dp (the TVs draw apps at 960 x 540 dp) ----
    /** The side menu, shut and open */
    const val RAIL = 76
    const val RAIL_OPEN = 230
    /** Where every page's content starts, left */
    const val EDGE = 92
    /** The page line: its top, height and right margin */
    const val LINE_TOP = 14
    const val LINE_H = 32
    const val LINE_END = 29
    /** The hero's top, without and with a page line, and its width */
    const val HERO_TOP = 18
    const val HERO_TOP_LINE = 58
    /** Like these: the picked titles' line, and the hero under it */
    const val SECOND_TOP = 52
    const val SECOND_H = 28
    const val HERO_TOP_SECOND = 92
    const val HERO_W = 480
    /** The hero art: 68% of the width, half the height (56% under a page line) */
    const val ART_W = 653
    const val ART_H = 270
    const val ART_H_LINE = 302
    /** Rows and grids start this far under the hero's key hints */
    const val ROWS_GAP = 12
    /** The filter sheet's width */
    const val SHEET_W = 330

    /** A source card's provider chip (Source.provider) */
    fun providerColor(provider: String): Int = when (provider) {
        Emby.serverName -> EMBY
        "Real-Debrid" -> REAL_DEBRID
        "TorBox" -> TORBOX
        "Easynews" -> EASYNEWS
        "Usenet" -> USENET
        else -> 0xFF4A5068.toInt()
    }

    fun addonColor(name: String): Int = when {
        name.contains("emby", true) || name.contains("jellyfin", true) -> EMBY
        name.contains("torrentio", true) -> TORRENTIO
        name.contains("aio", true) -> AIOSTREAMS
        name.contains("hydra", true) || name.contains("radarr", true) || name.contains("download", true) -> DOWNLOADS
        else -> 0xFF4A5068.toInt()
    }
}

/**
 * One key hint, the app's only way to name a key (Bikram, 2026-11-27: like the Stats for nerds chips):
 * the key as a small grey chip, then what it does. [key] "PLAY" draws the remote's ▶ key, "BACK" a chevron.
 */
fun Context.keyHint(key: String, verb: String): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    val chip: View = when (key) {
        // the remote's Back key: a chevron and its name
        "BACK" -> LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = round(Ui.BUTTON, 6, context)
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_mq_back); imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE) },
                LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(3) })
            addView(context.label("Back", 10f, Color.WHITE, bold = true))
        }
        "PLAY" -> ImageView(context).apply {
            setImageResource(R.drawable.ic_mq_play)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = round(Ui.BUTTON, 6, context)
        }
        else -> context.label(key, 10f, Color.WHITE, bold = true).apply {
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = round(Ui.BUTTON, 6, context)
        }
    }
    addView(chip, if (key == "PLAY") LinearLayout.LayoutParams(dp(24), dp(18)) else LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    addView(context.label(verb, 11f, Ui.MUTED), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
}

/** A line of key hints, as under every hero: OK Details · ▶ Play now · Hold OK Trailer & more */
fun Context.keyHints(vararg hints: Pair<String, String>): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    hints.forEachIndexed { i, (k, v) ->
        addView(context.keyHint(k, v), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = dp(14) })
    }
}

/** What isn't ready yet: the same gold chip everywhere (Settings rows, Download on an episode) */
fun Context.soonChip() = badge("SOON", Badge.WARN)

/** The add-on a source came from, as a coloured chip (EMBY green, TORRENTIO purple, …) */
fun Context.addonChip(name: String) = label(name.uppercase(), 10f, Color.WHITE, bold = true).apply {
    letterSpacing = 0.08f
    background = round(Ui.addonColor(name), 4, this@addonChip)
    setPadding(dp(6), dp(2), dp(6), dp(2))
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun View.dp(v: Int): Int = context.dp(v)

fun round(color: Int, radiusDp: Int, ctx: Context, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = ctx.dp(radiusDp).toFloat()
    if (stroke > 0) setStroke(ctx.dp(stroke), strokeColor)
}

/**
 * A line or block of words. [reserve]: it always takes the height of all its [lines], even when the
 * words are shorter or empty, so text that changes with the remote (a poster's plot, a hero title)
 * never moves what sits under it up and down (Bikram, 2026-11-26: use it for every such text).
 */
fun Context.label(text: CharSequence = "", sizeSp: Float = 14f, color: Int = Ui.TEXT, bold: Boolean = false, lines: Int = 1, reserve: Boolean = false) = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    if (reserve && lines > 0) setLines(lines)
    includeFontPadding = false
    // a glyph from a fallback font (★, 🍅) never makes its line taller, so texts side by side share one baseline
    if (android.os.Build.VERSION.SDK_INT >= 28) isFallbackLineSpacing = false
}

/**
 * Grey bars where words are still loading (Bikram, 2026-11-29: skeletons, so moving between cards never
 * waits on details and a card keeps its size when they arrive). One bar per line; the last is shorter.
 */
class Skeleton(private val lines: Int, private val lineH: Float, private val radius: Float) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Ui.SKELETON }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        for (i in 0 until lines) {
            val top = b.top + i * lineH + lineH * 0.2f
            val w = if (i == lines - 1 && lines > 1) b.width() * 0.6f else b.width().toFloat()
            c.drawRoundRect(b.left.toFloat(), top, b.left + w, top + lineH * 0.6f, radius, radius, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Shows [lines] skeleton bars while [loading] (its words empty), else its words; the height never changes */
fun TextView.skeleton(loading: Boolean, lines: Int) {
    background = if (loading) Skeleton(lines, lineHeight.toFloat(), context.dp(3).toFloat()) else null
    contentDescription = if (loading) "skeleton" else null
}

/** Debug builds only: a test knob set with `adb shell setprop debug.marquee.<name> <value>` ("" when unset) */
fun debugProp(name: String): String {
    if (!com.notdxbi.dxbi.tv.BuildConfig.DEBUG) return ""
    return try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.marquee.$name") as String
    } catch (_: Exception) { "" }
}

/** A tag: on a source card (WEB, REMUX, IN YOUR LIBRARY), and the SOON chip. One shape, the colour says what it is */
fun Context.badge(text: String, kind: Badge) = label(text, 9f, bold = true).apply {
    letterSpacing = 0.04f
    val (fg, bg) = when (kind) {
        Badge.TAG -> Ui.TEXT to Ui.TAG
        Badge.STRONG -> Ui.TEXT to Ui.TAG_STRONG
        Badge.LIB -> Ui.BG to Ui.GO
        Badge.IMAX -> Color.WHITE to Ui.IMAX
        Badge.SOLID -> Ui.BG to Ui.PEACH
        Badge.WARN -> Ui.WARN to Ui.WARN_BG
        Badge.GOLD -> Ui.BG to Ui.WARN
        Badge.GO -> Ui.GO to Ui.GO_BG
        Badge.EXTENDED -> 0xFF1A1030.toInt() to 0xFFC79BFF.toInt()
        Badge.THEATRICAL -> 0xFF0B2622.toInt() to 0xFF5FD6C8.toInt()
        Badge.CUT -> Ui.BG to Ui.WARN
        Badge.IMDB -> Color.BLACK to Ui.IMDB
        Badge.MC -> Color.BLACK to Ui.MC
        Badge.DOWN -> Color.WHITE to Ui.DOWN
    }
    setTextColor(fg)
    background = round(bg, 3, this@badge)
    setPadding(dp(4), dp(1), dp(4), dp(1))
}

/** Grows a little and gets a white ring when the remote is on it (Netflix-style focus) */
fun View.focusGrow(scale: Float = 1.06f) {
    isFocusable = true
    isClickable = true
    setOnFocusChangeListener { v, has ->
        if (has) v.unclipParents()
        v.brighten(has)
        v.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f).setDuration(120).start()
        v.elevation = if (has) v.dp(6).toFloat() else 0f
    }
}

/**
 * The card on the remote gets a touch brighter (Bikram, 2026-11-26: a white wash muted the
 * poster's colours instead). Drawn through a hardware layer only while focused.
 */
fun View.brighten(on: Boolean) {
    if (!on) { setLayerType(View.LAYER_TYPE_NONE, null); return }
    val k = 1.08f
    val m = android.graphics.ColorMatrix(floatArrayOf(
        k, 0f, 0f, 0f, 0f,
        0f, k, 0f, 0f, 0f,
        0f, 0f, k, 0f, 0f,
        0f, 0f, 0f, 1f, 0f))
    setLayerType(View.LAYER_TYPE_HARDWARE, android.graphics.Paint().apply { colorFilter = android.graphics.ColorMatrixColorFilter(m) })
}

/**
 * Lets a focused view grow past its parents' edges instead of being cut off, up to the nearest list
 * or scrolling row: that one keeps clipping, so what scrolls past a panel's edge is cut off there and
 * never drawn over the background (scrollers leave padding for the focus to grow into).
 */
fun View.unclipParents() {
    var p = parent
    while (p is ViewGroup) {
        if (p is android.widget.ScrollView || p is android.widget.HorizontalScrollView || p is androidx.recyclerview.widget.RecyclerView) break
        p.clipChildren = false
        p.clipToPadding = false
        p = p.parent
    }
}

/**
 * The one way to make a scroller (Bikram, 2026-11-26: "the affordance managed centrally").
 * Every scroller clips to its own edges, whatever its parents do, so what scrolls out of it is never
 * drawn behind another panel (a focused view unclips its parents, which used to let rows spill).
 * Rows fade out at both edges, and the fade is also the margin a focused item is scrolled to,
 * so the pill or card on the remote is always whole and never sliced at the edge.
 */
fun <T : View> T.clipsOwnEdges(): T = apply {
    outlineProvider = android.view.ViewOutlineProvider.BOUNDS
    clipToOutline = true
    // its own edge is the only cut: a focused card may grow past its slot (the row's clipChildren
    // used to slice the grown poster flat at its top and right)
    if (this is ViewGroup) { clipChildren = false; clipToPadding = false }
}

/**
 * A sideways row of chips or pills; [edge] is the fade and the room kept for the focused one.
 * The fade covers the whole edge, padding included: Android draws a fading edge inside the padding by default,
 * which left the padding strip past it unfaded (a chip cut off at the scroller's edge).
 */
fun hScroll(ctx: Context, content: View, edge: Int = 24): android.widget.HorizontalScrollView = object : android.widget.HorizontalScrollView(ctx) {
    override fun isPaddingOffsetRequired() = true
    override fun getLeftPaddingOffset() = -paddingLeft
    override fun getRightPaddingOffset() = paddingRight
}.apply {
    isHorizontalScrollBarEnabled = false
    clipToPadding = false
    isHorizontalFadingEdgeEnabled = true
    setFadingEdgeLength(dp(edge))
    setPadding(dp(edge), paddingTop, dp(edge), paddingBottom)
    addView(content)
}.clipsOwnEdges()

/** An up-and-down scroller */
fun vScroll(ctx: Context, content: View) = android.widget.ScrollView(ctx).apply {
    isVerticalScrollBarEnabled = false
    addView(content)
}.clipsOwnEdges()

/** A list or row of cards */
fun scrollList(ctx: Context) = androidx.recyclerview.widget.RecyclerView(ctx).clipsOwnEdges()

/**
 * A round icon button that opens into a pill with its name while the remote is on it ("Trailer",
 * "Add to My List"), and closes back to a circle when the remote moves on (Bikram, 2026-11-26).
 * The name is its contentDescription, so a button that changes ("On My List") says so.
 */
/** Debug builds (tools/screens/fold.sh): while [from] is set, views that ask for a layout say who asked, and why */
object LayoutWatch {
    var from = 0L
    fun note(who: String) {
        if (from == 0L) return
        val why = Throwable().stackTrace.drop(2).firstOrNull { it.className.startsWith("com.notdxbi") }?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        android.util.Log.i("Marquee", "fold: $who asks for layout at +${android.os.SystemClock.uptimeMillis() - from} ms from $why")
    }
}

class IconPill(ctx: Context, private val sizePx: Int, nameSp: Float = 13f) : androidx.appcompat.widget.AppCompatImageView(ctx) {
    override fun requestLayout() {
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG && LayoutWatch.from > 0 && !isLayoutRequested) LayoutWatch.note("pill '${contentDescription}' open=$open")
        super.requestLayout()
    }
    private var open = 0f
    private var anim: android.animation.ValueAnimator? = null
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, nameSp, ctx.resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    /** Smaller muted words after the name ("· Your copy · 4K DV") */
    var sub: String = ""
        set(v) { field = v; if (open > 0f) { requestLayout(); invalidate() } }
    /** The gold SOON chip after the name (Download on an episode) */
    var soon = false
    /** The name's colour on the focused pill: navy on white, or the lit colour's own (see [lit]) */
    var focusedText = Ui.BG
    private val subPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, nameSp * 0.82f, ctx.resources.displayMetrics)
    }
    private val chipPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8f, ctx.resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val gap get() = sizePx * 0.18f
    private val chipW get() = if (soon) chipPaint.measureText("SOON") + gap * 2 else 0f
    private val subText get() = if (sub.isEmpty()) "" else " · $sub"
    private val name get() = contentDescription?.toString().orEmpty()
    private val extra get() = if (name.isEmpty()) 0 else (text.measureText(name) + subPaint.measureText(subText) + (if (soon) chipW + gap else 0f) + sizePx * 0.45f).toInt()

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        anim?.cancel()
        val to = if (gainFocus) 1f else 0f
        // already there (the chosen film's buttons move to the next film with the remote still on Play): nothing to animate
        if (open == to) { anim = null; invalidate(); return }
        anim = android.animation.ValueAnimator.ofFloat(open, to).apply {
            duration = 160
            addUpdateListener {
                val wide = widthAt(open)
                open = it.animatedValue as Float
                // a new layout only when the pill's width changes; the name's fade alone is a redraw
                if (widthAt(open) != wide) requestLayout()
                invalidate()
            }
            start()
        }
    }

    private fun widthAt(o: Float) = sizePx + (extra * o).toInt()

    // a new name ("Add to My List" to "Remove from My List") resizes an open pill
    override fun setContentDescription(contentDescription: CharSequence?) {
        super.setContentDescription(contentDescription)
        if (open > 0f) { requestLayout(); invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(widthAt(open), sizePx)
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        // the icon stays in the circle on the left; the name fades in to its right
        canvas.save()
        canvas.translate(-(width - sizePx) / 2f, 0f)
        super.onDraw(canvas)
        canvas.restore()
        if (open <= 0f || name.isEmpty()) return
        text.color = if (isFocused) focusedText else Color.WHITE
        text.alpha = (255 * open).toInt()
        val y = height / 2f - (text.descent() + text.ascent()) / 2f
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        var x = sizePx * 0.92f
        canvas.drawText(name, x, y, text)
        x += text.measureText(name)
        if (subText.isNotEmpty()) {
            subPaint.color = if (isFocused) Ui.SUB_ON_WHITE else Ui.MUTED
            subPaint.alpha = (255 * open).toInt()
            canvas.drawText(subText, x, y, subPaint)
            x += subPaint.measureText(subText)
        }
        if (soon) {
            x += gap
            val h = chipPaint.textSize + gap
            val top = height / 2f - h / 2f
            chipPaint.color = Ui.WARN_BG; chipPaint.alpha = (255 * open).toInt()
            canvas.drawRoundRect(x, top, x + chipW, top + h, gap, gap, chipPaint)
            chipPaint.color = Ui.WARN; chipPaint.alpha = (255 * open).toInt()
            canvas.drawText("SOON", x + gap, height / 2f - (chipPaint.descent() + chipPaint.ascent()) / 2f, chipPaint)
        }
        canvas.restore()
    }
}

/** A round icon button (Back, Trailer…) that shows its name as a pill when focused */
fun Context.iconButton(icon: Int, name: String, sizeDp: Int = 40, bg: Int = Ui.BUTTON, nameSp: Float = 13f): IconPill = IconPill(this, dp(sizeDp), nameSp).apply {
    setImageResource(icon)
    contentDescription = name
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    val pad = dp(sizeDp / 4)
    setPadding(pad, pad, pad, pad)
    background = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), round(Color.WHITE, sizeDp, this@iconButton))
        addState(intArrayOf(), round(bg, sizeDp, this@iconButton))
    }
    imageTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(Ui.BG, Color.WHITE))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    focusGrow(1.06f)
}

/**
 * A round icon button that stays coloured while it is on (thumbs up green, thumbs down red): [fill]
 * paints it at rest and focused, with the white ring when the remote is on it, so the colour never
 * hides under the focus. [fill] null puts it back to the plain white-when-focused button.
 */
fun IconPill.lit(fill: Int?, fg: Int = Ui.BG, sizeDp: Int = Ui.TITLE_ICON, bg: Int = Ui.BUTTON) {
    if (fill == null) {
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(Color.WHITE, sizeDp, context))
            addState(intArrayOf(), round(bg, sizeDp, context))
        }
        imageTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(Ui.BG, Color.WHITE))
        focusedText = Ui.BG
    } else {
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(fill, sizeDp, context, 2, Color.WHITE))
            addState(intArrayOf(), round(fill, sizeDp, context))
        }
        imageTintList = android.content.res.ColorStateList.valueOf(fg)
        focusedText = fg
    }
    invalidate()
}

/** A button with an icon and a word under or beside it */
fun Context.pillButton(icon: Int?, text: String, primary: Boolean = false, sub: String? = null): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(16), dp(10), dp(18), dp(10))
    // only the focused button is white, so the remote's spot is never in doubt; the main action is a lighter grey
    val normal = if (primary) Ui.BUTTON_MAIN else Ui.BUTTON
    background = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), round(Color.WHITE, 8, this@pillButton, 3, Ui.ACCENT))
        addState(intArrayOf(), round(normal, 8, this@pillButton))
    }
    val fg = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(Ui.BG, Color.WHITE))
    if (icon != null) addView(ImageView(context).apply {
        setImageResource(icon)
        imageTintList = fg
        isDuplicateParentStateEnabled = true
    }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
    val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true }
    // one line that is never cut short: the button grows with its word ("Play" to "Resume S1 · E4")
    words.addView(context.label(text, 15f, bold = true, lines = 0).apply { isSingleLine = true; setTextColor(fg); isDuplicateParentStateEnabled = true },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    if (sub != null) words.addView(context.label(sub, 10f, bold = true, lines = 0).apply { isSingleLine = true; ellipsize = null; setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(0xFF3A3F48.toInt(), if (primary) 0xFFD5D8E0.toInt() else Ui.MUTED))); isDuplicateParentStateEnabled = true; tag = "sub" },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    addView(words)
    focusGrow(1.04f)
}

fun frame(ctx: Context) = FrameLayout(ctx)

fun match() = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

/** Stremio's poster service: a landscape picture for any IMDb title */
fun backdropFor(item: Item): String = item.background.ifEmpty {
    if (item.id.startsWith("tt")) "https://images.metahub.space/background/medium/${item.id.substringBefore(':')}/img" else item.poster
}

fun icon(ctx: Context, res: Int) = ContextCompat.getDrawable(ctx, res)

@Suppress("unused") private val keep = R.drawable.ic_mq_play

/**
 * The state icons, in one place (Bikram, 2026-11-30: My List and Watched both showed a check, Play and Resume
 * both a triangle). Every screen asks here, so each state has one picture app-wide. Stock Material shapes:
 * My List = bookmark_add / bookmark_added, Watched = visibility (an eye), Play = play_arrow, Resume = resume,
 * Play from the start = restart_alt, Replace your copy = swap_horiz.
 * The two toggles read from the icon alone (Bikram, 2026-11-30): off is the outline shape in grey, on is the
 * filled shape in its colour (My List the accent, Watched green), and the name says the state.
 */
object Icons {
    val PLAY = R.drawable.ic_mq_play
    val RESUME = R.drawable.ic_mq_resume
    /** The My List page (side menu, Live TV menu): a page link, not the toggle */
    val MY_LIST = R.drawable.ic_mq_bookmark
    val RESTART = R.drawable.ic_mq_restart
    val REPLACE = R.drawable.ic_mq_swap
    fun play(resume: Boolean) = if (resume) RESUME else PLAY

    /** A toggle's look in one state: its icon, the icon's colour at rest, and its name */
    data class Toggle(val icon: Int, val tint: Int, val name: String, val iconName: String)
    fun myList(on: Boolean) = if (on) Toggle(R.drawable.ic_mq_list_on, Ui.ACCENT, "On My List", "ic_mq_list_on")
        else Toggle(R.drawable.ic_mq_list_off, Ui.MUTED, "My List", "ic_mq_list_off")
    fun watched(on: Boolean) = if (on) Toggle(R.drawable.ic_mq_watched_on, Ui.GO, "Watched", "ic_mq_watched_on")
        else Toggle(R.drawable.ic_mq_watched_off, Ui.MUTED, "Mark as watched", "ic_mq_watched_off")
}

/** Paints a round toggle button in [t]'s state: its icon in its colour at rest, navy on the white focused pill */
fun IconPill.show(t: Icons.Toggle) {
    lit(null)
    setImageResource(t.icon)
    imageTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(Ui.BG, t.tint))
    contentDescription = t.name
    if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) android.util.Log.i("MarqueeIcons", "${t.name} icon=${t.iconName} tint=#%08X".format(t.tint))
}


/**
 * The one way a Marquee list changes (CLAUDE.md, "Smooth lists"): rows that stay keep their place (and the
 * remote's spot), only what was added or dropped moves, and a card is drawn again only when what it shows
 * changed. Filtering, "More" and new results never reload the page, jump the focus or redraw the rest.
 * [key] says which item is which. An item is redrawn when it is no longer equal (`==`) to what it was, so a
 * list's items are data classes holding everything their card shows; [unchanged] is for the rare item that
 * holds more than it shows. Set the adapter's new data first, then call this with the old and new lists.
 * Never tell the adapter that everything changed: that redraws every card (the Smooth lists check in CI fails it).
 */
fun <T> androidx.recyclerview.widget.RecyclerView.Adapter<*>.swapIn(old: List<T>, new: List<T>, key: (T) -> Any?, moves: Boolean = false, unchanged: (T, T) -> Boolean = { a, b -> a == b }) {
    val was = old.toList()
    val now = new.toList()
    androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
        override fun getOldListSize() = was.size
        override fun getNewListSize() = now.size
        override fun areItemsTheSame(a: Int, b: Int) = key(was[a]) == key(now[b])
        override fun areContentsTheSame(a: Int, b: Int) = unchanged(was[a], now[b])
    }, moves).dispatchUpdatesTo(this)
}

/** Debug builds: what each card holder last showed, so a redraw of the same thing is told apart (tools/screens/smooth.sh) */
object BoundCards { val last = java.util.WeakHashMap<androidx.recyclerview.widget.RecyclerView.ViewHolder, Any>() }

/**
 * Debug builds: a card's bind is the section "mq.bind", or "mq.bind.same" when the card already showed [now]
 * (a redraw that changed nothing: CLAUDE.md, Smooth lists). Release builds run [block] only.
 */
inline fun androidx.recyclerview.widget.RecyclerView.ViewHolder.bound(now: Any, block: () -> Unit) {
    if (!com.notdxbi.dxbi.tv.BuildConfig.DEBUG) return block()
    val same = BoundCards.last.put(this, now) == now
    traced(if (same) "mq.bind.same" else "mq.bind", block)
}

/** Debug builds: a named section in the system trace (tools/screens/firstdown.sh reads them); release builds run [block] only */
inline fun <T> traced(name: String, block: () -> T): T {
    if (!com.notdxbi.dxbi.tv.BuildConfig.DEBUG) return block()
    android.os.Trace.beginSection(name.take(120))
    val t = System.nanoTime()
    try { return block() } finally { android.os.Trace.endSection(); MainWatch.note(name.substringBefore(' '), System.nanoTime() - t) }
}

/**
 * Debug builds (tools/screens/firstdown.sh): for [watch] ms, every main-thread message that runs longer than 16 ms
 * is logged with what it was (the Handler and Runnable, a coroutine names its own class and line) and the
 * traced() sections that ran inside it.
 */
object MainWatch {
    private var until = 0L
    private var start = 0L
    private var what = ""
    private val inside = LinkedHashMap<String, LongArray>()
    fun note(name: String, ns: Long) {
        if (until == 0L || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) return
        inside.getOrPut(name) { LongArray(2) }.let { it[0] += ns; it[1]++ }
    }
    /** Each slow frame of [w] split into Android's own phases (FrameMetrics), so a slow frame says where its time went */
    fun frames(w: android.view.Window, ms: Long) {
        val stop = android.os.SystemClock.uptimeMillis() + ms
        val l = object : android.view.Window.OnFrameMetricsAvailableListener {
            // frames keep arriving until the removal runs on the main thread: remove once, or the second removal throws
            private val removing = java.util.concurrent.atomic.AtomicBoolean(false)
            override fun onFrameMetricsAvailable(win: android.view.Window, m: android.view.FrameMetrics, dropped: Int) {
                fun f(k: Int) = m.getMetric(k) / 1_000_000
                val total = f(android.view.FrameMetrics.TOTAL_DURATION)
                if (total > 50) android.util.Log.i("Marquee", "frame $total ms at ${android.os.SystemClock.uptimeMillis()}: " +
                    "input ${f(android.view.FrameMetrics.INPUT_HANDLING_DURATION)}, animation ${f(android.view.FrameMetrics.ANIMATION_DURATION)}, " +
                    "measure+layout ${f(android.view.FrameMetrics.LAYOUT_MEASURE_DURATION)}, draw ${f(android.view.FrameMetrics.DRAW_DURATION)}, " +
                    "sync ${f(android.view.FrameMetrics.SYNC_DURATION)}, GPU commands ${f(android.view.FrameMetrics.COMMAND_ISSUE_DURATION)}, " +
                    "swap ${f(android.view.FrameMetrics.SWAP_BUFFERS_DURATION)}, waited ${f(android.view.FrameMetrics.UNKNOWN_DELAY_DURATION)}")
                if (android.os.SystemClock.uptimeMillis() > stop && removing.compareAndSet(false, true)) android.os.Handler(android.os.Looper.getMainLooper()).post { win.removeOnFrameMetricsAvailableListener(this) }
            }
        }
        w.addOnFrameMetricsAvailableListener(l, android.os.Handler(android.os.HandlerThread("frames").apply { start() }.looper))
    }

    fun watch(ms: Long) {
        until = android.os.SystemClock.uptimeMillis() + ms
        android.os.Looper.getMainLooper().setMessageLogging { line ->
            val now = android.os.SystemClock.uptimeMillis()
            if (line.startsWith(">>>>>")) { start = now; what = line; inside.clear() }
            else if (line.startsWith("<<<<<")) {
                val took = now - start
                if (took > 16) android.util.Log.i("Marquee", "main busy $took ms at $now: " +
                    what.substringAfter("} ").take(200) + " | " + inside.entries.joinToString(", ") { (k, v) -> "$k ${v[0] / 1_000_000} ms x${v[1]}" })
                if (now > until) { until = 0L; android.os.Looper.getMainLooper().setMessageLogging(null) }
            }
        }
    }
}

/**
 * A title too long for its card scrolls once while [on] (Bikram, 2026-11-29), then rests at its start; off, it ends
 * in "…". Android's own TextView marquee: a title that fits never moves.
 */
fun TextView.scrollOnce(on: Boolean) {
    // maxLines = 1 alone still wraps, so the marquee never starts and the second line is cut off.
    // setSingleLine(true) is API 1; it installs SingleLineTransformationMethod (API 1 getter), which tells
    // us it was done without the API 29+ isSingleLine getter that crashed the Cube.
    if (transformationMethod !is android.text.method.SingleLineTransformationMethod) setSingleLine(true)
    marqueeRepeatLimit = 1
    val e = if (on) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
    if (ellipsize != e) ellipsize = e
    if (isSelected != on) {
        isSelected = on
        // debug builds (tools/screens/titles.sh): where the title is and whether it fits, once it is laid out
        if (on && com.notdxbi.dxbi.tv.BuildConfig.DEBUG) postDelayed({
            val at = IntArray(2).also { getLocationOnScreen(it) }
            val need = paint.measureText(text.toString()) + totalPaddingLeft + totalPaddingRight
            android.util.Log.i("Marquee", "scroll title '$text' at ${at[0]},${at[1]},${at[0] + width},${at[1] + height} " +
                "fits=${need <= width}")
        }, 400)
    }
}
