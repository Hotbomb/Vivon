package app.couchphone.gesture

import app.couchphone.gesture.FakeHand.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class GestureEngineTest {
    private val out = Recorder()
    private val engine = GestureEngine(out)
    private var t = 1_000_000L
    private val size = 40f           // the palm in pixels: a hand about 3 m from the camera
    private val step = 33L           // 30 frames a second

    /** Shows the engine a hand (or none) for [ms], its wrist moving from ([x0], [y0]) to ([x1], [y1]). */
    private fun show(shape: Shape?, ms: Long, x0: Float = 600f, y0: Float = 400f, x1: Float = x0, y1: Float = y0, turned: Boolean = false) {
        val n = (ms / step).toInt().coerceAtLeast(1)
        for (i in 0 until n) {
            val k = if (n == 1) 1f else i / (n - 1f)
            engine.frame(t, shape?.let { FakeHand.make(x0 + (x1 - x0) * k, y0 + (y1 - y0) * k, size, it, turned) })
            t += step
        }
    }

    /** An open hand waving side to side around [x]. */
    private fun wave(ms: Long, x: Float = 600f, reach: Float = 1.2f) {
        val start = t
        while (t - start < ms) {
            val phase = (t - start) / 500.0 * 2 * Math.PI
            engine.frame(t, FakeHand.make(x + reach * size * sin(phase).toFloat(), 400f, size, Shape.OPEN))
            t += step
        }
    }

    private fun wake() { wave(1600); assertEquals(Mode.AWAKE, engine.mode); show(null, 600); show(Shape.POINT, 1700) }

    @Test fun readsShapes() {
        fun pose(s: Shape, turned: Boolean = false) = Poses.read(FakeHand.make(500f, 500f, 60f, s, turned), false)
        assertEquals(Pose.OPEN, pose(Shape.OPEN).pose)
        assertEquals(Pose.POINT, pose(Shape.POINT).pose)
        assertEquals(Pose.PINCH, pose(Shape.PINCH).pose)
        assertEquals(Pose.FIST, pose(Shape.FIST).pose)
        assertTrue(pose(Shape.OPEN).upright)
        assertFalse(pose(Shape.OPEN, turned = true).upright)
        assertTrue(pose(Shape.OPEN).openish)
        assertFalse(pose(Shape.FIST).openish)
    }

    @Test fun waveWakes() {
        assertEquals(Mode.ASLEEP, engine.mode)
        wave(1600)
        assertEquals(Mode.AWAKE, engine.mode)
        assertEquals(listOf("Ready"), out.said)
    }

    @Test fun stillOrDriftingHandDoesNotWake() {
        show(Shape.OPEN, 3000)
        show(Shape.OPEN, 3000, x0 = 300f, x1 = 900f)        // one slow pass across: a stroke, not a wave
        show(Shape.OPEN, 600, x0 = 900f, x1 = 800f)
        assertEquals(Mode.ASLEEP, engine.mode)
        assertTrue(out.keys.isEmpty() && out.touches.isEmpty())
    }

    @Test fun hintsToWaveWhileAsleep() {
        show(Shape.OPEN, 300)
        assertEquals(Hint.WAVE, out.hint)
        show(null, 600)
        assertEquals(Hint.NONE, out.hint)
    }

    @Test fun pointingMovesThePointerAndNothingElse() {
        wake()
        val x0 = out.x; val y0 = out.y
        assertTrue(out.visible)
        show(Shape.POINT, 800, x0 = 600f, x1 = 600f + size)   // one palm length to the right
        show(Shape.POINT, 500, x0 = 600f + size)
        // One third of the screen per palm length (the filter lags a little, so allow a margin).
        assertEquals(engine.screenW / 3f, out.x - x0, 60f)
        assertEquals(0f, out.y - y0, 10f)
        assertTrue(out.touches.isEmpty() && out.keys.isEmpty())
    }

    @Test fun pointerSpeedSetting() {
        engine.speed = 0.5f
        wake()
        val x0 = out.x
        show(Shape.POINT, 800, x0 = 600f, x1 = 600f + size)
        show(Shape.POINT, 500, x0 = 600f + size)
        assertEquals(engine.screenW / 6f, out.x - x0, 40f)
    }

    @Test fun pointerStaysOnTheScreen() {
        wake()
        show(Shape.POINT, 1500, x0 = 600f, x1 = 600f + 12 * size, y0 = 400f, y1 = 400f - 12 * size)
        assertEquals(engine.screenW - 1f, out.x, 0.01f)
        assertEquals(0f, out.y, 0.01f)
    }

    @Test fun pinchIsOneCleanTap() {
        wake()
        show(Shape.PINCH, 300)
        assertTrue(out.pressed)
        show(Shape.POINT, 300)
        assertFalse(out.pressed)
        assertEquals(listOf(GestureOut.DOWN, GestureOut.UP), out.touches.map { it.first })
        assertEquals(out.touches[0].second, out.touches[1].second, 0f)
        assertEquals(out.touches[0].third, out.touches[1].third, 0f)
    }

    @Test fun shakyPinchIsStillATap() {
        wake()
        show(Shape.PINCH, 400, x0 = 600f, x1 = 600f + 0.1f * size)    // a centimetre of wobble
        show(Shape.POINT, 300, x0 = 600f + 0.1f * size)
        assertEquals(listOf(GestureOut.DOWN, GestureOut.UP), out.touches.map { it.first })
    }

    @Test fun pinchAndMoveDrags() {
        wake()
        show(Shape.PINCH, 200)
        show(Shape.PINCH, 600, y0 = 400f, y1 = 400f - 1.5f * size)     // hand up: the page is dragged up
        show(Shape.PINCH, 200, y0 = 400f - 1.5f * size)
        show(Shape.POINT, 300, y0 = 400f - 1.5f * size)
        val kinds = out.touches.map { it.first }
        assertEquals(GestureOut.DOWN, kinds.first())
        assertEquals(GestureOut.UP, kinds.last())
        assertTrue(kinds.count { it == GestureOut.MOVE } > 5)
        assertTrue("dragged up", out.touches.last().third < out.touches.first().third - 200f)
    }

    @Test fun pinchWithoutPointingFirstDoesNothing() {
        wave(1600)
        show(null, 600)
        show(Shape.OPEN, 300)
        show(Shape.PINCH, 1500)
        assertTrue(out.touches.isEmpty())
    }

    @Test fun losingTheHandCancelsThePress() {
        wake()
        show(Shape.PINCH, 300)
        show(null, 200)                       // a blink: still pressed
        assertEquals(listOf(GestureOut.DOWN), out.touches.map { it.first })
        show(null, 500)
        assertEquals(listOf(GestureOut.DOWN, GestureOut.CANCEL), out.touches.map { it.first })
        assertFalse(out.pressed)
    }

    @Test fun swipeLeftIsBackOnce() {
        wake()
        show(Shape.OPEN, 300, x0 = 800f)
        show(Shape.OPEN, 250, x0 = 800f, x1 = 800f - 3 * size)
        show(Shape.OPEN, 500, x0 = 800f - 3 * size)
        assertEquals(listOf("back"), out.keys)
        assertEquals("Back", out.said.last())
    }

    @Test fun swipeLeftWithTheHandLeavingThePicture() {
        wake()
        show(Shape.OPEN, 300, x0 = 800f)
        show(Shape.OPEN, 200, x0 = 800f, x1 = 800f - 3 * size)
        show(null, 500)
        assertEquals(listOf("back"), out.keys)
    }

    @Test fun swipeRightUpOrSlowIsNothing() {
        wake()
        show(Shape.OPEN, 250, x0 = 600f, x1 = 600f + 3 * size)           // right
        show(null, 500)
        show(Shape.OPEN, 250, y0 = 500f, y1 = 500f - 3 * size)           // up
        show(null, 500)
        show(Shape.OPEN, 800, x0 = 800f, x1 = 800f - 1.2f * size)        // left, but slow and short
        assertTrue(out.keys.isEmpty())
    }

    @Test fun wavingWhileAwakeIsNotBack() {
        wake()
        wave(2000, reach = 1.5f)
        show(null, 600)
        assertFalse(out.keys.contains("back"))
    }

    @Test fun swipeCanBeTurnedOff() {
        engine.swipeOn = false
        wake()
        show(Shape.OPEN, 300, x0 = 800f)
        show(Shape.OPEN, 250, x0 = 800f, x1 = 800f - 3 * size)
        show(null, 500)
        assertTrue(out.keys.isEmpty())
    }

    @Test fun openHandHeldStillPausesOnce() {
        wake()
        show(Shape.OPEN, 600)
        assertEquals(Hint.HOLD_PAUSE, out.hint)
        assertTrue(out.progress > 0f)
        show(Shape.OPEN, 4000)
        assertEquals(listOf("play_pause"), out.keys)
        show(Shape.POINT, 400)                 // let go, then hold again: a second press
        show(Shape.OPEN, 2000)
        assertEquals(listOf("play_pause", "play_pause"), out.keys)
    }

    @Test fun wavingToWakeDoesNotPause() {
        wave(1600)
        show(Shape.OPEN, 1200)                 // the hand resting after the wave
        assertTrue(out.keys.isEmpty())
    }

    @Test fun fistLocksAndUnlocks() {
        wake()
        show(Shape.FIST, 600)
        assertEquals(Hint.HOLD_LOCK, out.hint)
        show(Shape.FIST, 4000)                 // held a long time: still only locked once
        assertEquals(Mode.LOCKED, engine.mode)
        assertEquals("Locked", out.said.last())
        show(null, 600)

        // Locked: nothing works.
        wave(2000)
        show(Shape.POINT, 500)
        show(Shape.PINCH, 500)
        show(Shape.OPEN, 2000)
        assertEquals(Mode.LOCKED, engine.mode)
        assertTrue(out.keys.isEmpty() && out.touches.isEmpty())
        assertFalse(out.visible)

        // It does not time out either.
        show(null, 30_000)
        assertEquals(Mode.LOCKED, engine.mode)

        show(Shape.FIST, 600)
        assertEquals(Hint.HOLD_UNLOCK, out.hint)
        show(Shape.FIST, 800)
        assertEquals(Mode.AWAKE, engine.mode)
        assertEquals("Unlocked", out.said.last())
    }

    @Test fun fistLocksFromAsleepToo() {
        show(Shape.FIST, 1500)
        assertEquals(Mode.LOCKED, engine.mode)
    }

    @Test fun fistOnItsSideDoesNotLock() {
        wake()
        show(Shape.FIST, 3000, turned = true)   // holding a cup
        assertEquals(Mode.AWAKE, engine.mode)
    }

    @Test fun fistCanBeTurnedOff() {
        engine.fistOn = false
        wake()
        show(Shape.FIST, 3000)
        assertEquals(Mode.AWAKE, engine.mode)
    }

    @Test fun fallsAsleepWithNoHand() {
        wake()
        show(null, 9000)
        assertEquals(Mode.AWAKE, engine.mode)
        show(null, 2000)
        assertEquals(Mode.ASLEEP, engine.mode)
        assertFalse(out.visible)
        show(Shape.POINT, 1000)                // asleep: pointing does nothing
        assertFalse(out.visible)
    }

    @Test fun pointerHidesWhenNotPointing() {
        wake()
        assertTrue(out.visible)
        show(Shape.RELAXED, 200, turned = true)
        show(null, 4500)
        assertFalse(out.visible)
        assertEquals(Mode.AWAKE, engine.mode)
    }
}
