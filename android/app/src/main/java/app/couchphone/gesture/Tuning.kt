package app.couchphone.gesture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * What the hand remote learns about the person using it, by itself, while they use it. Nothing is
 * asked and no pictures are kept: only these few numbers, on the phone.
 *
 *   How close thumb and fingertip come when this person pinches. Pinches that pressed teach it,
 *   and so do near misses: fingers that almost met, followed at once by a pinch that did press,
 *   were a pinch that was not understood. Tight pinchers get a stricter line (fewer presses by
 *   accident), loose pinchers a more generous one (fewer pinches missed).
 *
 *   How far thumb and fingertip are apart when this person just points: the line stays well
 *   under that, so a thumb resting near the finger does not press.
 *
 *   How much the fingertip trembles when held still: the pointer's resting room grows when the
 *   pointer keeps slipping out of rest without going anywhere, and slowly shrinks when it never does.
 *
 * Every number stays within fixed limits around the built-in one, so it cannot learn itself useless.
 */
class Tuning {
    /** Fingertips this close start a pinch (palm lengths): in the picture, and in the hand model. */
    @Volatile var on2 = Poses.PINCH_ON_2D; private set
    @Volatile var on3 = Poses.PINCH_ON_3D; private set
    /** Palm lengths the fingertip must leave its spot by before a resting pointer moves again. */
    @Volatile var restRoom = REST_ROOM; private set
    /** Something was learnt since [text] was last taken. */
    @Volatile var dirty = false; private set
    @Volatile var pinches = 0; private set

    private var m2 = 0f; private var d2 = 0f
    private var m3 = 0f; private var d3 = 0f
    private var apart2 = 0f; private var apart3 = 0f; private var aparts = 0

    /** A pinch that pressed (or was meant to): the closest thumb and fingertip came during it. */
    @Synchronized fun closed(p2: Float, p3: Float) {
        if (pinches == 0) { m2 = p2; m3 = p3; d2 = 0.03f; d3 = 0.04f }
        else {
            d2 += RATE * (abs(p2 - m2) - d2); m2 += RATE * (p2 - m2)
            d3 += RATE * (abs(p3 - m3) - d3); m3 += RATE * (p3 - m3)
        }
        if (pinches < 1_000_000) pinches++
        apply()
    }

    /** The hand is pointing, fingers apart. */
    @Synchronized fun apart(p2: Float, p3: Float) {
        if (aparts == 0) { apart2 = p2; apart3 = p3 } else { apart2 += 0.01f * (p2 - apart2); apart3 += 0.01f * (p3 - apart3) }
        if (aparts < 1_000_000) aparts++
        if (aparts % 200 == 0) apply()
    }

    /** The pointer came out of rest. [slipped]: it went nowhere and rested again (a tremble); else it was a real, long rest. */
    @Synchronized fun rest(slipped: Boolean) {
        val was = restRoom
        restRoom = (restRoom * if (slipped) 1.06f else 0.995f).coerceIn(REST_ROOM * 0.7f, REST_ROOM * 2f)
        if (abs(restRoom - was) > 1e-5f) dirty = true
    }

    private fun apply() {
        val a2 = on2; val a3 = on3
        on2 = line(m2, d2, apart2, Poses.PINCH_ON_2D)
        on3 = line(m3, d3, apart3, Poses.PINCH_ON_3D)
        if (abs(on2 - a2) > 0.002f || abs(on3 - a3) > 0.002f || pinches % 20 == 0) dirty = true
    }

    private fun line(m: Float, d: Float, apart: Float, builtIn: Float): Float {
        if (pinches < LEARN_AFTER) return builtIn
        var v = (m + 3f * d + 0.10f * builtIn / Poses.PINCH_ON_3D).coerceIn(builtIn * 0.8f, builtIn * 1.4f)
        if (aparts >= 200) v = max(builtIn * 0.7f, min(v, apart * 0.6f))
        return v
    }

    @Synchronized fun reset() {
        pinches = 0; aparts = 0; m2 = 0f; m3 = 0f; d2 = 0f; d3 = 0f; apart2 = 0f; apart3 = 0f
        on2 = Poses.PINCH_ON_2D; on3 = Poses.PINCH_ON_3D; restRoom = REST_ROOM; dirty = true
    }

    /** Everything learnt, to keep. */
    @Synchronized fun text(): String { dirty = false; return listOf(1f, pinches.toFloat(), m2, d2, m3, d3, aparts.toFloat(), apart2, apart3, restRoom).joinToString(",") }

    @Synchronized fun load(s: String?) {
        val v = s?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return
        if (v.size != 10 || v[0] != 1f || v.any { it.isNaN() || it.isInfinite() }) return
        pinches = v[1].toInt().coerceAtLeast(0); m2 = v[2]; d2 = v[3]; m3 = v[4]; d3 = v[5]
        aparts = v[6].toInt().coerceAtLeast(0); apart2 = v[7]; apart3 = v[8]
        restRoom = v[9].coerceIn(REST_ROOM * 0.7f, REST_ROOM * 2f)
        apply(); dirty = false
    }

    /** One line for the tools page. */
    fun summary(): String =
        if (pinches < LEARN_AFTER) "Learning your hand: $pinches of $LEARN_AFTER pinches seen."
        else "Learnt from $pinches pinches: pinch line ${pct(on3 / Poses.PINCH_ON_3D)}, steadying ${pct(restRoom / REST_ROOM)} of the built-in."

    private fun pct(v: Float) = "${(v * 100).toInt()}%"

    companion object {
        const val REST_ROOM = 0.05f
        const val LEARN_AFTER = 8
        private const val RATE = 0.08f
    }
}
