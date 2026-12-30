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
    private fun show(shape: Shape?, ms: Long, x0: Float = 600f, y0: Float = 400f, x1: Float = x0, y1: Float = y0, turned: Boolean = false, gap: Float = 0f) {
        val n = (ms / step).toInt().coerceAtLeast(1)
        for (i in 0 until n) {
            val k = if (n == 1) 1f else i / (n - 1f)
            engine.frame(t, shape?.let { FakeHand.make(x0 + (x1 - x0) * k, y0 + (y1 - y0) * k, size, it, turned, gap) })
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
        assertTrue(out.keys.isEmpty() && out.clicks.isEmpty())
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
        assertTrue(out.clicks.isEmpty() && out.keys.isEmpty())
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

    @Test fun onePinchFillsTheCircleThenPresses() {
        wake()
        val x = out.x; val y = out.y
        show(Shape.PINCH, 300)
        assertTrue(out.pressed)
        assertTrue("the circle is filling", out.dwell > 0f)
        show(Shape.POINT, 300)
        assertTrue("not yet", out.clicks.isEmpty())
        show(Shape.POINT, 700)
        assertEquals(1, out.clicks.size)
        assertEquals("where the pointer was aimed", x, out.clicks[0].first, 1f)
        assertEquals(y, out.clicks[0].second, 1f)
        show(Shape.POINT, 2000)
        assertEquals(1, out.clicks.size)
    }

    /** Two pinches: the menu is open, and nothing was pressed. */
    private fun openMenu() {
        wake()
        show(Shape.PINCH, 200); show(Shape.POINT, 200)
        show(Shape.PINCH, 200); show(Shape.POINT, 200)
    }

    @Test fun twoPinchesOpenTheMenuAndPressNothing() {
        openMenu()
        assertTrue(out.menuOpen)
        assertEquals("nothing chosen yet", -1, out.menuPick)
        show(Shape.POINT, 300)
        assertTrue(out.clicks.isEmpty()); assertTrue(out.keys.isEmpty())
    }

    @Test fun movingUpAndPinchingGoesHome() {
        openMenu()
        show(Shape.POINT, 400, y0 = 400f, y1 = 400f - 0.4f * size)
        assertEquals(0, out.menuPick)
        show(Shape.PINCH, 200, y0 = 400f - 0.4f * size)
        assertEquals(listOf("home"), out.keys)
        assertFalse("Home closes the menu", out.menuOpen)
        show(Shape.POINT, 2500, y0 = 400f - 0.4f * size)
        assertTrue(out.clicks.isEmpty())
        assertEquals(1, out.keys.size)
    }

    @Test fun volumeKeepsTheMenuOpenForMoreSteps() {
        engine.dwellOn = false
        openMenu()
        // up and to the right: Volume up
        show(Shape.POINT, 400, x0 = 600f, x1 = 600f + 0.35f * size, y0 = 400f, y1 = 400f - 0.2f * size)
        assertEquals(1, out.menuPick)
        val x = 600f + 0.35f * size; val y = 400f - 0.2f * size
        show(Shape.PINCH, 200, x0 = x, y0 = y); show(Shape.POINT, 300, x0 = x, y0 = y)
        show(Shape.PINCH, 200, x0 = x, y0 = y); show(Shape.POINT, 300, x0 = x, y0 = y)
        assertEquals(listOf("volume_up", "volume_up"), out.keys)
        assertTrue(out.menuOpen)
    }

    @Test fun pinchInTheMiddleClosesTheMenu() {
        openMenu()
        show(Shape.POINT, 300)
        show(Shape.PINCH, 200); show(Shape.POINT, 200)
        assertFalse(out.menuOpen)
        show(Shape.POINT, 2000)
        assertTrue(out.keys.isEmpty()); assertTrue(out.clicks.isEmpty())
    }

    @Test fun holdingStillOnAnEntryChoosesItOnce() {
        engine.dwellOn = true
        openMenu()
        show(Shape.POINT, 400, x0 = 600f, x1 = 600f - 0.35f * size, y0 = 400f, y1 = 400f + 0.2f * size)   // down left: Back
        assertEquals(4, out.menuPick)
        show(Shape.POINT, 1600, x0 = 600f - 0.35f * size, y0 = 400f + 0.2f * size)
        assertEquals(listOf("back"), out.keys)
        assertFalse(out.menuOpen)
        assertTrue(out.clicks.isEmpty())
    }

    @Test fun theMenuClosesWhenTheHandIsLowered() {
        openMenu()
        show(null, 1600)
        assertFalse(out.menuOpen)
        assertTrue(out.keys.isEmpty())
    }

    @Test fun theMenuClosesByItselfAfterAWhile() {
        engine.dwellOn = false
        openMenu()
        show(Shape.POINT, 6500)
        assertFalse(out.menuOpen)
        assertTrue(out.keys.isEmpty()); assertTrue(out.clicks.isEmpty())
    }

    @Test fun theMenuStaysOnTheScreenNearACorner() {
        wake()
        show(Shape.POINT, 1500, x0 = 600f, x1 = 600f + 12 * size, y0 = 400f, y1 = 400f - 12 * size)
        val x = 600f + 12 * size; val y = 400f - 12 * size
        show(Shape.PINCH, 200, x0 = x, y0 = y); show(Shape.POINT, 200, x0 = x, y0 = y)
        show(Shape.PINCH, 200, x0 = x, y0 = y); show(Shape.POINT, 200, x0 = x, y0 = y)
        assertTrue(out.menuOpen)
        val reach = (GestureEngine.MENU_R + GestureEngine.MENU_ITEM) * engine.screenH
        assertTrue(out.menuX + reach <= engine.screenW); assertTrue(out.menuY - reach >= 0f)
    }

    @Test fun movingAwayCallsThePressOff() {
        wake()
        show(Shape.PINCH, 200)
        show(Shape.POINT, 400, x0 = 600f, x1 = 600f + 1.5f * size)
        show(Shape.POINT, 1500, x0 = 600f + 1.5f * size)
        assertTrue(out.clicks.isEmpty())
    }

    @Test fun twoQuickPinchesThatBarelyLetGoOpenTheMenu() {
        wake()
        show(Shape.PINCH, 150)
        show(Shape.PINCH, 120, gap = 0.3f)     // the fingers part three centimetres: not far enough to count as letting go
        assertTrue("still one pinch as far as the shape goes", out.pressed)
        show(Shape.PINCH, 150)
        assertTrue(out.menuOpen)
        show(Shape.POINT, 1200)
        assertTrue(out.clicks.isEmpty()); assertTrue(out.keys.isEmpty())
    }

    @Test fun oneWrongReadingInAHeldPinchIsNotASecondPinch() {
        wake()
        show(Shape.PINCH, 200)
        show(Shape.PINCH, step, gap = 0.3f)    // one picture
        show(Shape.PINCH, 200)
        show(Shape.POINT, 900)
        assertFalse(out.menuOpen)
        assertEquals(1, out.clicks.size)
    }

    @Test fun aPinchThatLoosensSlowlyIsStillOneClick() {
        wake()
        show(Shape.PINCH, 300)
        show(Shape.PINCH, 300, gap = 0.2f)
        show(Shape.PINCH, 200, gap = 0.3f)
        show(Shape.POINT, 900)
        assertFalse(out.menuOpen)
        assertEquals(1, out.clicks.size)
    }

    @Test fun aLongHeldPinchIsStillOneClick() {
        wake()
        show(Shape.PINCH, 2500)
        show(Shape.POINT, 300)
        assertEquals(1, out.clicks.size)
        assertTrue(out.scrolls.isEmpty())
    }

    @Test fun shakyPinchIsStillAClick() {
        wake()
        show(Shape.PINCH, 400, x0 = 600f, x1 = 600f + 0.1f * size)    // a centimetre of wobble
        show(Shape.POINT, 900, x0 = 600f + 0.1f * size)
        assertEquals(1, out.clicks.size)
        assertTrue(out.scrolls.isEmpty())
    }

    @Test fun pinchAndMoveScrollsAndDoesNotClick() {
        wake()
        val x = out.x; val y = out.y
        show(Shape.PINCH, 200)
        show(Shape.PINCH, 600, y0 = 400f, y1 = 400f - 1.5f * size)     // hand up: the page is dragged up
        show(Shape.PINCH, 200, y0 = 400f - 1.5f * size)
        show(Shape.POINT, 300, y0 = 400f - 1.5f * size)
        assertTrue(out.clicks.isEmpty())
        assertTrue(out.scrolls.size > 5)
        assertTrue("dragged up", out.scrolls.sumOf { it.second.toDouble() } < -200.0)
        assertEquals("the pointer stays put while scrolling", x, out.x, 1f)
        assertEquals(y, out.y, 1f)
    }

    @Test fun oneWrongPinchReadingDoesNotClick() {
        wake()
        for (i in 0 until 6) { show(Shape.PINCH, 66); show(Shape.POINT, 200) }   // two frames at a time: flicker, not a pinch
        assertTrue(out.clicks.isEmpty())
    }

    @Test fun loweringTheHandAndPointingAgainCarriesOnFromThePointer() {
        wake()
        show(Shape.POINT, 500, x0 = 600f, x1 = 600f + 0.35f * size)
        val x = out.x; val y = out.y
        show(null, 1200)                                    // hand down
        show(Shape.POINT, 500, x0 = 300f, y0 = 700f)        // up again somewhere else
        assertEquals("no jump", x, out.x, 1f); assertEquals(y, out.y, 1f)
        show(Shape.POINT, 500, x0 = 300f, x1 = 300f + 0.35f * size, y0 = 700f)
        assertTrue(out.x > x + 50f)
    }

    @Test fun aStillFingerGivesAStillPointer() {
        wake()
        val x = out.x; val y = out.y
        // The finger "still": a wobble of two pixels in the picture, for ten seconds, never a real move.
        for (i in 0 until 300) { engine.frame(t, FakeHand.make(600f + 2f * sin(i * 0.9).toFloat(), 400f + 2f * sin(i * 1.7).toFloat(), size, Shape.POINT)); t += step }
        assertEquals(x, out.x, 6f); assertEquals(y, out.y, 6f)
    }

    @Test fun holdingStillPressesOnceWhenTurnedOn() {
        wake()
        show(Shape.POINT, 3000)
        assertTrue("off unless asked for", out.clicks.isEmpty())
        engine.dwellOn = true
        show(Shape.POINT, 400, x0 = 600f, x1 = 600f + size)     // move somewhere
        show(Shape.POINT, 1000, x0 = 600f + size)
        assertTrue(out.clicks.isEmpty()); assertTrue(out.dwell > 0f)
        show(Shape.POINT, 4000, x0 = 600f + size)
        assertEquals("once, however long it is held", 1, out.clicks.size)
        show(Shape.POINT, 400, x0 = 600f + size, x1 = 600f)     // away and still again: another
        show(Shape.POINT, 2000, x0 = 600f)
        assertEquals(2, out.clicks.size)
    }

    @Test fun pinchWithoutPointingFirstDoesNothing() {
        wave(1600)
        show(null, 600)
        show(Shape.OPEN, 300)
        show(Shape.PINCH, 1500)
        show(Shape.OPEN, 300)
        assertTrue(out.clicks.isEmpty() && out.scrolls.isEmpty())
    }

    @Test fun losingTheHandMidPinchDoesNotClick() {
        wake()
        show(Shape.PINCH, 300)
        show(null, 200)                       // a blink: still pressed
        assertTrue(out.pressed)
        show(null, 500)
        assertFalse(out.pressed)
        assertTrue(out.clicks.isEmpty())
    }

    @Test fun pointerFollowsTheFingertipNotThePalm() {
        wake()
        val x = out.x
        // The same wrist, but the hand is twice as near: only the fingertip is somewhere else.
        val tipBefore = FakeHand.make(600f, 400f, size, Shape.POINT).y(8)
        show(Shape.POINT, 600, y0 = 400f, y1 = 400f - size)
        assertTrue(out.y < engine.screenH / 2f - 100f)
        assertEquals(x, out.x, 2f)
        assertTrue(tipBefore < 400f)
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

    @Test fun swipeRightIsForwardOnce() {
        wake()
        show(Shape.OPEN, 300, x0 = 500f)
        show(Shape.OPEN, 250, x0 = 500f, x1 = 500f + 3 * size)
        show(Shape.OPEN, 500, x0 = 500f + 3 * size)
        assertEquals(listOf("forward"), out.keys)
        assertEquals("Forward", out.said.last())
    }

    @Test fun bringingTheHandBackAfterASwipeIsNotASwipeTheOtherWay() {
        wake()
        show(Shape.OPEN, 300, x0 = 800f)
        show(Shape.OPEN, 250, x0 = 800f, x1 = 800f - 3 * size)
        show(Shape.OPEN, 400, x0 = 800f - 3 * size)
        show(Shape.OPEN, 250, x0 = 800f - 3 * size, x1 = 800f)          // back to where it started
        show(Shape.OPEN, 600, x0 = 800f)
        assertEquals(listOf("back"), out.keys)
    }

    @Test fun backThenForwardAfterAMoment() {
        wake()
        show(Shape.OPEN, 300, x0 = 800f)
        show(Shape.OPEN, 250, x0 = 800f, x1 = 800f - 3 * size)
        show(Shape.OPEN, 1700, x0 = 800f - 3 * size)
        show(Shape.OPEN, 250, x0 = 800f - 3 * size, x1 = 800f)
        show(null, 500)
        assertEquals("back", out.keys.first())
        assertEquals("forward", out.keys.last())
    }

    @Test fun swipeUpOrSlowIsNothing() {
        wake()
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
        show(Shape.OPEN, 1400)                 // long enough to start a swipe: not a pause yet
        assertTrue(out.keys.isEmpty())
        assertEquals(Hint.HOLD_PAUSE, out.hint)
        assertTrue(out.progress > 0f)
        show(Shape.OPEN, 4000)
        assertEquals(listOf("play_pause"), out.keys)
        show(Shape.POINT, 400)                 // let go, then hold again: a second press
        show(Shape.OPEN, 3000)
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
        assertTrue(out.keys.isEmpty() && out.clicks.isEmpty())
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

    @Test fun leftAloneItLocksInsteadOfSleeping() {
        engine.lockWhenIdle = true
        show(Shape.OPEN, 300)
        assertEquals("starts locked", Mode.LOCKED, engine.mode)
        wave(1600)
        assertEquals("a wave does not unlock", Mode.LOCKED, engine.mode)
        show(Shape.FIST, 1300)
        assertEquals(Mode.AWAKE, engine.mode)
        show(null, 400); show(Shape.POINT, 15_000)
        assertEquals("in use: stays on", Mode.AWAKE, engine.mode)
        show(null, 21_000)
        assertEquals(Mode.LOCKED, engine.mode)
        assertEquals("Locked", out.said.last())
        show(Shape.PINCH, 600); show(Shape.OPEN, 3000)
        assertTrue(out.clicks.isEmpty() && out.keys.isEmpty())
    }

    @Test fun aFistWithOneFingerReadHalfCurledStillLocks() {
        assertEquals(Pose.FIST, Poses.read(FakeHand.make(500f, 500f, 60f, Shape.SLACK_FIST), false).pose)
        wake()
        show(Shape.SLACK_FIST, 1300)
        assertEquals(Mode.LOCKED, engine.mode)
    }

    @Test fun aFistReadWronglyForAMomentDoesNotStartTheHoldAgain() {
        wake()
        show(Shape.FIST, 500)
        show(Shape.POINT, 150)                 // a few bad pictures
        show(Shape.FIST, 600)
        assertEquals(Mode.LOCKED, engine.mode)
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

    // ---------------------------------------------------------------- learning

    @Test fun tightPinchesMakeThePinchLineStricterButOnlySoFar() {
        val tune = Tuning()
        repeat(40) { tune.closed(0.05f, 0.08f) }
        assertTrue(tune.on3 < Poses.PINCH_ON_3D)
        assertTrue(tune.on3 >= Poses.PINCH_ON_3D * 0.8f - 1e-4f)
    }

    @Test fun loosePinchesMakeItMoreGenerousButOnlySoFar() {
        val tune = Tuning()
        repeat(60) { tune.closed(0.4f, 0.6f) }
        assertTrue(tune.on3 > Poses.PINCH_ON_3D)
        assertTrue(tune.on3 <= Poses.PINCH_ON_3D * 1.4f + 1e-4f)
        assertTrue(tune.on2 <= Poses.PINCH_ON_2D * 1.4f + 1e-4f)
    }

    @Test fun aThumbThatRestsNearTheFingerKeepsTheLineLow() {
        val tune = Tuning()
        repeat(60) { tune.closed(0.4f, 0.6f) }
        repeat(400) { tune.apart(0.5f, 0.7f) }
        assertTrue(tune.on3 <= 0.7f * 0.6f + 1e-4f)
    }

    @Test fun whatWasLearntSurvivesBeingSavedAndLoaded() {
        val a = Tuning()
        repeat(30) { a.closed(0.3f, 0.5f) }; repeat(10) { a.rest(true) }
        val b = Tuning(); b.load(a.text())
        assertEquals(a.on3, b.on3, 1e-4f); assertEquals(a.on2, b.on2, 1e-4f); assertEquals(a.restRoom, b.restRoom, 1e-4f)
        b.load("rubbish"); assertEquals(a.on3, b.on3, 1e-4f)
    }

    @Test fun tremblingWidensTheRestingRoomWithinLimits() {
        val tune = Tuning()
        repeat(100) { tune.rest(true) }
        assertEquals(Tuning.REST_ROOM * 2f, tune.restRoom, 1e-4f)
        repeat(2000) { tune.rest(false) }
        assertEquals(Tuning.REST_ROOM * 0.7f, tune.restRoom, 1e-4f)
    }

    @Test fun pinchesTeachTheEngine() {
        wake()
        repeat(10) { show(Shape.PINCH, 200); show(Shape.POINT, 1200) }
        assertEquals(10, engine.tune.pinches)
        assertEquals(10, out.clicks.size)
    }
}
