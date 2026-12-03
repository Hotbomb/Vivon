package app.couchphone.gesture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One camera frame (YUV 4:2:0), copied out of the camera's buffers. */
class Yuv {
    var w = 0; var h = 0
    var y = ByteArray(0); var u = ByteArray(0); var v = ByteArray(0)
    var yRow = 0; var uvRow = 0; var uvPix = 1
}

/**
 * Cuts a piece out of a camera frame and turns it into the colour picture the hand model reads.
 *
 * The camera's picture is turned the way the sensor sits in the phone, and it is not mirrored. The
 * piece asked for is in the "mirror picture": upright, and mirrored, so a hand moving to the
 * person's right moves right. This does the turn, the mirror, the cut and the resize in one pass.
 */
object Frames {
    /** The mirror picture's size for a frame turned by [rot] degrees (0, 90, 180 or 270, clockwise). */
    fun uprightW(src: Yuv, rot: Int) = if (rot == 90 || rot == 270) src.h else src.w
    fun uprightH(src: Yuv, rot: Int) = if (rot == 90 || rot == 270) src.w else src.h

    /**
     * Fills [out] ([outW] x [outH], ARGB) with the rectangle [left], [top], [rw] x [rh] of the
     * mirror picture. Parts of the rectangle outside the frame repeat the frame's edge.
     */
    fun cut(src: Yuv, rot: Int, left: Float, top: Float, rw: Float, rh: Float, out: IntArray, outW: Int, outH: Int) {
        val uw = uprightW(src, rot)
        val swap = rot == 90 || rot == 270
        // For each output column and row: which sensor column or row it reads.
        val col = IntArray(outW); val row = IntArray(outH)
        for (i in 0 until outW) {
            val px = uw - 1 - (left + (i + 0.5f) * rw / outW).toInt()   // un-mirror
            col[i] = when (rot) {
                0 -> px.coerceIn(0, src.w - 1)                  // sx = px
                90 -> (src.h - 1 - px).coerceIn(0, src.h - 1)   // sy = H-1-px
                180 -> (src.w - 1 - px).coerceIn(0, src.w - 1)  // sx = W-1-px
                else -> px.coerceIn(0, src.h - 1)               // sy = px
            }
        }
        for (j in 0 until outH) {
            val py = (top + (j + 0.5f) * rh / outH).toInt()
            row[j] = when (rot) {
                0 -> py.coerceIn(0, src.h - 1)                  // sy = py
                90 -> py.coerceIn(0, src.w - 1)                 // sx = py
                180 -> (src.h - 1 - py).coerceIn(0, src.h - 1)  // sy = H-1-py
                else -> (src.w - 1 - py).coerceIn(0, src.w - 1) // sx = W-1-py
            }
        }
        val y = src.y; val u = src.u; val v = src.v
        val uMax = u.size - 1; val vMax = v.size - 1
        var o = 0
        for (j in 0 until outH) {
            for (i in 0 until outW) {
                val sx = if (swap) row[j] else col[i]
                val sy = if (swap) col[i] else row[j]
                val yy = y[sy * src.yRow + sx].toInt() and 0xff
                val c = (sy shr 1) * src.uvRow + (sx shr 1) * src.uvPix
                val uu = (u[min(c, uMax)].toInt() and 0xff) - 128
                val vv = (v[min(c, vMax)].toInt() and 0xff) - 128
                val r = yy + ((359 * vv) shr 8)
                val g = yy - ((88 * uu + 183 * vv) shr 8)
                val b = yy + ((454 * uu) shr 8)
                out[o++] = (0xff shl 24) or (clamp(r) shl 16) or (clamp(g) shl 8) or clamp(b)
            }
        }
    }

    private fun clamp(c: Int) = max(0, min(255, c))
}

/** A rectangle of the mirror picture to look for a hand in. */
class Roi(val left: Float, val top: Float, val w: Float, val h: Float, val tile: Int)

/**
 * Where to look next.
 *
 * The hand model finds a hand only when it fills a fair part of the picture it is given, and from a
 * couch a hand is a few percent of the camera frame. So while no hand is known this looks at one
 * piece of the frame at a time (the whole frame, then overlapping tiles), and once a hand is found
 * it follows it with a small square around it, which is also much less work per frame.
 */
class Search(private val uw: Int, private val uh: Int) {
    private val tiles = ArrayList<Roi>()
    private var next = 0
    private var hot = -1          // the tile a hand was last in: looked at every other frame
    private var turn = false
    private var tracking = false
    private var tx = 0f; private var ty = 0f; private var ts = 0f
    private var misses = 0
    private var held: Roi? = null   // the square being looked at, kept while the hand stays well inside it

    init {
        val short = min(uw, uh)
        val side = (short * 2f / 3f)
        tiles += Roi(0f, 0f, uw.toFloat(), uh.toFloat(), 0)
        val xs = spots(uw.toFloat(), side); val ys = spots(uh.toFloat(), side)
        for (yy in ys) for (xx in xs) tiles += Roi(xx, yy, side, side, tiles.size)
    }

    private fun spots(length: Float, side: Float): List<Float> {
        if (length <= side) return listOf(0f)
        val n = Math.ceil(((length - side) / (side * 0.85f)).toDouble()).toInt() + 1
        return (0 until n).map { it * (length - side) / (n - 1) }
    }

    val isTracking get() = tracking
    val tileCount get() = tiles.size

    fun next(): Roi {
        if (tracking) {
            val short = min(uw, uh).toFloat()
            // The same square as long as the hand is near its middle and about the right size in it:
            // the hand model can then follow the hand from picture to picture, which is less work.
            val k = held
            if (k != null && misses == 0 && abs(tx - (k.left + k.w / 2f)) <= k.w * KEEP && abs(ty - (k.top + k.h / 2f)) <= k.h * KEEP &&
                k.w >= ts * FOLLOW * 0.75f && k.w <= ts * FOLLOW * 1.4f) return k
            val side = (ts * FOLLOW * (1f + 0.6f * misses)).coerceIn(short * 0.14f, short)
            val l = (tx - side / 2f).coerceIn(0f, uw - side)
            val t = (ty - side / 2f).coerceIn(0f, uh - side)
            return Roi(l, t, side, side, -1).also { held = it }
        }
        turn = !turn
        if (turn && hot >= 0) return tiles[hot]
        val r = tiles[next]
        next = (next + 1) % tiles.size
        return r
    }

    fun found(h: Hand, from: Roi) {
        if (!tracking && from.tile > 0) hot = from.tile
        tracking = true; misses = 0
        tx = h.cx; ty = h.cy; ts = h.size
    }

    fun missed() {
        if (!tracking) return
        if (++misses > MAX_MISSES) {
            tracking = false; misses = 0; held = null
            // Start looking again where the hand was.
            var best = -1; var bestD = Float.MAX_VALUE
            for (i in 1 until tiles.size) {
                val r = tiles[i]
                val dx = r.left + r.w / 2 - tx; val dy = r.top + r.h / 2 - ty
                val d = dx * dx + dy * dy
                if (d < bestD) { bestD = d; best = i }
            }
            hot = best; turn = false
        }
    }

    companion object {
        const val FOLLOW = 6f       // the square around a followed hand, in palm lengths
        const val MAX_MISSES = 3
        const val KEEP = 0.22f      // how far from the square's middle the hand may go before the square moves
    }
}

/**
 * One hand at a time. The hand that unlocks the remote with a fist owns it until it locks again.
 * From then on a hand counts only if it can be that same hand: close to where it was a moment
 * ago, or, after it was lowered, within reach of where it was, and about the same size in the
 * picture. Anyone else's hand, a foot, or anything else the hand model takes for a hand, is ignored.
 */
class Owner {
    private var has = false
    private var x = 0f; private var y = 0f; private var size = 1f
    private var t = 0L

    /** Call for every hand seen. [awake] false: nobody owns the remote, any hand may try to unlock it. */
    fun accepts(h: Hand, awake: Boolean, now: Long): Boolean {
        if (awake && has) {
            val dx = h.cx - x; val dy = h.cy - y
            // Seen a moment ago: it cannot have gone far. Lowered and raised again: an arm's swing.
            val reach = (if (now - t <= SEEN_MS) STEP else REACH) * size
            val ratio = h.size / size
            if (dx * dx + dy * dy > reach * reach || ratio < SMALLER || ratio > BIGGER) return false
        }
        has = true; x = h.cx; y = h.cy; t = now
        // The size follows slowly, so leaning forward or back is still the same hand.
        size = if (awake) size + 0.1f * (h.size - size) else h.size
        return true
    }

    companion object {
        const val SEEN_MS = 500L
        const val STEP = 3.5f       // palm lengths the hand may jump between two sightings
        const val REACH = 6f        // palm lengths from where it was last seen, after it was lowered
        const val SMALLER = 0.65f
        const val BIGGER = 1.5f
    }
}
