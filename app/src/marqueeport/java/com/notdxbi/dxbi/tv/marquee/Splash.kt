package com.notdxbi.dxbi.tv.marquee

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.PathParser
import com.nuvio.tv.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * The splash while Home loads, "Weld and punch" (brand README, about 3.8 s): a welding torch cuts the
 * play triangle out of the ticket in sparks, the piece hangs by a thread, sways and falls, then the 3D
 * play button flies in and slams into the hole (jolt, shock ring, spark burst) and MARQUEE rises in.
 * Drawn on a canvas in the lockup's 108 x 72 units; the lockup is a quarter of the screen's width.
 *
 * It draws on its own surface from its own thread, timed by that thread's vsync: Home builds its rows on
 * the main thread underneath (a 190 ms stall on the Fire TV Cube at 0.6 s), and a splash drawn there froze
 * with it, so the first seconds stuttered. Its hardware canvas is drawn by the app's one render thread, the
 * same one that draws Home, so Home is kept undrawn under it (alpha 0) until the lockup holds still: Home's
 * busy first frames had held the splash back by 33 to 67 ms at a time (Bravia and Cube, 2026-11-28).
 */
class Splash(private val activity: Activity) {
    private val canvasView = Stage(activity)
    val view: View get() = canvasView
    private var finished = false

    fun start() = canvasView.begin()

    /**
     * The thump when the play button slams into the ticket (Bikram). Loaded as the splash starts and
     * timed off the same clock as the drawing, a little early to cover the soundbar's delay.
     */
    private var sounds: android.media.SoundPool? = null
    private fun thump(t0: Long) {
        // its own thread: building the pool and reading the sound would otherwise hold up the first frames
        val ht = HandlerThread("splash-sound").also { it.start() }
        val on = Handler(ht.looper)
        on.post {
            val pool = android.media.SoundPool.Builder().setMaxStreams(1)
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .build()
            sounds = pool
            pool.setOnLoadCompleteListener { p, id, status ->
                if (status != 0) return@setOnLoadCompleteListener
                val at = t0 + HIT_MS - SOUND_LEAD_MS
                // loaded too late to land on the slam: stay quiet rather than thump off the beat
                if (SystemClock.uptimeMillis() > at + 40) return@setOnLoadCompleteListener
                on.postAtTime({ p.play(id, 1f, 1f, 1, 0, 1f) }, at)
            }
            pool.load(activity, R.raw.marquee_thump, 1)
        }
        on.postAtTime({ sounds?.release(); sounds = null; ht.quitSafely() }, t0 + HIT_MS + 2_000)
    }

    /** Home is ready: fade out, but not before the play button has landed */
    fun done() {
        if (finished) return
        finished = true
        canvasView.ready = true
    }

    // ---- Profile cards along the bottom (Bikram, 2026-12-02: pick a profile while the splash completes) ----

    /**
     * Profile cards will show: the splash holds still after the landing until one is picked ([release]),
     * so a pick is never rushed. False when the fade has already started (too late for cards).
     */
    fun hold(): Boolean {
        canvasView.holding = true
        return canvasView.fadeAt < 0
    }

    /** Runs on the main thread once the falling piece has gone (or at once with animations off): the cards may show */
    var onCardsTime: () -> Unit = {}

    /** The cards show from [top] (px) down: the splash leaves that band to them and draws nothing there */
    fun showCards(top: Float) {
        canvasView.cardsTop = top
        canvasView.dirty = true
    }

    /** A profile was picked: the band is drawn over again, then [after] runs (the cards leave), and the splash may fade */
    fun release(after: () -> Unit) {
        canvasView.afterDraw = after
        canvasView.cardsTop = -1f
        canvasView.dirty = true
        canvasView.holding = false
    }

    /** Home reloads for another profile: the fade waits for its rows again */
    fun reloading() {
        finished = false
        canvasView.ready = false
    }

    /** Where the MARQUEE word ends on a [w] x [h] screen: the cards go below it */
    fun lockupBottom(w: Float, h: Float) = (h + lockupHeight(w)) / 2f

    /** Time on the splash's clock, for the debug log */
    fun elapsed() = canvasView.elapsed()

    /**
     * Home is not drawn while the splash covers it (invisible: laid out and loading, but its changes
     * neither draw nor ask for a frame), so the app's render thread, which also draws the splash, is
     * never busy with Home's first frames. [onRevealed] runs once Home is shown (it lands the remote).
     */
    private val behind = ArrayList<View>()
    var onRevealed: () -> Unit = {}

    fun hideBehind() {
        val parent = canvasView.parent as? ViewGroup ?: return
        for (i in 0 until parent.childCount) parent.getChildAt(i).takeIf { it !== canvasView && it.visibility == View.VISIBLE }?.let { it.visibility = View.INVISIBLE; behind += it }
    }

    private fun reveal() {
        if (behind.isEmpty()) return
        if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) Log.i("MarqueeSplash", "reveal t=${canvasView.elapsed()}")
        behind.forEach { it.visibility = View.VISIBLE }
        behind.clear()
        onRevealed()
    }

    private inner class Stage(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
        /** Set from the first frame drawn, so a slow start never eats the opening */
        @Volatile private var t0 = 0L
        @Volatile var fadeAt = -1L
        /** Profile cards are up or about to be: no fade until one is picked */
        @Volatile var holding = false
        /** The cards' band starts here (px); -1 = no cards */
        @Volatile var cardsTop = -1f
        /** Something besides the animation changed (the cards' band): draw once more even while still */
        @Volatile var dirty = false
        @Volatile var afterDraw: (() -> Unit)? = null
        private var cardsSaid = false
        @Volatile private var running = false
        private var sw = 0f
        private var sh = 0f
        private val lock = Any()
        private var thread: HandlerThread? = null
        private val still = !ValueAnimator.areAnimatorsEnabled()
        private val ticket = PathParser.createPathFromPathData(T).apply {
            addPath(PathParser.createPathFromPathData(TRI))
            fillType = Path.FillType.EVEN_ODD
        }
        private val tri = PathParser.createPathFromPathData(TRI)
        private val seam = Path().apply { moveTo(52f, 26f); lineTo(68f, 36f); lineTo(52f, 46f); lineTo(52f, 29f) }
        private val seamMeasure = PathMeasure(seam, false)
        private val seamLength = seamMeasure.length
        private val top = poly(52f, 26f, 68f, 36f, 56.5f, 36f)
        private val left = poly(52f, 26f, 56.5f, 36f, 52f, 46f)
        private val bottom = poly(52f, 46f, 56.5f, 36f, 68f, 36f)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val perf = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 2.5f; color = Ui.BG
            pathEffect = DashPathEffect(floatArrayOf(3.5f, 4f), 0f)
        }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clear = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        private val letters = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Ui.ACCENT
            typeface = ResourcesCompat.getFont(context, R.font.space_grotesk_bold)
        }
        private val part = Path()

        private inner class Spark(var x: Float, var y: Float, var vx: Float, var vy: Float, val max: Float) { var life = 0 }
        private val sparks = ArrayList<Spark>()

        init {
            setZOrderOnTop(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            holder.addCallback(this)
            isClickable = true
            // clickable alone makes a view focusable (API 26+): the splash never takes the remote from the profile cards
            isFocusable = false
        }

        fun begin() { postDelayed({ this@Splash.done() }, 10_000) } // never stuck on the splash

        fun elapsed() = if (still) END_MS.toLong() else if (t0 == 0L) 0L else SystemClock.uptimeMillis() - t0

        /** Home is ready: the fade follows once the lockup holds still */
        @Volatile var ready = false

        override fun surfaceCreated(h: SurfaceHolder) {
            running = true
            val ht = HandlerThread("splash", Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
            thread = ht
            val handler = Handler(ht.looper)
            handler.post {
                val choreographer = Choreographer.getInstance()
                choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                    override fun doFrame(frameNanos: Long) {
                        if (!running) return
                        if (t0 == 0L) { t0 = frameNanos / 1_000_000; if (!still) thump(t0) }
                        val late = (System.nanoTime() - frameNanos) / 1_000_000
                        if (late > 8) slow += "t${elapsed()}:late$late"
                        if (frame()) choreographer.postFrameCallback(this)
                        else Log.i("MarqueeSplash", "frames=$frames slow=${slow.joinToString(" ")}")
                    }
                })
            }
        }

        override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {
            synchronized(lock) { sw = w.toFloat(); sh = hh.toFloat() }
            if (com.notdxbi.dxbi.tv.BuildConfig.DEBUG) Log.i("MarqueeSplash", "lockupBottom=${lockupBottom(sw, sh).toInt()} screen=${w}x$hh")
        }

        override fun surfaceDestroyed(h: SurfaceHolder) {
            synchronized(lock) { running = false }
            this@Splash.reveal()
            thread?.quitSafely()
            thread = null
        }

        /** One frame; false once the fade has finished (the view then leaves) */
        private fun frame(): Boolean = synchronized(lock) {
            if (!running || sw == 0f) return@synchronized running
            val now = SystemClock.uptimeMillis()
            val t = elapsed().toFloat()
            // Home is ready and the lockup is still: Home is shown under it, and the fade starts once
            // Home's first frames are drawn (any hitch then is behind a picture that isn't moving)
            if (holding && !cardsSaid && (still || t >= CARDS_MS)) {
                cardsSaid = true
                post { this@Splash.onCardsTime() }
            }
            if (ready && drawnStill && !holding && fadeAt < 0) {
                fadeAt = now + REVEAL_MS
                post { this@Splash.reveal() }
            }
            val fading = fadeAt in 1..now
            // the lockup holds still after the landing: nothing to draw until the fade
            if (!fading && t >= END_MS && drawnStill && !dirty) return@synchronized true
            dirty = false
            val a0 = System.nanoTime()
            val c = (if (Build.VERSION.SDK_INT >= 26) holder.lockHardwareCanvas() else holder.lockCanvas()) ?: return@synchronized true
            val a1 = System.nanoTime()
            val k = if (fading) ((now - fadeAt) / FADE_MS).coerceIn(0f, 1f) else 0f
            try {
                c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                c.save()
                c.scale(1f + 0.04f * k, 1f + 0.04f * k, sw / 2f, sh / 2f)
                if (k > 0f) c.saveLayerAlpha(0f, 0f, sw, sh, (255 * (1f - k)).toInt())
                c.drawColor(Ui.BG)
                paint(c, t)
                c.restore()
                // the profile cards' band: left clear, so the cards under it show
                val band = cardsTop
                if (band >= 0f && k == 0f) c.drawRect(0f, band, sw, sh, clear)
                if (t >= END_MS) drawnStill = true
                drawNs = System.nanoTime() - a1
            } finally { holder.unlockCanvasAndPost(c) }
            afterDraw?.let { a -> afterDraw = null; post { a() } }
            frames++
            val lockMs = (a1 - a0) / 1_000_000
            val drawMs = drawNs / 1_000_000
            val postMs = (System.nanoTime() - a1 - drawNs) / 1_000_000
            if (lockMs + drawMs + postMs > 12) slow += "t${t.toInt()}:lock$lockMs/draw$drawMs/post$postMs"
            if (k >= 1f) {
                post { (parent as? ViewGroup)?.removeView(this) }
                return@synchronized false
            }
            true
        }
        private var drawnStill = false
        // timing, read from logcat (MarqueeSplash) when checking the splash on a device
        private var frames = 0
        private var drawNs = 0L
        private val slow = ArrayList<String>()

        private fun paint(c: Canvas, t: Float) {
            val w = sw / 4f // the lockup: a quarter of the screen
            val s = w / 108f
            val gap = sw * 0.022f
            val textSize = sw * 0.026f
            val total = lockupHeight(sw)
            val ox = (sw - w) / 2f
            val oy = (sh - total) / 2f

            c.save()
            c.translate(ox, oy)
            c.scale(s, s)
            drawTicket(c, t)
            c.restore()
            drawWord(c, t, oy + 72f * s + gap, textSize)
        }

        private fun drawTicket(c: Canvas, t: Float) {
            // 0–420 ms: fades in, scale .82 -> 1, rotate -4 -> 0, a little overshoot
            val inP = ease(IN, t / 420f)
            val hit = HIT_MS.toFloat()
            c.save()
            // the jolt at impact
            if (t in hit..hit + 260f) {
                val (jx, jy) = keys2((t - hit) / 260f, floatArrayOf(0f, 2.2f, -1.6f, 0.8f, 0f), floatArrayOf(0f, 1f, -0.6f, 0f, 0f))
                c.translate(jx, jy)
            }
            val sc = 0.82f + 0.18f * inP
            c.rotate(-4f * (1f - inP), 54f, 36f)
            c.scale(sc, sc, 54f, 36f)
            val alpha = (t / 420f).coerceIn(0f, 1f)
            fill.color = Ui.ACCENT; fill.alpha = (255 * alpha).toInt()
            c.drawPath(ticket, fill)
            perf.alpha = (255 * alpha).toInt()
            c.drawLine(40f, 18f, 40f, 54f, perf)

            // the cut line, drawn as the torch goes, fading once the piece has fallen
            val p = ((t - CUT_MS) / CUT_LEN).coerceIn(0f, 1f)
            val cutAlpha = when { t < CUT_MS -> 0f; t < FALL_MS + 200 -> 1f; else -> 1f - ((t - FALL_MS - 200) / 200f).coerceIn(0f, 1f) }
            if (cutAlpha > 0f && p > 0f) {
                part.reset(); seamMeasure.getSegment(0f, seamLength * p, part, true)
                stroke.color = Ui.BG; stroke.strokeWidth = 1.1f; stroke.alpha = (255 * cutAlpha).toInt(); stroke.shader = null
                c.drawPath(part, stroke)
            }

            // the piece: in place, then hanging by its corner and swaying, then falling away
            if (t < FALL_MS + 620) {
                c.save()
                if (t >= FALL_MS) {
                    val f = ease(FALL, (t - FALL_MS) / 620f)
                    c.translate(6f * f, 90f * f)
                    c.rotate(70f * f)
                }
                if (t >= SWING_MS) {
                    val k = ease(INOUT, (t - SWING_MS) / 800f)
                    c.rotate(keys(k, floatArrayOf(0f, 34f, 14f, 28f, 22f), floatArrayOf(0f, 0.3f, 0.55f, 0.8f, 1f)), 52f, 27.5f)
                }
                fill.color = Ui.ACCENT
                fill.alpha = if (t >= FALL_MS) (255 * (1f - ease(FALL, (t - FALL_MS) / 620f))).toInt() else (255 * alpha).toInt()
                c.drawPath(tri, fill)
                c.restore()
            }

            // the shock ring and the spark burst at impact
            if (t >= hit && t < hit + 500f) {
                val k = ease(OUT, (t - hit) / 500f)
                stroke.color = Ui.PEACH; stroke.strokeWidth = 1.2f; stroke.alpha = (255 * 0.9f * (1f - k)).toInt()
                c.drawCircle(58f, 36f, 6f * (0.6f + 2.6f * k), stroke)
            }
            if (t >= hit && t < hit + 380f) {
                val k = ease(OUT, (t - hit) / 380f)
                val g = 0.6f + 0.9f * k
                stroke.color = Ui.PEACH; stroke.strokeWidth = 1f; stroke.alpha = (255 * (1f - k)).toInt()
                for (i in 0 until 8) {
                    val a = i / 8.0 * Math.PI * 2 + 0.3
                    c.drawLine(58f + (cos(a) * 9 * g).toFloat(), 36f + (sin(a) * 9 * g).toFloat(), 58f + (cos(a) * 14 * g).toFloat(), 36f + (sin(a) * 14 * g).toFloat(), stroke)
                }
            }

            // the 3D play button flies in, spinning, and squashes as it lands
            if (t >= FLY_MS || still) {
                c.save()
                val e = if (still) 1f else ease(FLY, (t - FLY_MS) / 620f)
                val tx = keys(e, floatArrayOf(-150f, -100f, 0f), floatArrayOf(0f, 0.3f, 1f))
                val ty = keys(e, floatArrayOf(-70f, -48f, 0f), floatArrayOf(0f, 0.3f, 1f))
                val sc2 = keys(e, floatArrayOf(3.2f, 2.6f, 1f), floatArrayOf(0f, 0.3f, 1f))
                val rot = keys(e, floatArrayOf(-320f, -220f, 0f), floatArrayOf(0f, 0.3f, 1f))
                val op = (e / 0.3f).coerceIn(0f, 1f)
                c.translate(tx, ty)
                c.scale(sc2, sc2, 58f, 36f)
                c.rotate(rot, 58f, 36f)
                if (t in hit..hit + 260f) {
                    val k = (t - hit) / 260f
                    c.scale(keys(k, floatArrayOf(1.22f, 0.94f, 1f), floatArrayOf(0f, 0.5f, 1f)), keys(k, floatArrayOf(0.86f, 1.06f, 1f), floatArrayOf(0f, 0.5f, 1f)), 58f, 36f)
                }
                val a = (255 * op).toInt()
                fill.alpha = 255
                fill.color = Ui.SPLASH_TOP; fill.alpha = a; c.drawPath(top, fill)
                fill.color = Ui.SPLASH_LEFT; fill.alpha = a; c.drawPath(left, fill)
                fill.color = Ui.BG; fill.alpha = a; c.drawPath(bottom, fill)
                stroke.color = Ui.SPLASH_EDGE; stroke.strokeWidth = 0.8f; stroke.alpha = a
                c.drawLine(52f, 26f, 68f, 36f, stroke)
                c.restore()
            }

            // the torch: a glowing seam behind it, sparks thrown up, then the seam cools
            if (!still) weld(c, t, p)
            c.restore()
        }

        private fun weld(c: Canvas, t: Float, p: Float) {
            val cutting = t >= CUT_MS && t <= CUT_MS + CUT_LEN
            val hotAlpha = when { t < CUT_MS -> 0f; cutting -> 1f; else -> 1f - ((t - CUT_MS - CUT_LEN) / 500f).coerceIn(0f, 1f) }
            if (hotAlpha > 0f) {
                part.reset(); seamMeasure.getSegment(seamLength * (p - 0.09f).coerceAtLeast(0f), seamLength * p, part, true)
                stroke.shader = null; stroke.color = Ui.SPLASH_GOLD
                stroke.strokeWidth = 3f; stroke.alpha = (90 * hotAlpha).toInt(); c.drawPath(part, stroke)
                stroke.strokeWidth = 1.5f; stroke.alpha = (255 * hotAlpha).toInt(); c.drawPath(part, stroke)
            }
            if (cutting) {
                val pos = FloatArray(2)
                seamMeasure.getPosTan(seamLength * p, pos, null)
                val (x, y) = pos[0] to pos[1]
                val r = 4f + Math.random().toFloat() * 2.2f
                glow.shader = RadialGradient(x, y, r, intArrayOf(Ui.SPLASH_GLOW_CORE, Ui.SPLASH_GLOW_MID, Ui.SPLASH_GLOW_EDGE), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
                c.drawCircle(x, y, r, glow)
                fill.color = Color.WHITE; fill.alpha = 255
                c.drawCircle(x, y, 1.2f, fill)
                repeat(4) {
                    val a = -Math.PI / 2 + (Math.random() - 0.5) * 2.6
                    val v = 0.6 + Math.random() * 1.1
                    sparks += Spark(x, y, (cos(a) * v).toFloat(), (sin(a) * v * 0.8).toFloat(), 18f + Math.random().toFloat() * 22f)
                }
            }
            val it = sparks.iterator()
            while (it.hasNext()) {
                val sp = it.next()
                sp.vy += 0.07f; sp.x += sp.vx; sp.y += sp.vy; sp.life++
                val k = 1f - sp.life / sp.max
                if (k <= 0f) { it.remove(); continue }
                stroke.shader = null
                stroke.color = if (k > 0.6f) Ui.SPLASH_SPARK else if (k > 0.3f) Ui.SPLASH_GOLD else Ui.SPLASH_EMBER
                stroke.strokeWidth = 0.5f + k * 0.5f
                stroke.alpha = (255 * k).toInt()
                c.drawLine(sp.x, sp.y, sp.x - sp.vx * 1.6f, sp.y - sp.vy * 1.6f, stroke)
            }
        }

        /** MARQUEE, each letter rising 0.6 em and fading in, 35 ms apart */
        private fun drawWord(c: Canvas, t: Float, y: Float, size: Float) {
            letters.textSize = size
            val spacing = size * 0.14f
            val word = "MARQUEE"
            val widths = word.map { letters.measureText(it.toString()) }
            val total = widths.sum() + spacing * word.length + spacing
            var x = (sw - total) / 2f + spacing
            val base = y + size * 0.8f
            word.forEachIndexed { i, ch ->
                val k = if (still) 1f else ease(RISE, (t - WORD_MS - i * 35f) / 400f)
                letters.alpha = (255 * k).toInt()
                if (k > 0f) c.drawText(ch.toString(), x, base + size * 0.6f * (1f - k), letters)
                x += widths[i] + spacing
            }
        }
    }

    private companion object {
        const val T = "M28 14h52a6 6 0 0 1 6 6v9a7 7 0 0 0 0 14v9a6 6 0 0 1-6 6H28a6 6 0 0 1-6-6v-9a7 7 0 0 0 0-14v-9a6 6 0 0 1 6-6z"
        const val TRI = "M52 26L68 36L52 46z"
        const val CUT_MS = 550f
        const val CUT_LEN = 1300f
        const val SWING_MS = CUT_MS + CUT_LEN + 80f // 1930
        const val FALL_MS = SWING_MS + 820f // 2750
        const val FLY_MS = FALL_MS + 450f // 3200
        const val HIT_MS = 3820L // FLY_MS + 620
        /** How much earlier the thump starts than the slam is drawn: the TV's audio path to the soundbar lags the picture */
        const val SOUND_LEAD_MS = 60L
        const val WORD_MS = HIT_MS + 150f
        /** From showing Home under the still lockup to the fade: Home's first frames are drawn in it */
        const val REVEAL_MS = 300L
        const val END_MS = 4700f
        const val FADE_MS = 280f
        /** The cut piece has fallen away and faded (FALL_MS + 620): profile cards below the lockup cover nothing from here */
        const val CARDS_MS = 3380f

        /** The lockup's height on a screen [sw] wide: the ticket (72 units, a quarter of the width), the gap and MARQUEE */
        fun lockupHeight(sw: Float) = 72f * (sw / 4f / 108f) + sw * 0.022f + sw * 0.026f

        val IN = floatArrayOf(0.2f, 1.4f, 0.4f, 1f)
        val FALL = floatArrayOf(0.5f, 0f, 0.9f, 0.5f)
        val FLY = floatArrayOf(0.6f, 0f, 0.9f, 0.6f)
        val INOUT = floatArrayOf(0.42f, 0f, 0.58f, 1f)
        val OUT = floatArrayOf(0f, 0f, 0.58f, 1f)
        val RISE = floatArrayOf(0.2f, 0.8f, 0.2f, 1f)

        fun poly(vararg p: Float) = Path().apply { moveTo(p[0], p[1]); var i = 2; while (i < p.size) { lineTo(p[i], p[i + 1]); i += 2 }; close() }

        /** A CSS cubic-bezier easing at progress [x] (clamped to 0..1) */
        fun ease(b: FloatArray, x: Float): Float {
            val px = x.coerceIn(0f, 1f)
            if (px == 0f || px == 1f) return px
            fun bez(t: Float, a: Float, c: Float) = 3 * (1 - t) * (1 - t) * t * a + 3 * (1 - t) * t * t * c + t * t * t
            var lo = 0f; var hi = 1f; var t = px
            repeat(24) { t = (lo + hi) / 2; if (bez(t, b[0], b[2]) < px) lo = t else hi = t }
            return bez(t, b[1], b[3])
        }

        /** Linear between keyframes [v] at offsets [at] */
        fun keys(k: Float, v: FloatArray, at: FloatArray): Float {
            if (k <= at.first()) return v.first()
            for (i in 1 until at.size) if (k <= at[i]) return v[i - 1] + (v[i] - v[i - 1]) * (k - at[i - 1]) / (at[i] - at[i - 1])
            return v.last()
        }

        /** Two tracks of evenly spaced keyframes */
        fun keys2(k: Float, a: FloatArray, b: FloatArray): Pair<Float, Float> {
            val at = FloatArray(a.size) { it / (a.size - 1f) }
            return keys(k, a, at) to keys(k, b, at)
        }
    }
}
