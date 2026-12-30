package app.couchphone.gesture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Mode {
    /** Nothing happens until a wave (or a held fist, which locks). */
    ASLEEP,
    /** Gestures work. Goes back to sleep after a while with no hand up. */
    AWAKE,
    /** Everything is ignored except a held fist, which unlocks. Does not time out. */
    LOCKED,
}

/** What the corner badge on the TV should say besides the mode. */
enum class Hint { NONE, WAVE, HOLD_PAUSE, HOLD_LOCK, HOLD_UNLOCK, LOCKED_HAND }

/** What the gestures do. The engine only decides; this carries it out. */
interface GestureOut {
    /** The pointer on the TV, in screen pixels. */
    /** [dwell] 0 to 1: how far a hold-still press has got (a ring fills around the pointer). */
    fun pointer(x: Float, y: Float, visible: Boolean, pressed: Boolean, dwell: Float)
    /** A press where the pointer is. */
    fun click(x: Float, y: Float)
    /** A pinch being dragged with the pointer at [x], [y]: the hand moved [dx], [dy] screen pixels since the last call. */
    fun scroll(x: Float, y: Float, dx: Float, dy: Float)
    /** A remote key: "back", "forward", "play_pause", or one of the menu's. */
    fun key(name: String)
    /** A word to flash on the TV: what was just understood. */
    fun say(text: String)
    /**
     * The ring menu, its middle at [x], [y]. [pick] is the entry the pointer is on ([GestureEngine.MENU], or -1 for
     * none), [fill] 0 to 1 how far holding still on it has got.
     */
    fun menu(open: Boolean, x: Float, y: Float, pick: Int, fill: Float)
    fun state(mode: Mode, hint: Hint, progress: Float)
}

/**
 * Turns hands seen by the camera into pointer moves, presses and keys.
 *
 *   wave an open hand            wake up
 *   index finger up, move        move the pointer
 *   pinch thumb and index        the pointer's circle fills, then it presses (move away to call it off)
 *   pinch twice                  a ring menu around the pointer: Home, Back, Play / Pause, volume.
 *                                Move towards one and pinch (or hold still); pinch in the middle to close
 *   pinch, hold and move         scroll
 *   open hand, swipe left        Back
 *   open hand, swipe right       Forward
 *   open hand, held still        Play / Pause
 *   fist, held still             lock, and again to unlock
 *
 * Call [frame] once per camera frame, with the hand or null. No Android here, so it runs in tests.
 */
class GestureEngine(private val out: GestureOut) {
    var mode = Mode.ASLEEP; private set

    // Settings. Read on the camera thread, set from anywhere.
    @Volatile var speed = 1f
    @Volatile var swipeOn = true
    @Volatile var palmOn = true
    @Volatile var fistOn = true
    /** Holding the pointer still presses, as a second way besides the pinch. */
    @Volatile var dwellOn = false
    /** Left alone, the remote locks (a held fist unlocks) instead of falling asleep (a wave wakes). */
    @Volatile var lockWhenIdle = false
    @Volatile var screenW = 1920
    @Volatile var screenH = 1080
    /** What it has learnt about this person's hand. Learns by itself; keep [Tuning.text] to remember it. */
    val tune = Tuning()

    /** The last frame's reading, for the camera check screen. */
    @Volatile var last: Reading? = null; private set
    @Volatile var stable = Pose.OTHER; private set

    private var lastHandT = -100_000L
    private var sRef = 1f             // the palm's length in pixels, smoothed
    private var pinchLatch = false
    private var lastRaw = Pose.OTHER
    private var rawCount = 0
    private var rawSince = 0L
    private var pointFrames = 0
    private var lastIntent = 0L
    private var wokeAt = 0L

    // pointer
    private var px = -1f; private var py = -1f
    private val fx = OneEuro(); private val fy = OneEuro()     // the index fingertip: where the pointer goes
    private val gx = OneEuro(); private val gy = OneEuro()     // the palm: steady while the fingers pinch
    private var following = false
    private var ax = 0f; private var ay = 0f
    private var bx = 0f; private var by = 0f
    private class Spot(val t: Long, val x: Float, val y: Float)
    private val spots = ArrayDeque<Spot>()         // where the pointer has just been
    private var lastPointT = -100_000L
    private var lastPointerT = -100_000L
    private var dwellT = 0L; private var dwellX = 0f; private var dwellY = 0f; private var dwellDone = true
    private var shownDwell = 0f
    private var pendOn = false; private var pendT = 0L; private var pendX = 0f; private var pendY = 0f
    // the ring menu
    private var menuOn = false; private var menuX = 0f; private var menuY = 0f
    private var menuPick = -1; private var menuT = 0L; private var menuStill = 0L
    private var menuFired = false; private var menuFiredT = 0L
    private var shownMenu = false; private var shownPick = -1; private var shownFill = 0f
    private var shownVisible = false; private var shownPressed = false; private var shownX = -1f; private var shownY = -1f

    // press
    private var touching = false
    private var dragging = false
    private var pinchAx = 0f; private var pinchAy = 0f
    private var pinchT = 0L
    private var lastApartT = -100_000L
    private var lastFrameT = 0L
    private var resting = false; private var restX = 0f; private var restY = 0f; private var restT = 0L
    private var leftT = -100_000L; private var leftX = 0f; private var leftY = 0f
    // learning the pinch
    private var wasTouching = false; private var min2 = 9f; private var min3 = 9f
    private var dipOn = false; private var dip2 = 9f; private var dip3 = 9f
    private var missT = -100_000L; private var miss2 = 0f; private var miss3 = 0f
    private var vSmooth = 0f; private var slowSince = 0L
    private var lastTouchEnd = -100_000L
    // the second of two quick pinches, made without really letting go of the first
    private var reLo2 = 9f; private var reLo3 = 9f; private var reHi2 = 0f
    private var reOpen = false; private var reOpenT = 0L

    // holds (open hand: pause, fist: lock)
    private var holdPose = Pose.OTHER
    private var holdStart = 0L
    private var holdX = 0f; private var holdY = 0f
    private var holdSeenT = 0L
    private var mustRelease = false    // a hold fired: the hand must let go before the next one
    private var holdBlockUntil = 0L

    // swipe
    private class Dot(val t: Long, val x: Float, val y: Float)
    private val trail = ArrayDeque<Dot>()          // where the open hand has just been
    private var swipeT = -1L                       // a swipe waiting to be confirmed, or -1
    private var swipeDir = -1                      // -1 to the left (Back), 1 to the right (Forward)
    private var swipeExt = 0f                      // the furthest the hand has got that way
    private var swipeLastDir = 0; private var swipeLastT = -100_000L
    private var swipeBlockUntil = 0L

    // wave
    private var waveHas = false
    private var waveDir = 0
    private var waveMin = 0f; private var waveMax = 0f; private var waveExt = 0f
    private var waveT0 = 0L; private var waveLastT = -100_000L
    private var waveTurns = 0

    private var shownMode: Mode? = null; private var shownHint = Hint.NONE; private var shownProgress = -1f

    fun frame(t: Long, hand: Hand?) {
        var r: Reading? = null
        if (hand != null) {
            if (t - lastHandT > NEW_HAND_MS) { sRef = hand.size; pinchLatch = false; following = false }
            else sRef += 0.15f * (hand.size - sRef)
            lastHandT = t
            r = Poses.read(hand, pinchLatch, tune.on2, tune.on3)
            pinchLatch = r.pinched
            last = r
            val raw = if (r.upright) r.pose else Pose.OTHER
            // A pinch has to be seen a frame longer than the others: one wrong reading must not press.
            if (raw == lastRaw) { if (++rawCount >= STABLE_FRAMES && (raw != Pose.PINCH || t - rawSince >= PINCH_MS)) stable = raw }
            else { lastRaw = raw; rawCount = 1; rawSince = t }
            // Index finger up and not an open hand or a fist: good enough to steer the pointer.
            pointFrames = if (r.upright && r.fingers[0] >= Poses.STRAIGHT && !r.openish && r.pose != Pose.FIST && r.pose != Pose.OPEN) pointFrames + 1 else 0
            // How far apart thumb and fingertip have just been: a pinch is fingers closing, not fingers that were never apart.
            if (!r.pinched && r.pinch3 >= PINCH_FROM) lastApartT = t
            if (r.upright && stable != Pose.OTHER) lastIntent = t
        } else if (t - lastHandT > LOST_MS) {
            // Gone for longer than a blink: forget the shape. (A blink keeps it, so a drag survives.)
            stable = Pose.OTHER; lastRaw = Pose.OTHER; rawCount = 0; pinchLatch = false; following = false; last = null
        }

        if (mode == Mode.ASLEEP && lockWhenIdle && fistOn) mode = Mode.LOCKED
        val held = holds(t, hand)
        when (mode) {
            Mode.ASLEEP -> wave(t, hand, r)
            Mode.AWAKE -> {
                point(t, hand, r)
                pending(t, r)
                menu(t, r)
                learn(t, r)
                swipe(t, hand, r)
                if (!touching && t - lastIntent > (if (lockWhenIdle && fistOn) LOCK_MS else SLEEP_MS)) {
                    following = false; resetWave(); trail.clear(); swipeT = -1; pendOn = false; menuOn = false
                    if (lockWhenIdle && fistOn) { mode = Mode.LOCKED; out.say("Locked") } else mode = Mode.ASLEEP
                }
            }
            Mode.LOCKED -> {}
        }
        showPointer(t)
        showMenu(t)
        report(hand, r, held)
    }

    // ---------------------------------------------------------------- wake

    private fun resetWave() { waveHas = false; waveDir = 0; waveTurns = 0 }

    /** Asleep: an open hand going one way, back, and again (three strokes) wakes. */
    private fun wave(t: Long, hand: Hand?, r: Reading?) {
        if (hand == null || r == null || !r.openish || !r.upright) {
            if (t - waveLastT > WAVE_GAP_MS) resetWave()
            return
        }
        waveLastT = t
        val x = hand.cx
        val stroke = WAVE_STROKE * sRef
        if (waveDir == 0) {
            if (!waveHas) { waveHas = true; waveMin = x; waveMax = x; waveTurns = 0; return }
            waveMin = min(waveMin, x); waveMax = max(waveMax, x)
            if (x - waveMin >= stroke) { waveDir = 1; waveExt = x; waveT0 = t }
            else if (waveMax - x >= stroke) { waveDir = -1; waveExt = x; waveT0 = t }
            return
        }
        if (t - waveT0 > WAVE_MS) { resetWave(); return }
        if (waveDir == 1) {
            if (x > waveExt) waveExt = x else if (waveExt - x >= stroke) { waveDir = -1; waveExt = x; waveTurns++ }
        } else {
            if (x < waveExt) waveExt = x else if (x - waveExt >= stroke) { waveDir = 1; waveExt = x; waveTurns++ }
        }
        if (waveTurns >= 2) wake(t, "Ready")
    }

    private fun wake(t: Long, word: String) {
        mode = Mode.AWAKE
        wokeAt = t; lastIntent = t
        resetWave(); trail.clear(); swipeT = -1
        holdPose = Pose.OTHER; holdBlockUntil = t + AFTER_WAKE_MS
        swipeBlockUntil = t + AFTER_WAKE_MS
        following = false
        out.say(word)
    }

    // ---------------------------------------------------------------- pointer and press

    private fun point(t: Long, hand: Hand?, r: Reading?) {
        if (hand == null || r == null) {
            // The hand went away mid-press: nothing is pressed.
            if (touching && t - lastHandT > LOST_MS) { touching = false; dragging = false }
            return
        }
        // Once the pointer follows the finger it keeps following while the index finger is up, even
        // if the other fingers are not neatly curled: a pointer that stops and starts feels broken.
        val loose = following && r.upright && r.fingers[0] >= LOOSE_INDEX && r.pose != Pose.OPEN && r.pose != Pose.FIST && !r.openish
        val control = touching || stable == Pose.POINT || stable == Pose.PINCH || loose || pointFrames >= STABLE_FRAMES
        if (!control) { following = false; return }
        if (px < 0f) { px = screenW / 2f; py = screenH / 2f }
        lastPointerT = t
        val frameT = lastFrameT; lastFrameT = t
        if (t - frameT > 300) following = false     // a gap: start again from where the finger is now

        // One third of the screen's width per palm length: about 30 cm of hand crosses the screen.
        val gain = screenW / 3f * speed / sRef
        var dx = 0f; var dy = 0f      // the fingertip's move
        var hx = 0f; var hy = 0f      // the palm's move
        if (!following) {
            fx.reset(); fy.reset(); gx.reset(); gy.reset(); following = true; spots.clear()
            resting = false; vSmooth = 0f; slowSince = t
            dwellT = t; dwellX = px; dwellY = py; dwellDone = true     // raising the hand is not a hold-still press
            ax = fx.filter(hand.x(8), t, sRef); ay = fy.filter(hand.y(8), t, sRef)
            bx = gx.filter(hand.cx, t, sRef); by = gy.filter(hand.cy, t, sRef)
        } else {
            val nx = fx.filter(hand.x(8), t, sRef); val ny = fy.filter(hand.y(8), t, sRef)
            // A quick sweep goes further than a slow one of the same length, up to twice as far: the
            // far side of the screen is in reach without running out of arm, and slow stays exact.
            val dt = ((t - frameT).coerceIn(5L, 200L)) / 1000f
            val v = sqrt((nx - ax) * (nx - ax) + (ny - ay) * (ny - ay)) / sRef / dt      // palm lengths a second
            val boost = 1f + ((v - BOOST_FROM) / (BOOST_FULL - BOOST_FROM)).coerceIn(0f, 1f)
            // A finger held still is never quite still in the picture. So once it has stopped, the
            // pointer rests: it stays exactly where it is until the fingertip has clearly left the
            // spot, and only then follows again. Without this it creeps away by itself.
            vSmooth += 0.3f * (v - vSmooth)
            if (resting) {
                val ox = nx - restX; val oy = ny - restY
                val room = tune.restRoom * sRef
                if (ox * ox + oy * oy > room * room) {
                    resting = false; slowSince = t
                    // A long, undisturbed rest: the room could be a little smaller.
                    if (t - restT > 1500) tune.rest(false)
                    leftT = t; leftX = restX; leftY = restY
                }
            } else {
                if (vSmooth >= REST_SPEED) slowSince = t
                else if (t - slowSince >= REST_AFTER_MS) {
                    resting = true; restX = nx; restY = ny; restT = t
                    // Out of rest and straight back into it, on the same spot: that was a tremble, not a move.
                    val bx0 = nx - leftX; val by0 = ny - leftY; val near = 1.6f * tune.restRoom * sRef
                    if (t - leftT < 600 && bx0 * bx0 + by0 * by0 < near * near) tune.rest(true)
                }
                dx = (nx - ax) * gain * boost; dy = (ny - ay) * gain * boost
            }
            ax = nx; ay = ny
            val mx = gx.filter(hand.cx, t, sRef); val my = gy.filter(hand.cy, t, sRef)
            hx = (mx - bx) * gain; hy = (my - by) * gain
            bx = mx; by = my
        }

        if (!touching) {
            val armed = (t - lastPointT <= ARM_MS || t - lastTouchEnd <= ARM_MS) && t - lastApartT <= APART_MS
            if (stable == Pose.PINCH && armed) {
                touching = true; dragging = false; pinchAx = bx; pinchAy = by; pinchT = t
                reOpen = false; reLo2 = r.pinch2; reLo3 = r.pinch3
                dwellT = t; dwellDone = true
                // Closing the fingers pulls the fingertip down: press where it pointed a moment before.
                // (In the menu: back to where it was just before they began to close. The entries are big.)
                (if (menuOn) spots.lastOrNull() else spots.lastOrNull { t - it.t >= PINCH_REWIND_MS })?.let { px = it.x; py = it.y }
                if (menuOn) menuChoose(t)
                else if (pendOn) {
                    // The second pinch of two: the menu, around where the first one aimed. Nothing is pressed.
                    pendOn = false; openMenu(t, pendX, pendY)
                } else { pendOn = true; pendT = t; pendX = px; pendY = py }
            } else if (stable != Pose.PINCH) {
                if (!r.pinched) lastPointT = t
                move(dx, dy)
                if (!menuOn) dwell(t, r)
                // Not while the fingers are closing: the press goes where the pointer was before that.
                if (!r.pinched) spots.addLast(Spot(t, px, py))
                while (spots.size > 1 && t - spots.first().t > 900) spots.removeFirst()
            }
        } else if (stable != Pose.PINCH) {
            touching = false; dragging = false; lastTouchEnd = t; lastPointT = t
            // Fresh start for the fingertip, so opening the fingers does not kick the pointer.
            fx.reset(); fy.reset(); ax = fx.filter(hand.x(8), t, sRef); ay = fy.filter(hand.y(8), t, sRef)
            spots.clear()
            dwellT = t; dwellX = px; dwellY = py; dwellDone = true
        } else if (menuOn) {
            // The menu is open: a pinch only chooses. Nothing scrolls underneath.
        } else if (!dragging) {
            // A pinch stays a clean press until the hand has really moved: then it scrolls.
            val mx = bx - pinchAx; val my = by - pinchAy
            if (sqrt(mx * mx + my * my) > DRAG_START * sRef) { dragging = true; pendOn = false }
            else if (pendOn) again(t, r)
        } else if (hx != 0f || hy != 0f) {
            out.scroll(px, py, hx, hy)
        }
    }

    /**
     * Two quick pinches, like a double click, rarely open the fingers far enough in between to
     * count as letting go: the camera sees one long pinch. So while the first pinch is held this
     * watches the gap between thumb and fingertip itself: closed, clearly wider, closed again is
     * the second pinch. Both ways of measuring must agree it widened, and for longer than one
     * picture, so a single wrong reading is not a second pinch.
     */
    private fun again(t: Long, r: Reading) {
        val rise2 = AGAIN_RISE_2D * tune.on2 / Poses.PINCH_ON_2D
        val rise3 = AGAIN_RISE_3D * tune.on3 / Poses.PINCH_ON_3D
        if (!reOpen) {
            if (r.pinch2 < reLo2) reLo2 = r.pinch2
            if (r.pinch3 < reLo3) reLo3 = r.pinch3
            if (r.pinch2 > reLo2 + rise2 && r.pinch3 > reLo3 + rise3) { reOpen = true; reOpenT = t; reHi2 = r.pinch2 }
            return
        }
        if (r.pinch2 > reHi2) reHi2 = r.pinch2
        if (r.pinch2 < tune.on2 && r.pinch3 < tune.on3 && r.pinch2 < reHi2 - 0.6f * rise2) {
            reOpen = false; reLo2 = r.pinch2; reLo3 = r.pinch3
            if (t - reOpenT >= AGAIN_MIN_MS) { pendOn = false; openMenu(t, pendX, pendY) }
        }
    }

    /** One pinch: the circle fills and then it presses, unless the pointer is taken away or the hand goes. */
    private fun pending(t: Long, r: Reading?) {
        if (!pendOn) return
        val room = PINCH_CANCEL * screenW
        val ddx = px - pendX; val ddy = py - pendY
        // Fingers closing for a second pinch drag the fingertip, and the pointer with it: that is not "moving away".
        val closing = touching || r?.pinched == true
        if (t - lastHandT > LOST_MS || (!closing && ddx * ddx + ddy * ddy > room * room)) { pendOn = false; return }
        // Fingers closing again right at the end: that is the second pinch arriving. Give it a moment.
        val coming = (lastTouchEnd > pendT && r?.pinched == true) || (touching && reOpen)
        if (t - pendT >= PINCH_FILL_MS && coming && t - pendT < PINCH_FILL_MS + PINCH_LATE_MS) return
        if (t - pendT >= PINCH_FILL_MS) { pendOn = false; dwellT = t; dwellDone = true; out.click(pendX, pendY); out.say("Click") }
    }

    // ---------------------------------------------------------------- learning this person's pinch

    private fun learn(t: Long, r: Reading?) {
        if (r == null) { dipOn = false; return }
        if (stable == Pose.POINT && !r.pinched) tune.apart(r.pinch2, r.pinch3)
        if (touching) {
            wasTouching = true; dipOn = false
            if (r.pinch2 < min2) min2 = r.pinch2
            if (r.pinch3 < min3) min3 = r.pinch3
            return
        }
        if (wasTouching) {
            wasTouching = false
            if (min3 < 9f) {
                // Fingers that nearly met just before this pinch: the same pinch, tried once already and not understood.
                if (t - missT < MISS_MS + (t - pinchT)) tune.closed(miss2, miss3)
                tune.closed(min2, min3)
            }
            min2 = 9f; min3 = 9f; missT = -100_000L
        }
        // A near miss: from apart, the fingers come nearly together without counting as a pinch, and part again.
        val near = r.pinch3 < tune.on3 * NEAR && r.pinch2 < tune.on2 * NEAR && r.fingers[0] >= Poses.PINCH_INDEX
        if (r.pinched || !following || t - lastTouchEnd < 400) { dipOn = false; return }
        if (near) {
            if (!dipOn) { dipOn = true; dip2 = 9f; dip3 = 9f }
            if (r.pinch2 < dip2) dip2 = r.pinch2
            if (r.pinch3 < dip3) dip3 = r.pinch3
        } else if (dipOn) { dipOn = false; missT = t; miss2 = dip2; miss3 = dip3 }
    }

    // ---------------------------------------------------------------- the ring menu

    private fun openMenu(t: Long, x: Float, y: Float) {
        // Far enough from the edges for the whole ring to show.
        val reach = (MENU_R + MENU_ITEM) * screenH + 8f
        menuX = if (screenW > 2 * reach) x.coerceIn(reach, screenW - reach) else screenW / 2f
        menuY = if (screenH > 2 * reach) y.coerceIn(reach, screenH - reach) else screenH / 2f
        px = menuX; py = menuY
        menuOn = true; menuPick = -1; menuT = t; menuStill = t; menuFired = false
        dwellT = t; dwellX = px; dwellY = py; dwellDone = true
    }

    private fun closeMenu(t: Long) {
        menuOn = false
        dwellT = t; dwellX = px; dwellY = py; dwellDone = true     // closing is not the start of a hold-still press
    }

    /** Which entry the pointer is on: by direction from the middle. -1 in the middle and far outside. */
    private fun menuAt(x: Float, y: Float): Int {
        val dx = x - menuX; val dy = y - menuY
        val d = sqrt(dx * dx + dy * dy) / screenH
        if (d < MENU_HUB || d > MENU_OUT) return -1
        val deg = Math.toDegrees(kotlin.math.atan2(dx.toDouble(), -dy.toDouble()))     // 0 is up, clockwise
        return (((deg + 30.0 + 360.0) % 360.0) / 60.0).toInt().coerceIn(0, 5)
    }

    private fun menu(t: Long, r: Reading?) {
        if (!menuOn) return
        // The hand was lowered, or nothing was chosen for a while: it closes by itself.
        if (t - lastPointerT > MENU_GONE_MS || t - menuT > MENU_IDLE_MS) { closeMenu(t); return }
        // Fingers closing drag the fingertip: what is chosen is what the pointer was on before that.
        if (touching || r?.pinched == true) { menuStill = t; return }
        val pick = menuAt(px, py)
        if (pick != menuPick) { menuPick = pick; menuT = t; menuStill = t; menuFired = false }
        else if (pick >= 0 && dwellOn && !menuFired && t - menuStill >= MENU_HOLD_MS) { menuFired = true; menuFiredT = t; menuDo(t, pick) }
    }

    /** A pinch with the menu open. */
    private fun menuChoose(t: Long) {
        if (menuPick < 0) { closeMenu(t); return }
        // Holding still has just chosen it: the pinch that arrives a moment later is the same wish.
        if (menuFired && t - menuFiredT < 800) return
        menuDo(t, menuPick)
    }

    private fun menuDo(t: Long, pick: Int) {
        menuT = t; menuStill = t
        out.key(MENU[pick]); out.say(MENU_WORDS[pick])
        // Volume is usually wanted a few steps at a time: the menu stays for those.
        if (MENU[pick] !in MENU_STAYS) closeMenu(t)
    }

    private fun showMenu(t: Long) {
        val open = menuOn && mode == Mode.AWAKE
        if (!open) menuOn = false
        val pick = if (open) menuPick else -1
        val fill = if (open && pick >= 0 && dwellOn && !menuFired && t - menuStill > MENU_HOLD_SHOW_MS)
            (((t - menuStill - MENU_HOLD_SHOW_MS).toFloat() / (MENU_HOLD_MS - MENU_HOLD_SHOW_MS)).coerceIn(0f, 1f) * 20).toInt() / 20f else 0f
        if (open != shownMenu || pick != shownPick || fill != shownFill) {
            shownMenu = open; shownPick = pick; shownFill = fill
            out.menu(open, menuX, menuY, pick, fill)
        }
    }

    /** Hold-still press: the pointer kept inside a small circle for long enough presses once. */
    private fun dwell(t: Long, r: Reading) {
        val room = DWELL_ROOM * screenW
        val ddx = px - dwellX; val ddy = py - dwellY
        val moved = ddx * ddx + ddy * ddy > room * room
        if (moved || r.pinched || !dwellOn) { dwellT = t; dwellX = px; dwellY = py; if (moved) dwellDone = false; return }
        if (!dwellDone && t - dwellT >= DWELL_MS) { dwellDone = true; out.click(px, py); out.say("Click") }
    }

    private fun dwellProgress(t: Long): Float =
        if (!dwellOn || dwellDone || touching || !following || t - dwellT < DWELL_SHOW_MS) 0f
        else ((t - dwellT - DWELL_SHOW_MS).toFloat() / (DWELL_MS - DWELL_SHOW_MS)).coerceIn(0f, 1f)

    private fun move(dx: Float, dy: Float) {
        px = (px + dx).coerceIn(0f, screenW - 1f)
        py = (py + dy).coerceIn(0f, screenH - 1f)
    }

    private fun showPointer(t: Long) {
        val visible = mode == Mode.AWAKE && px >= 0f && t - lastPointerT < POINTER_HIDE_MS
        val fill = if (menuOn) 0f else if (pendOn) ((t - pendT).toFloat() / PINCH_FILL_MS).coerceIn(0.05f, 1f) else if (t - lastPointerT < 200) dwellProgress(t) else 0f
        val d = if (visible) (fill * 20).toInt() / 20f else 0f
        if (visible != shownVisible || touching != shownPressed || d != shownDwell || (visible && (px != shownX || py != shownY))) {
            shownVisible = visible; shownPressed = touching; shownX = px; shownY = py; shownDwell = d
            out.pointer(px, py, visible, touching, d)
        }
    }

    // ---------------------------------------------------------------- open hand: swipe left for Back

    private fun swipe(t: Long, hand: Hand?, r: Reading?) {
        val open = hand != null && r != null && r.openish && r.upright
        if (swipeT >= 0) {
            // Waiting a moment: a hand that comes straight back was a wave, not a swipe.
            if (open && (swipeExt - hand!!.cx) * swipeDir >= SWIPE_RETURN * sRef) { swipeT = -1; swipeBlockUntil = t + 600; trail.clear(); return }
            if (open && (hand!!.cx - swipeExt) * swipeDir > 0f) swipeExt = hand.cx
            if (t - swipeT >= SWIPE_CONFIRM_MS) {
                swipeT = -1; swipeBlockUntil = t + SWIPE_AGAIN_MS; trail.clear()
                swipeLastDir = swipeDir; swipeLastT = t
                holdPose = Pose.OTHER; holdBlockUntil = t + SWIPE_AGAIN_MS; menuOn = false
                if (swipeDir < 0) { out.key("back"); out.say("Back") } else { out.key("forward"); out.say("Forward") }
            }
            return
        }
        while (trail.isNotEmpty() && t - trail.first().t > SWIPE_MS) trail.removeFirst()
        // A hand that left the picture and one that then turns up elsewhere did not travel between the two.
        if (hand == null && t - lastHandT > 300) trail.clear()
        if (!open) return
        // Just after a swipe the hand is on its way back: none of that is the start of the next one.
        if (t < swipeBlockUntil) { trail.clear(); return }
        val x = hand!!.cx; val y = hand.cy
        if (swipeOn && !touching) {
            for (p in trail) {
                val dir = if (x < p.x) -1 else 1
                val gone = abs(x - p.x)
                if (gone < SWIPE_DIST * sRef || abs(p.y - y) > 0.6f * gone) continue
                // The hand going back to where it was after a swipe is not a swipe the other way.
                if (dir == -swipeLastDir && t - swipeLastT < SWIPE_BACK_MS) continue
                swipeT = t; swipeDir = dir; swipeExt = x; break
            }
        }
        trail.addLast(Dot(t, x, y))
    }

    // ---------------------------------------------------------------- holds: open hand pauses, fist locks

    /** Returns which hold is in progress (for the badge), and fires it when its time is up. */
    private fun holds(t: Long, hand: Hand?): Pose {
        val pose = when {
            hand == null -> Pose.OTHER
            stable == Pose.FIST && fistOn -> Pose.FIST
            stable == Pose.OPEN && palmOn && mode == Mode.AWAKE && swipeT < 0 -> Pose.OPEN
            else -> Pose.OTHER
        }
        if (pose == Pose.OTHER) {
            // The shape read wrongly for a moment in the middle of a hold: the hold carries on.
            if (hand != null && holdPose != Pose.OTHER && !mustRelease && t - holdSeenT <= HOLD_FLICKER_MS) return holdPose
            // A blink of the camera does not restart a hold; really letting go does.
            if (hand != null || t - lastHandT > LOST_MS) { holdPose = Pose.OTHER; mustRelease = false }
            return if (mustRelease) Pose.OTHER else holdPose
        }
        hand!!
        if (mustRelease || t < holdBlockUntil) { holdPose = Pose.OTHER; return Pose.OTHER }
        val room = (if (pose == Pose.FIST) 0.6f else 0.3f) * sRef
        if (pose != holdPose) { holdPose = pose; holdStart = t; holdX = hand.cx; holdY = hand.cy }
        else if (abs(hand.cx - holdX) > room || abs(hand.cy - holdY) > room) { holdStart = t; holdX = hand.cx; holdY = hand.cy }
        holdSeenT = t
        val need = if (pose == Pose.FIST) FIST_MS else PALM_MS
        if (t - holdStart >= need) {
            mustRelease = true; holdBlockUntil = t + HOLD_AGAIN_MS
            if (pose == Pose.FIST) toggleLock(t) else { trail.clear(); menuOn = false; out.key("play_pause"); out.say("Play / Pause") }
            return Pose.OTHER
        }
        return pose
    }

    private fun toggleLock(t: Long) {
        touching = false; dragging = false; pendOn = false; menuOn = false
        if (mode == Mode.LOCKED) wake(t, "Unlocked")
        else { mode = Mode.LOCKED; following = false; trail.clear(); swipeT = -1; resetWave(); out.say("Locked") }
    }

    // ---------------------------------------------------------------- the badge

    private fun report(hand: Hand?, r: Reading?, held: Pose) {
        var progress = 0f
        val hint = when {
            held == Pose.FIST -> if (mode == Mode.LOCKED) Hint.HOLD_UNLOCK else Hint.HOLD_LOCK
            held == Pose.OPEN -> Hint.HOLD_PAUSE
            mode == Mode.LOCKED && hand != null && r != null && r.upright -> Hint.LOCKED_HAND
            mode == Mode.ASLEEP && r != null && r.openish && r.upright -> Hint.WAVE
            else -> Hint.NONE
        }
        if (held != Pose.OTHER) {
            val need = if (held == Pose.FIST) FIST_MS else PALM_MS
            // The bar starts a little late so a hand only passing through shows nothing.
            val late = if (held == Pose.FIST) HOLD_SHOW_MS else PALM_SHOW_MS
            progress = ((lastHandT - holdStart - late).toFloat() / (need - late)).coerceIn(0f, 1f)
            progress = (progress * 20).toInt() / 20f
        }
        val h = if (held != Pose.OTHER && progress <= 0f) (if (mode == Mode.LOCKED && hand != null) Hint.LOCKED_HAND else Hint.NONE) else hint
        if (mode != shownMode || h != shownHint || progress != shownProgress) {
            shownMode = mode; shownHint = h; shownProgress = progress
            out.state(mode, h, progress)
        }
    }

    companion object {
        const val STABLE_FRAMES = 2       // a shape counts once seen this many frames running
        const val NEW_HAND_MS = 500L      // no hand for this long: the next one is a new hand
        const val LOST_MS = 400L          // no hand for this long ends a press and forgets the shape
        const val SLEEP_MS = 10_000L      // awake with no hand up for this long: asleep
        const val LOCK_MS = 20_000L       // or, when it locks instead: locked
        const val AFTER_WAKE_MS = 1500L   // just woken: the tail of the wave is not a swipe or a hold
        const val POINTER_HIDE_MS = 4000L
        const val ARM_MS = 700L           // a pinch presses only this soon after pointing
        const val DRAG_START = 0.25f      // palm lengths the hand must move for a pinch to become a scroll
        const val PINCH_REWIND_MS = 280L  // a pinch presses where the pointer was this long before
        const val PINCH_MS = 90L          // a pinch counts once seen for this long: one wrong reading must not press
        const val PINCH_FROM = 0.55f      // thumb and fingertip must have been this far apart (palm lengths)...
        const val APART_MS = 2500L        // ...this recently
        const val REST_SPEED = 0.25f      // palm lengths a second: slower than this...
        const val REST_AFTER_MS = 180L    // ...for this long, and the pointer rests
        const val PINCH_FILL_MS = 600L    // one pinch presses after this long; a second pinch inside it opens the menu instead
        const val PINCH_LATE_MS = 250L    // a second pinch already closing when that time is up still counts
        const val AGAIN_RISE_2D = 0.13f   // a held pinch that widens this much (palm lengths) and closes again is a second pinch...
        const val AGAIN_RISE_3D = 0.10f   // ...when the hand model agrees it widened
        const val AGAIN_MIN_MS = 80L      // and it stayed wider for this long: more than one picture
        /** The ring menu's entries, clockwise from the top: the remote keys they send. */
        val MENU = arrayOf("home", "volume_up", "play_pause", "mute", "back", "volume_down")
        val MENU_WORDS = arrayOf("Home", "Volume up", "Play / Pause", "Mute", "Back", "Volume down")
        private val MENU_STAYS = setOf("volume_up", "volume_down", "mute")
        // Sizes as parts of the screen's height.
        const val MENU_R = 0.236f         // from the middle to the middle of an entry
        const val MENU_ITEM = 0.08f       // an entry's radius
        const val MENU_HUB = 0.085f       // closer to the middle than this is "none": a pinch there closes
        const val MENU_OUT = 0.40f        // and so is further out than this
        const val MENU_IDLE_MS = 6000L    // nothing chosen or moved to for this long: it closes
        const val MENU_GONE_MS = 1200L    // the hand lowered for this long: it closes
        const val MENU_HOLD_MS = 1200L    // holding still on an entry this long chooses it (when hold-still presses are on)
        const val MENU_HOLD_SHOW_MS = 400L
        const val PINCH_CANCEL = 0.06f    // of the screen's width: moving the pointer this far calls the press off
        const val DWELL_MS = 1500L        // holding the pointer still this long presses
        const val DWELL_SHOW_MS = 500L
        const val DWELL_ROOM = 0.012f     // "still" is within this much of the screen's width
        const val BOOST_FROM = 1.2f       // palm lengths a second where a sweep starts to go further...
        const val BOOST_FULL = 4.5f       // ...and where it goes twice as far
        const val LOOSE_INDEX = 0.6f     // how straight the index finger must stay to keep the pointer following
        const val WAVE_STROKE = 0.6f      // palm lengths per stroke of a wave
        const val WAVE_MS = 2500L
        const val WAVE_GAP_MS = 700L
        const val SWIPE_DIST = 1.8f       // palm lengths to the side
        const val SWIPE_MS = 550L         // within this long
        const val SWIPE_CONFIRM_MS = 250L
        const val SWIPE_RETURN = 1.0f     // coming back this far cancels it
        const val SWIPE_AGAIN_MS = 900L
        const val SWIPE_BACK_MS = 1500L   // after a swipe, one the other way counts only after this long
        const val NEAR = 1.45f            // fingertips within this many times the pinch line "nearly met"
        const val MISS_MS = 1500L         // a near miss this soon before a pinch was that pinch, missed
        const val PALM_MS = 2000L         // an open hand must stay still this long: shorter and the start of a swipe pauses
        const val FIST_MS = 1000L
        const val HOLD_SHOW_MS = 250L
        const val PALM_SHOW_MS = 600L     // an open hand is often just passing: say nothing for longer
        const val HOLD_AGAIN_MS = 1500L
        const val HOLD_FLICKER_MS = 350L  // a held shape may read wrongly for this long without starting over
    }
}
