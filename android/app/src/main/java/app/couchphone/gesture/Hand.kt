package app.couchphone.gesture

import kotlin.math.max
import kotlin.math.sqrt

/**
 * One hand in one camera frame: MediaPipe's 21 landmarks.
 *
 *   0 wrist, 1-4 thumb, 5-8 index, 9-12 middle, 13-16 ring, 17-20 little finger
 *   (each finger from the knuckle to the tip).
 *
 * [px] is in the picture as the person sees themselves in a mirror: upright, x grows to their
 * right-hand side of the screen, y grows down, in pixels of the whole camera frame. [world] is the
 * same hand in metres around its own centre, which is what the shapes are read from, because it
 * does not change with how far away the hand is.
 */
class Hand(val px: FloatArray, val world: FloatArray) {
    init { require(px.size == 42 && world.size == 63) { "a hand has 21 landmarks" } }

    fun x(i: Int) = px[i * 2]
    fun y(i: Int) = px[i * 2 + 1]

    /** The middle of the palm. It hardly moves when the fingers do: swipes, holds and scrolling follow this. */
    val cx: Float = (x(0) + x(5) + x(9) + x(13) + x(17)) / 5f
    val cy: Float = (y(0) + y(5) + y(9) + y(13) + y(17)) / 5f

    /**
     * The palm's length in pixels (about 10 cm of real hand). The longer of wrist-to-knuckle and
     * the width across the knuckles, so tilting the hand one way does not shrink it.
     */
    val size: Float = max(dist2(0, 9), dist2(5, 17) * 1.25f).coerceAtLeast(1f)

    fun dist2(a: Int, b: Int): Float {
        val dx = x(a) - x(b); val dy = y(a) - y(b)
        return sqrt(dx * dx + dy * dy)
    }

    fun dist3(a: Int, b: Int): Float {
        val dx = world[a * 3] - world[b * 3]; val dy = world[a * 3 + 1] - world[b * 3 + 1]; val dz = world[a * 3 + 2] - world[b * 3 + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** The palm's length in metres, from the hand model. */
    val worldSize: Float = max(dist3(0, 9), dist3(5, 17) * 1.25f).coerceAtLeast(0.01f)
}

enum class Pose {
    /** No hand, or a hand in no shape we know. */
    OTHER,
    /** Index finger up, the other three curled: moves the pointer. */
    POINT,
    /** Thumb and index fingertips together: press. */
    PINCH,
    /** All four fingers straight: swipe, hold to pause, wave. */
    OPEN,
    /** All four fingers curled: hold to lock. */
    FIST,
}

/** What one frame's hand looks like. */
class Reading(
    val pose: Pose,
    /** Fingers pointing up (the wrist below the knuckles). Every command needs this. */
    val upright: Boolean,
    /** At least three of the four fingers straight: enough for a wave or a swipe, where the hand blurs. */
    val openish: Boolean,
    val pinched: Boolean,
    /** How straight each of the four fingers is, 0.3 (curled into the palm) to 1 (straight). */
    val fingers: FloatArray,
    /** Thumb tip to index tip, in palm lengths: in the picture, and in the hand model. */
    val pinch2: Float,
    val pinch3: Float,
)

/** Reads the hand's shape from its landmarks. All numbers to tune are here. */
object Poses {
    const val STRAIGHT = 0.88f      // a finger at least this straight is "up"
    const val NOT_STRAIGHT = 0.82f  // the other fingers must be below this for a pointing hand
    const val CURLED = 0.70f        // a finger below this is curled into the palm
    const val FIST_LOOSE = 0.80f    // in a fist one finger may be read as only half curled: this far, no further
    const val PINCH_INDEX = 0.55f   // the index finger bends for a pinch, but not this far: below it is a fist
    const val PINCH_ON_2D = 0.32f   // fingertips this close (in palm lengths) start a pinch...
    const val PINCH_ON_3D = 0.45f   // ...when the hand model agrees
    const val PINCH_OFF_2D = 0.48f  // and this far apart ends it (either one)
    const val PINCH_OFF_3D = 0.65f
    const val UPRIGHT = 0.5f        // cos(60 degrees): the hand may lean up to 60 degrees either way

    private val KNUCKLES = intArrayOf(5, 9, 13, 17)

    /** Tip-to-knuckle distance over the finger's length: 1 for a straight finger. */
    fun straightness(h: Hand, knuckle: Int): Float {
        val len = h.dist3(knuckle, knuckle + 1) + h.dist3(knuckle + 1, knuckle + 2) + h.dist3(knuckle + 2, knuckle + 3)
        return if (len <= 1e-6f) 0f else h.dist3(knuckle, knuckle + 3) / len
    }

    /** [on2], [on3]: how close the fingertips start a pinch for this person (see [Tuning]); letting go scales with them. */
    fun read(h: Hand, wasPinched: Boolean, on2: Float = PINCH_ON_2D, on3: Float = PINCH_ON_3D): Reading {
        val f = FloatArray(4) { straightness(h, KNUCKLES[it]) }
        val up = f.count { it >= STRAIGHT }
        val curled = f.count { it < CURLED }

        val dx = h.x(9) - h.x(0); val dy = h.y(9) - h.y(0)
        val len = sqrt(dx * dx + dy * dy)
        val upright = len > 0f && -dy >= UPRIGHT * len

        val p2 = h.dist2(4, 8) / h.size
        val p3 = h.dist3(4, 8) / h.worldSize
        // A fist also brings the thumb to the index finger, so a pinch needs the index finger not fully curled.
        val canPinch = f[0] >= PINCH_INDEX
        val pinched = canPinch && if (wasPinched) (p2 < on2 * PINCH_OFF_2D / PINCH_ON_2D && p3 < on3 * PINCH_OFF_3D / PINCH_ON_3D) else (p2 < on2 && p3 < on3)

        // A fist seen from the front hides the fingertips, and one of them is often read as less curled than it is.
        val rest = (1..3).count { f[it] < CURLED }
        val fist = !canPinch && (curled == 4 || (rest >= 2 && f[1] < FIST_LOOSE && f[2] < FIST_LOOSE && f[3] < FIST_LOOSE))
        val pose = when {
            fist -> Pose.FIST
            pinched -> Pose.PINCH
            up == 4 -> Pose.OPEN
            f[0] >= STRAIGHT && f[1] < NOT_STRAIGHT && f[2] < NOT_STRAIGHT && f[3] < NOT_STRAIGHT -> Pose.POINT
            else -> Pose.OTHER
        }
        val openish = !pinched && f.count { it >= STRAIGHT - 0.04f } >= 3
        return Reading(pose, upright, openish, pinched, f, p2, p3)
    }
}

/**
 * The "one euro" filter (Casiez, Roussel and Vogel, 2012): smooths a shaky position hard while it
 * is still and lightly while it moves fast, so the pointer is steady but does not lag.
 */
class OneEuro(private val minCutoff: Float = 1.2f, private val beta: Float = 5f, private val dCutoff: Float = 1.0f) {
    private var has = false
    private var x = 0f
    private var dx = 0f
    private var t = 0L

    fun reset() { has = false }

    /** [unit] is one palm length in the same units as [value], so the tuning is the same near and far. */
    fun filter(value: Float, tMs: Long, unit: Float): Float {
        if (!has || tMs <= t) { has = true; x = value; dx = 0f; t = tMs; return value }
        val dt = (tMs - t) / 1000f
        t = tMs
        val rawDx = (value - x) / dt
        dx += alpha(dCutoff, dt) * (rawDx - dx)
        val cutoff = minCutoff + beta * kotlin.math.abs(dx) / unit
        x += alpha(cutoff, dt) * (value - x)
        return x
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * Math.PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }
}
