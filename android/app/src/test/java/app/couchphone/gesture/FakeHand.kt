package app.couchphone.gesture

import kotlin.math.cos
import kotlin.math.sin

/** Builds hands for the tests: a simple skeleton with each finger straight, bent or curled. */
object FakeHand {
    enum class Shape { OPEN, POINT, PINCH, FIST, RELAXED, SLACK_FIST }

    private val STRAIGHT = floatArrayOf(0f, 0f, 0f)
    private val BENT = floatArrayOf(40f, 60f, 30f)       // the index finger meeting the thumb
    private val CURLED = floatArrayOf(80f, 100f, 70f)    // into the palm
    private val HALF = floatArrayOf(60f, 70f, 30f)       // a curled finger the camera reads as only half curled
    private val KNUCKLES = arrayOf(floatArrayOf(-0.30f, -0.95f), floatArrayOf(-0.05f, -1.0f), floatArrayOf(0.18f, -0.95f), floatArrayOf(0.38f, -0.85f))
    private val BONES = arrayOf(floatArrayOf(0.42f, 0.26f, 0.22f), floatArrayOf(0.46f, 0.30f, 0.22f), floatArrayOf(0.42f, 0.27f, 0.22f), floatArrayOf(0.33f, 0.20f, 0.20f))

    /**
     * A hand with its wrist at ([x], [y]) pixels and a palm [size] pixels long, fingers up.
     * [turned] lays it on its side (fingers pointing right), which no gesture accepts.
     * [gap] opens a pinch: how far the thumb's tip is from the index finger's, in palm lengths.
     */
    fun make(x: Float, y: Float, size: Float, shape: Shape, turned: Boolean = false, gap: Float = 0f): Hand {
        val p = Array(21) { FloatArray(3) }   // in palm lengths: x right, y down, z towards the palm side
        val bends = when (shape) {
            Shape.OPEN, Shape.RELAXED -> arrayOf(STRAIGHT, STRAIGHT, STRAIGHT, STRAIGHT)
            Shape.POINT -> arrayOf(STRAIGHT, CURLED, CURLED, CURLED)
            Shape.PINCH -> arrayOf(BENT, CURLED, CURLED, CURLED)
            Shape.FIST -> arrayOf(CURLED, CURLED, CURLED, CURLED)
            Shape.SLACK_FIST -> arrayOf(CURLED, CURLED, HALF, CURLED)
        }
        for (f in 0 until 4) {
            val k = 5 + f * 4
            p[k][0] = KNUCKLES[f][0]; p[k][1] = KNUCKLES[f][1]
            var angle = 0f
            for (j in 0 until 3) {
                angle += bends[f][j]
                val a = Math.toRadians(angle.toDouble())
                p[k + j + 1][0] = p[k + j][0]
                p[k + j + 1][1] = p[k + j][1] - BONES[f][j] * cos(a).toFloat()
                p[k + j + 1][2] = p[k + j][2] + BONES[f][j] * sin(a).toFloat()
            }
        }
        // The thumb: out to the side for an open hand, tucked over the curled fingers otherwise, on the index tip for a pinch.
        val tip = when (shape) {
            Shape.OPEN, Shape.RELAXED -> floatArrayOf(-0.72f, -0.95f, 0f)
            Shape.PINCH -> floatArrayOf(p[8][0] - gap, p[8][1], p[8][2])
            Shape.POINT -> floatArrayOf(-0.10f, -0.60f, 0.30f)
            Shape.FIST, Shape.SLACK_FIST -> floatArrayOf(-0.20f, -0.75f, 0.35f)
        }
        p[1] = floatArrayOf(-0.25f, -0.25f, 0f)
        for (j in 2..4) { val t = (j - 1) / 3f; for (c in 0 until 3) p[j][c] = p[1][c] + (tip[c] - p[1][c]) * t }

        val px = FloatArray(42); val world = FloatArray(63)
        for (i in 0 until 21) {
            val ux = if (turned) -p[i][1] else p[i][0]
            val uy = if (turned) p[i][0] else p[i][1]
            px[i * 2] = x + ux * size; px[i * 2 + 1] = y + uy * size
            for (c in 0 until 3) world[i * 3 + c] = p[i][c] * 0.095f
        }
        return Hand(px, world)
    }
}

/** Records what the engine asked for. */
class Recorder : GestureOut {
    val clicks = ArrayList<Pair<Float, Float>>()
    val scrolls = ArrayList<Pair<Float, Float>>()
    val keys = ArrayList<String>()
    val said = ArrayList<String>()
    var x = -1f; var y = -1f; var visible = false; var pressed = false
    var mode = Mode.ASLEEP; var hint = Hint.NONE; var progress = 0f
    var dwell = 0f
    var menuOpen = false; var menuX = 0f; var menuY = 0f; var menuPick = -1; var menuFill = 0f
    override fun menu(open: Boolean, x: Float, y: Float, pick: Int, fill: Float) { menuOpen = open; menuX = x; menuY = y; menuPick = pick; menuFill = fill }
    override fun pointer(x: Float, y: Float, visible: Boolean, pressed: Boolean, dwell: Float) { this.x = x; this.y = y; this.visible = visible; this.pressed = pressed; this.dwell = dwell }
    override fun click(x: Float, y: Float) { clicks += x to y }
    override fun scroll(x: Float, y: Float, dx: Float, dy: Float) { scrolls += dx to dy }
    override fun key(name: String) { keys += name }
    override fun say(text: String) { said += text }
    override fun state(mode: Mode, hint: Hint, progress: Float) { this.mode = mode; this.hint = hint; this.progress = progress }
}
