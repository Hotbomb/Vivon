package app.couchphone.gesture

import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import app.couchphone.TypingWatch

/**
 * Aim assist: the pointer locks on to the button, tile or link it is on or right next to, so a
 * press lands in the middle of it even when the finger is a little off.
 *
 * Where the buttons are comes from Android's accessibility service (TypingWatch, turned on with
 * root): the places on the TV an app says can be pressed. Only their positions are read. With the
 * service off, or in an app that says nothing, the pointer simply goes where the finger points.
 */
object Aim {
    private val thread = HandlerThread("couchphone.aim").apply { start() }
    private val h = Handler(thread.looper)
    @Volatile private var targets: List<Rect> = emptyList()
    @Volatile private var asked = 0L
    @Volatile private var busy = false
    private var held: Rect? = null
    val count get() = targets.size

    /** Looks again at what can be pressed on [display], at most a few times a second, off the camera's thread. */
    fun refresh(display: Int) {
        val now = SystemClock.uptimeMillis()
        if (busy || now - asked < 350) return
        asked = now; busy = true
        h.post { try { targets = TypingWatch.targets(display) } catch (e: Throwable) { targets = emptyList() } finally { busy = false } }
    }

    fun clear() { targets = emptyList(); held = null }

    /** The middle of the thing the pointer is on or beside, or null when there is nothing to lock on to. */
    fun snap(x: Float, y: Float, screenW: Int, screenH: Int): FloatArray? = pick(targets, held, x, y, screenW, screenH).also { held = it }
        ?.let { floatArrayOf(it.exactCenterX(), it.exactCenterY()) }

    /**
     * The smallest target the point is in, or within a little of. Big areas (a whole list, a page)
     * are left alone: locking on to their middle would only get in the way. The one already held is
     * kept until the pointer is clearly out of it, so the pointer does not flutter between two neighbours.
     */
    fun pick(all: List<Rect>, held: Rect?, x: Float, y: Float, screenW: Int, screenH: Int): Rect? {
        val near = NEAR * screenW
        fun inside(r: Rect, m: Float) = x >= r.left - m && x <= r.right + m && y >= r.top - m && y <= r.bottom + m
        fun ok(r: Rect) = r.width() >= 12 && r.height() >= 12 && r.width() <= screenW * BIGGEST && r.height() <= screenH * BIGGEST
        if (held != null && inside(held, near * 1.6f) && all.any { it == held }) {
            // Still let go for something smaller right under the pointer (a button inside a card).
            val inner = all.filter { ok(it) && inside(it, 0f) && area(it) < area(held) }.minByOrNull { area(it) }
            return inner ?: held
        }
        return all.filter { ok(it) && inside(it, near) }.minWithOrNull(compareBy({ !inside(it, 0f) }, { area(it) }))
    }

    private fun area(r: Rect) = r.width().toLong() * r.height()

    private const val NEAR = 0.015f     // of the screen's width: how far outside a button still counts
    private const val BIGGEST = 0.5f    // of the screen: bigger things are not locked on to
}
