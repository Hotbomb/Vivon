package app.couchphone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Couch Phone's own lock screen for the phone while the TV is in use: a black screen at the lowest
 * brightness that takes every touch, with a slider to slide across to get the phone back. The
 * phone itself is not locked or asleep (that would put the TV to sleep too): this only lies on top.
 * Shown when the TV is plugged in and by the lock button; gone when the TV is unplugged.
 */
object PhoneLock {
    private const val TAG = "couchphone.phonelock"
    private lateinit var ctx: Context
    private val main = Handler(Looper.getMainLooper())
    private var view: Slider? = null
    private var asked = false
    @Volatile var shown = false; private set

    fun init(c: Context) { ctx = c.applicationContext }

    /** Shown by itself when the TV is plugged in. */
    val onTv get() = Store.bool("phone_lock_on_tv", true)

    fun show() {
        // Drawing over other apps is a permission: with root it is given without asking.
        if (!Settings.canDrawOverlays(ctx) && !asked && Root.available == true) {
            asked = true
            Thread { Root.shOrNull("appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow"); main.postDelayed({ put() }, 300) }.start()
        } else main.post { put() }
    }

    fun hide() = main.post {
        view?.let { runCatching { ctx.getSystemService(WindowManager::class.java).removeViewImmediate(it) } }
        view = null; shown = false
    }

    private fun put() {
        if (view != null) return
        try {
            val v = Slider(ctx) { hide() }
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.OPAQUE)
            lp.title = "Couch Phone phone lock"
            // The lowest the panel goes while this is on top; the phone's own brightness is not touched.
            lp.screenBrightness = 0.01f
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            @Suppress("DEPRECATION")
            v.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            ctx.getSystemService(WindowManager::class.java).addView(v, lp)
            view = v; shown = true
        } catch (e: Throwable) { Log.w(TAG, "phone lock", e); view = null; shown = false }
    }

    /** Black, with a track near the bottom and a knob to drag to its far end. Works whichever way the phone is held. */
    private class Slider(c: Context, private val unlock: () -> Unit) : View(c) {
        private val dp = resources.displayMetrics.density
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.parseColor("#3A3A3A") }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#6A6A6A") }
        private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6A6A6A"); textSize = 18 * dp; textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private var downX = 0f
        private var pull = 0f          // 0 to 1 along the track
        private var holding = false

        init { setBackgroundColor(Color.BLACK) }

        private val r get() = 30 * dp
        private val left get() = width * 0.12f + r
        private val right get() = width * 0.88f - r
        private val mid get() = height * 0.78f

        override fun onDraw(canvas: Canvas) {
            canvas.drawRoundRect(left - r, mid - r, right + r, mid + r, r, r, track)
            words.alpha = ((1f - pull * 2.5f).coerceIn(0f, 1f) * 255).toInt()
            canvas.drawText("Slide to use the phone", width / 2f + r, mid - (words.descent() + words.ascent()) / 2, words)
            canvas.drawCircle(left + (right - left) * pull, mid, r - 5 * dp, knob)
            words.alpha = 255
            canvas.drawText("Couch Phone is on the TV", width / 2f, height * 0.4f, words)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Only from the knob: a pocket or a sleeve brushing the screen does not unlock.
                    holding = kotlin.math.abs(e.x - left) < 2.2f * r && kotlin.math.abs(e.y - mid) < 2.2f * r
                    downX = e.x
                }
                MotionEvent.ACTION_MOVE -> if (holding) {
                    pull = ((e.x - downX) / (right - left)).coerceIn(0f, 1f); invalidate()
                    if (pull >= 0.97f) { holding = false; unlock() }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { holding = false; pull = 0f; invalidate() }
            }
            return true      // every touch stops here
        }
    }
}
