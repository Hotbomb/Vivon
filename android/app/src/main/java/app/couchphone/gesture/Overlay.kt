package app.couchphone.gesture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.exp

/**
 * What the gestures draw on the TV, over whatever app is open: the pointer, and a small badge in
 * the top right corner that says what the remote is doing.
 *
 * Both are windows that presses pass through. The pointer's window covers the screen and the arrow
 * slides inside it, redrawn on every screen refresh: the camera sees the hand 15 to 30 times a
 * second, and the arrow glides between those sightings instead of jumping.
 */
class Overlay(private val app: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var displayId = -1
    private var wm: WindowManager? = null
    private var cursor: Cursor? = null
    private var cursorHolder: FrameLayout? = null
    private var tx = 0f; private var ty = 0f       // where the arrow is going
    private var cx = 0f; private var cy = 0f       // where it is drawn now
    private var vx = 0f; private var vy = 0f       // how fast it is going, pixels a second
    private var seenAt = 0L
    private var maxX = 10_000f; private var maxY = 10_000f
    private var lastFrame = 0L
    private var half = 0f          // half the pointer's size: it is drawn centred on the spot
    private var gliding = false
    private val glide = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            val v = cursor
            if (v == null || v.visibility != View.VISIBLE) { gliding = false; return }
            val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1e9f).coerceIn(0.001f, 0.1f)
            lastFrame = now
            // Straight to where the finger was last seen: guessing ahead made it overshoot and wobble.
            val gx = tx; val gy = ty
            val k = 1f - exp(-dt / GLIDE_S)
            cx += (gx - cx) * k; cy += (gy - cy) * k
            v.translationX = cx - half; v.translationY = cy - half
            if (abs(tx - cx) < 0.5f && abs(ty - cy) < 0.5f) { cx = tx; cy = ty; v.translationX = cx - half; v.translationY = cy - half }
            if (cx == tx && cy == ty) { gliding = false; lastFrame = 0L } else Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private var badge: Badge? = null
    private var ring: Ring? = null
    private var ringHalf = 0f
    @Volatile var error: String? = null; private set
    private var failedAt = 0L

    fun pointer(display: Int, x: Float, y: Float, visible: Boolean, pressed: Boolean, dwell: Float = 0f) = main.post {
        if (!ready(display)) return@post
        val v = cursor ?: return@post
        if (v.down != pressed || v.dwell != dwell) { v.down = pressed; v.dwell = dwell; v.invalidate() }
        val want = if (visible) View.VISIBLE else View.INVISIBLE
        if (v.visibility != want) {
            v.visibility = want
            // No pointer: its window goes too, so nothing of ours lies over the picture.
            holderShown()
            // Appearing: start where it is, not gliding in from where it was last time.
            if (visible) { cx = x; cy = y; tx = x; ty = y; vx = 0f; vy = 0f; seenAt = 0L; v.translationX = x - half; v.translationY = y - half }
        }
        if (visible) {
            tx = x; ty = y
            cursorHolder?.let { if (it.width > 0) { maxX = it.width - 1f; maxY = it.height - 1f } }
            if (!gliding && (cx != tx || cy != ty)) { gliding = true; lastFrame = 0L; Choreographer.getInstance().postFrameCallback(glide) }
        }
    }

    /** The window is there only while the pointer or the menu is: otherwise nothing of ours lies over the picture. */
    private fun holderShown() {
        val any = cursor?.visibility == View.VISIBLE || ring?.visibility == View.VISIBLE
        cursorHolder?.visibility = if (any) View.VISIBLE else View.GONE
    }

    /** The ring menu, its middle at [x], [y]; [pick] is lit, and fills by [fill] while held still on. */
    fun menu(display: Int, open: Boolean, x: Float, y: Float, pick: Int, fill: Float) = main.post {
        if (!ready(display)) return@post
        val v = ring ?: return@post
        if (open) { v.translationX = x - ringHalf; v.translationY = y - ringHalf }
        if (v.pick != pick || v.fill != fill) { v.pick = pick; v.fill = fill; v.invalidate() }
        val want = if (open) View.VISIBLE else View.INVISIBLE
        if (v.visibility != want) { v.visibility = want; holderShown() }
    }

    /** [text] null hides the badge. [progress] above 0 draws a bar filling up under the words. */
    fun badge(display: Int, text: String?, colour: Int, progress: Float) = main.post {
        if (!ready(display)) return@post
        val b = badge ?: return@post
        if (text == null) { if (b.visibility != View.INVISIBLE) b.visibility = View.INVISIBLE; return@post }
        b.text = text; b.colour = colour; b.progress = progress
        b.invalidate()
        if (b.visibility != View.VISIBLE) b.visibility = View.VISIBLE
    }

    fun remove() = main.post { drop() }

    private fun drop() {
        val w = wm
        cursorHolder?.let { runCatching { w?.removeViewImmediate(it) } }
        badge?.let { runCatching { w?.removeViewImmediate(it) } }
        cursor = null; ring = null; cursorHolder = null; badge = null; wm = null; displayId = -1
    }

    /** Puts both windows on [display], moving them when the TV's display changes. Main thread only. */
    private fun ready(display: Int): Boolean {
        if (wm != null && display == displayId) return true
        // Not allowed to draw over apps, or the display is gone: do not try again thirty times a second.
        if (failedAt != 0L && SystemClock.uptimeMillis() - failedAt < 5000) return false
        drop()
        return try {
            val d = app.getSystemService(DisplayManager::class.java).getDisplay(display) ?: throw IllegalStateException("display $display is gone")
            val on = app.createDisplayContext(d)
            val c = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) on.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) else on
            val w = c.getSystemService(WindowManager::class.java)
            val dp = c.resources.displayMetrics.density

            val cv = Cursor(c, dp).apply { visibility = View.INVISIBLE }
            val cs = (CURSOR_DP * dp).toInt(); half = cs / 2f
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(m)
            val rv = Ring(c, dp, m.heightPixels.toFloat()).apply { visibility = View.INVISIBLE }
            val rs = (2 * (GestureEngine.MENU_R + GestureEngine.MENU_ITEM) * m.heightPixels + 8 * dp).toInt(); ringHalf = rs / 2f
            // The ring under the pointer, so the pointer shows on top of it.
            val holder = FrameLayout(c).apply {
                clipChildren = false; clipToPadding = false; visibility = View.GONE
                addView(rv, FrameLayout.LayoutParams(rs, rs)); addView(cv, FrameLayout.LayoutParams(cs, cs))
            }
            val clp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT).apply { gravity = Gravity.TOP or Gravity.START; title = "Couch Phone pointer" }
            w.addView(holder, clp)

            val bv = Badge(c, dp).apply { visibility = View.INVISIBLE }
            val blp = params((BADGE_W_DP * dp).toInt(), (BADGE_H_DP * dp).toInt()).apply {
                gravity = Gravity.TOP or Gravity.END; x = (20 * dp).toInt(); y = (20 * dp).toInt(); title = "Couch Phone gestures"
            }
            w.addView(bv, blp)

            wm = w; ring = rv; cursor = cv; cursorHolder = holder; badge = bv; displayId = display; error = null; failedAt = 0L
            true
        } catch (e: Throwable) {
            Log.w("couchphone.overlay", "overlay on display $display", e)
            error = "Could not draw on the TV: ${e.message}"
            failedAt = SystemClock.uptimeMillis()
            drop()
            false
        }
    }

    private fun params(w: Int, h: Int) = WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT).apply {
        // At most 0.8: Android lets presses through another app's window up to that.
        alpha = 0.78f
        // Screen pixels, whatever bars or camera cut-outs the display has.
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
    }

    /**
     * A circle with a cross in it, its middle on the spot that gets pressed. The circle fills from
     * the bottom while a press is on its way (one pinch, or holding still), and is amber while pinched.
     */
    private class Cursor(c: Context, private val dp: Float) : View(c) {
        var down = false
        var dwell = 0f
        private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f * dp; color = Color.parseColor("#B3000000") }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * dp; strokeCap = Paint.Cap.ROUND }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AMBER; alpha = 190 }
        private val clip = Path()
        override fun onDraw(canvas: Canvas) {
            val m = width / 2f; val r = 17f * dp; val arm = 7f * dp
            if (dwell > 0f) {
                clip.rewind(); clip.addCircle(m, m, r, Path.Direction.CW)
                canvas.save(); canvas.clipPath(clip)
                canvas.drawRect(m - r, m + r - 2 * r * dwell, m + r, m + r, fill)
                canvas.restore()
            }
            line.color = if (down) AMBER else Color.WHITE
            canvas.drawCircle(m, m, r, dark); canvas.drawCircle(m, m, r, line)
            canvas.drawLine(m - arm, m, m + arm, m, dark); canvas.drawLine(m, m - arm, m, m + arm, dark)
            canvas.drawLine(m - arm, m, m + arm, m, line); canvas.drawLine(m, m - arm, m, m + arm, line)
        }
    }

    /**
     * The ring menu: six round entries around a middle that closes it. Sizes come from the engine
     * (parts of the screen's height [h]), so what is drawn is exactly what the pointer chooses.
     */
    private class Ring(c: Context, private val dp: Float, private val h: Float) : View(c) {
        var pick = -1
        var fill = 0f
        private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F2141614") }
        private val lit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F23A2C10") }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = Color.parseColor("#66FFFFFF") }
        private val hub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = Color.parseColor("#99FFFFFF")
            pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f * dp, 6f * dp), 0f)
        }
        private val hubBack = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B3141614") }
        private val filling = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AMBER; alpha = 110 }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Color.parseColor("#CCF2EAD8") }
        private val clip = Path()
        private val p = Path()

        override fun onDraw(canvas: Canvas) {
            val m = width / 2f
            val ringR = GestureEngine.MENU_R * h; val r = GestureEngine.MENU_ITEM * h; val hubR = GestureEngine.MENU_HUB * h * 0.8f
            canvas.drawCircle(m, m, hubR, hubBack); canvas.drawCircle(m, m, hubR, hub)
            small.textSize = hubR * 0.3f
            canvas.drawText("pinch here", m, m - small.textSize * 0.15f, small)
            canvas.drawText("to close", m, m + small.textSize * 1.05f, small)
            words.textSize = r * 0.26f
            icon.strokeWidth = r * 0.07f
            for (i in 0 until 6) {
                val a = Math.toRadians(i * 60.0)
                val x = m + ringR * Math.sin(a).toFloat(); val y = m - ringR * Math.cos(a).toFloat()
                val on = i == pick
                val rr = if (on) r * 1.12f else r
                canvas.drawCircle(x, y, rr, if (on) lit else back)
                if (on && fill > 0f) {
                    clip.rewind(); clip.addCircle(x, y, rr, Path.Direction.CW)
                    canvas.save(); canvas.clipPath(clip)
                    canvas.drawRect(x - rr, y + rr - 2 * rr * fill, x + rr, y + rr, filling)
                    canvas.restore()
                }
                edge.color = if (on) AMBER else Color.parseColor("#66FFFFFF"); edge.strokeWidth = (if (on) 3f else 2f) * dp
                canvas.drawCircle(x, y, rr, edge)
                val ink = if (on) AMBER else Color.parseColor("#F2EAD8")
                icon.color = ink; words.color = Color.parseColor("#F2EAD8")
                draw(canvas, i, x, y - r * 0.2f, r * 0.42f)
                canvas.drawText(GestureEngine.MENU_WORDS[i], x, y + r * 0.52f, words)
            }
        }

        /** The entry's picture, in a 24 by 24 box scaled to [s] across, its middle at [x], [y]. */
        private fun draw(canvas: Canvas, i: Int, x: Float, y: Float, s: Float) {
            val k = s / 12f
            fun X(v: Float) = x + (v - 12f) * k
            fun Y(v: Float) = y + (v - 12f) * k
            p.rewind()
            fun speaker() { p.moveTo(X(3f), Y(9f)); p.lineTo(X(3f), Y(15f)); p.lineTo(X(7f), Y(15f)); p.lineTo(X(12f), Y(19f)); p.lineTo(X(12f), Y(5f)); p.lineTo(X(7f), Y(9f)); p.close() }
            when (GestureEngine.MENU[i]) {
                "home" -> { p.moveTo(X(4f), Y(11f)); p.lineTo(X(12f), Y(4f)); p.lineTo(X(20f), Y(11f)); p.lineTo(X(20f), Y(20f)); p.lineTo(X(15f), Y(20f)); p.lineTo(X(15f), Y(14f)); p.lineTo(X(9f), Y(14f)); p.lineTo(X(9f), Y(20f)); p.lineTo(X(4f), Y(20f)); p.close() }
                "back" -> {
                    p.moveTo(X(9f), Y(5f)); p.lineTo(X(4f), Y(10f)); p.lineTo(X(9f), Y(15f))
                    p.moveTo(X(4f), Y(10f)); p.lineTo(X(15f), Y(10f))
                    p.arcTo(X(10f), Y(10f), X(20f), Y(20f), -90f, 180f, false); p.lineTo(X(12f), Y(20f))
                }
                "play_pause" -> { p.moveTo(X(4f), Y(5f)); p.lineTo(X(13f), Y(12f)); p.lineTo(X(4f), Y(19f)); p.close(); p.moveTo(X(17f), Y(5f)); p.lineTo(X(17f), Y(19f)); p.moveTo(X(21f), Y(5f)); p.lineTo(X(21f), Y(19f)) }
                "volume_up" -> { speaker(); p.moveTo(X(16f), Y(12f)); p.lineTo(X(22f), Y(12f)); p.moveTo(X(19f), Y(9f)); p.lineTo(X(19f), Y(15f)) }
                "volume_down" -> { speaker(); p.moveTo(X(16f), Y(12f)); p.lineTo(X(22f), Y(12f)) }
                "mute" -> { speaker(); p.moveTo(X(16f), Y(9f)); p.lineTo(X(22f), Y(15f)); p.moveTo(X(22f), Y(9f)); p.lineTo(X(16f), Y(15f)) }
            }
            canvas.drawPath(p, icon)
        }
    }

    /** A dark pill: a coloured dot, a few words, and a bar that fills while a gesture is being held. */
    private class Badge(c: Context, private val dp: Float) : View(c) {
        var text = ""; var colour = Color.WHITE; var progress = 0f
        private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E6131614") }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
        private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F2EAD8"); textSize = 17 * dp; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val r = RectF()
        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            val tw = words.measureText(text)
            val w = (tw + 54 * dp).coerceAtMost(width.toFloat())
            // Right aligned: the pill is only as wide as its words.
            r.set(width - w, 0f, width.toFloat(), h)
            canvas.drawRoundRect(r, h / 2, h / 2, back)
            dot.color = colour
            canvas.drawCircle(r.left + 22 * dp, h / 2, 7 * dp, dot)
            canvas.drawText(text, r.left + 38 * dp, h / 2 - (words.descent() + words.ascent()) / 2, words)
            if (progress > 0f) {
                bar.color = colour
                val left = r.left + 38 * dp; val right = r.right - 18 * dp
                canvas.drawRoundRect(left, h - 9 * dp, left + (right - left) * progress, h - 5 * dp, 2 * dp, 2 * dp, bar)
            }
        }
    }

    companion object {
        private const val CURSOR_DP = 44
        private const val BADGE_W_DP = 420
        private const val BADGE_H_DP = 46
        /** How quickly the arrow catches up with the finger, in seconds: short enough not to feel late. */
        private const val GLIDE_S = 0.03f
        /** How far ahead of the last sighting the arrow is drawn, in seconds, and the most it ever runs ahead. */
        private const val LEAD_S = 0.02f
        private const val AHEAD_MAX_S = 0.09f
        val AMBER = Color.parseColor("#FFB52E")
        val RED = Color.parseColor("#E5484D")
        val GREY = Color.parseColor("#9A9A9A")
        val GREEN = Color.parseColor("#5BD68A")
    }
}
