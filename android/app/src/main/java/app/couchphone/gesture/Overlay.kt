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
    private var gliding = false
    private val glide = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            val v = cursor
            if (v == null || v.visibility != View.VISIBLE) { gliding = false; return }
            val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1e9f).coerceIn(0.001f, 0.1f)
            lastFrame = now
            // Between two sightings of the hand the arrow carries on the way it was going, for at most
            // a sighting and a half, so it is where the finger is now and not where it was.
            val ahead = ((now / 1_000_000 - seenAt) / 1000f + LEAD_S).coerceIn(0f, AHEAD_MAX_S)
            val gx = (tx + vx * ahead).coerceIn(0f, maxX); val gy = (ty + vy * ahead).coerceIn(0f, maxY)
            val k = 1f - exp(-dt / GLIDE_S)
            cx += (gx - cx) * k; cy += (gy - cy) * k
            v.translationX = cx; v.translationY = cy
            val still = vx == 0f && vy == 0f && abs(tx - cx) < 0.5f && abs(ty - cy) < 0.5f
            if (still || now / 1_000_000 - seenAt > 400) { gliding = false; lastFrame = 0L } else Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private var badge: Badge? = null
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
            cursorHolder?.visibility = if (visible) View.VISIBLE else View.GONE
            // Appearing: start where it is, not gliding in from where it was last time.
            if (visible) { cx = x; cy = y; tx = x; ty = y; vx = 0f; vy = 0f; seenAt = 0L; v.translationX = x; v.translationY = y }
        }
        if (visible) {
            val now = SystemClock.uptimeMillis()
            val dt = (now - seenAt) / 1000f
            if (seenAt != 0L && dt in 0.005f..0.25f && !pressed) {
                // Smoothed, and nothing for a move too small to mean anything: a still finger gives a still arrow.
                val nvx = (x - tx) / dt; val nvy = (y - ty) / dt
                vx += 0.6f * (nvx - vx); vy += 0.6f * (nvy - vy)
                if (abs(vx) < 40f && abs(vy) < 40f) { vx = 0f; vy = 0f }
            } else { vx = 0f; vy = 0f }
            seenAt = now
            tx = x; ty = y
            cursorHolder?.let { if (it.width > 0) { maxX = it.width - 1f; maxY = it.height - 1f } }
            if (!gliding && (cx != tx || cy != ty)) { gliding = true; lastFrame = 0L; Choreographer.getInstance().postFrameCallback(glide) }
        }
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
        cursor = null; cursorHolder = null; badge = null; wm = null; displayId = -1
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
            val cs = (CURSOR_DP * dp).toInt()
            val holder = FrameLayout(c).apply { clipChildren = false; clipToPadding = false; visibility = View.GONE; addView(cv, FrameLayout.LayoutParams(cs, cs)) }
            val clp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT).apply { gravity = Gravity.TOP or Gravity.START; title = "Couch Phone pointer" }
            w.addView(holder, clp)

            val bv = Badge(c, dp).apply { visibility = View.INVISIBLE }
            val blp = params((BADGE_W_DP * dp).toInt(), (BADGE_H_DP * dp).toInt()).apply {
                gravity = Gravity.TOP or Gravity.END; x = (20 * dp).toInt(); y = (20 * dp).toInt(); title = "Couch Phone gestures"
            }
            w.addView(bv, blp)

            wm = w; cursor = cv; cursorHolder = holder; badge = bv; displayId = display; error = null; failedAt = 0L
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

    /** An arrow whose tip is the window's top left corner. Amber while pressing. */
    private class Cursor(c: Context, private val dp: Float) : View(c) {
        var down = false
        var dwell = 0f
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f * dp; color = AMBER; strokeCap = Paint.Cap.ROUND }
        private val ringBack = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f * dp; color = Color.parseColor("#66000000") }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * dp; color = Color.BLACK; strokeJoin = Paint.Join.ROUND }
        private val arrow = Path().apply {
            val u = dp
            moveTo(1 * u, 1 * u); lineTo(1 * u, 29 * u); lineTo(9 * u, 22 * u); lineTo(15 * u, 35 * u)
            lineTo(20 * u, 33 * u); lineTo(14 * u, 20 * u); lineTo(24 * u, 20 * u); close()
        }
        override fun onDraw(canvas: Canvas) {
            fill.color = if (down) AMBER else Color.WHITE
            canvas.drawPath(arrow, edge)
            canvas.drawPath(arrow, fill)
            // Hold-still press: a ring around the tip fills up, then it presses.
            if (dwell > 0f) {
                val r = 22f * dp
                canvas.drawCircle(dp, dp, r, ringBack)
                canvas.drawArc(dp - r, dp - r, dp + r, dp + r, -90f, 360f * dwell, false, ring)
            }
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
        private const val CURSOR_DP = 40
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
