package app.couchphone.gesture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import app.couchphone.BrowserActivity
import app.couchphone.Cursor
import app.couchphone.Dex
import app.couchphone.Root
import app.couchphone.RootInput
import app.couchphone.Store
import app.couchphone.Tv
import app.couchphone.TypingWatch
import org.json.JSONObject

/**
 * Hand gestures: the phone's camera watches for a hand and works the TV (see [GestureEngine] for
 * the gestures). This ties the parts together: the camera, the engine, the pointer and badge on
 * the TV, and the root helper that presses for real. Off until turned on in the Couch Phone screen.
 * The pictures never leave the phone and are not kept.
 */
object Gestures : GestureOut {
    private const val TAG = "couchphone.gestures"
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    val engine = GestureEngine(this)
    private var camera: HandCamera? = null
    private var overlay: Overlay? = null

    @Volatile private var displayId = Display.DEFAULT_DISPLAY
    @Volatile private var displayChecked = 0L
    @Volatile private var inputError: String? = null
    @Volatile private var pointing = false
    @Volatile private var menuOpen = false
    private var hoverX = -1; private var hoverY = -1
    @Volatile private var mode = Mode.ASLEEP
    @Volatile private var hint = Hint.NONE
    @Volatile private var progress = 0f
    @Volatile private var said: String? = null
    @Volatile private var saidAt = 0L

    val on get() = Store.bool("gest_on", false)
    val allowed get() = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun init(c: Context) {
        app = c.applicationContext
        overlay = Overlay(app)
        camera = HandCamera(app, engine)
        engine.tune.load(Store.str("gest_learnt"))
    }

    /** Starts or stops the camera to match the settings. Safe to call as often as you like. */
    fun apply() {
        engine.speed = Store.int("gest_speed", 100).coerceIn(30, 300) / 100f
        engine.swipeOn = Store.bool("gest_swipe", true)
        engine.palmOn = Store.bool("gest_palm", true)
        engine.fistOn = Store.bool("gest_fist", true)
        engine.lockWhenIdle = true
        engine.dwellOn = Store.bool("gest_dwell", true)
        refreshDisplay()
        val cam = camera ?: return
        // Only with a TV plugged in: with none there is nothing to point at, and the camera must not run on.
        val wanted = on && Dex.tvDisplay() != null
        if (wanted || cam.onPreview != null) cam.start() else cam.stop()
        if (!wanted) overlay?.remove()
    }

    fun setOn(v: Boolean) {
        Store.putBool("gest_on", v)
        apply()
        if (v) Thread { rootAllow() }.start()
    }

    /** Which camera, or the picture's turn, changed. */
    fun restartCamera() { camera?.restart() }

    /** The hand model on the graphics chip (faster where it works) or the processor. Choosing clears an earlier failure. */
    fun setGpu(v: Boolean) {
        Store.putBoolNow("gest_gpu", v); Store.putBoolNow("gest_gpu_bad", false); Store.putBoolNow("gest_gpu_trying", false)
        camera?.reload()
    }

    /** The camera check screen: [listener] gets small pictures with the hand drawn on. Null when it closes. */
    fun check(listener: ((Preview) -> Unit)?) { camera?.onPreview = listener; apply() }

    /**
     * With root: allow the camera without a question on the phone's screen, and start the service
     * again from root. A service started by root may use the camera while another app is in front;
     * one started at boot may not.
     */
    fun rootAllow() {
        if (Root.available != true) return
        val p = app.packageName
        Root.shOrNull("pm grant $p android.permission.CAMERA; appops set $p SYSTEM_ALERT_WINDOW allow; " +
            "am start-foreground-service -n $p/app.couchphone.BridgeService 2>&1")?.let {
            if (it.contains("Error") || it.contains("Exception")) Log.w(TAG, "root allow: ${it.trim().take(200)}")
        }
    }

    private fun refreshDisplay() {
        displayChecked = SystemClock.uptimeMillis()
        runCatching {
            val id = Dex.target()
            val d = app.getSystemService(DisplayManager::class.java).getDisplay(id) ?: return
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(m)
            displayId = id; engine.screenW = m.widthPixels; engine.screenH = m.heightPixels
        }
    }

    fun status(): Map<String, Any?> = mapOf(
        "on" to on, "allowed" to allowed, "camera" to (camera?.state ?: "off"), "fps" to (camera?.fps ?: 0),
        "picture" to camera?.size?.let { "${it.width}x${it.height}" }, "model" to (camera?.model ?: ""),
        "dwell" to Store.bool("gest_dwell", true), "aim" to Store.bool("gest_aim", true),
        "aim_ready" to TypingWatch.running, "aim_targets" to Aim.count,
        "gpu" to Store.bool("gest_gpu", true), "gpu_failed" to Store.bool("gest_gpu_bad", false),
        "mode" to engine.mode.name.lowercase(), "shape" to engine.stable.name.lowercase(),
        "speed" to Store.int("gest_speed", 100), "swipe" to Store.bool("gest_swipe", true), "palm" to Store.bool("gest_palm", true),
        "fist" to Store.bool("gest_fist", true), "back_camera" to Store.bool("gest_back_camera", true), "turn" to Store.int("gest_rot", 0),
        "display" to displayId, "screen" to "${engine.screenW}x${engine.screenH}",
        "learnt" to engine.tune.summary(),
        "error" to (overlay?.error ?: inputError))

    /** One line for the Couch Phone screen. */
    fun summary(): String {
        if (!on) return "Hand gestures: off."
        val cam = camera?.state ?: "off"
        if (Dex.tvDisplay() == null) return "Hand gestures: on. The camera is off until a TV is plugged in."
        if (cam != "on") return "Hand gestures: on. Camera: $cam"
        val looks = " The camera sees ${camera?.fps ?: 0} pictures a second (hand model: ${camera?.model})."
        val what = when (engine.mode) { Mode.AWAKE -> "awake"; Mode.LOCKED -> "locked (hold a fist for a second to unlock)"; Mode.ASLEEP -> "asleep (wave to wake)" }
        return "Hand gestures: on, $what.$looks" + ((overlay?.error ?: inputError)?.let { "\n$it" } ?: "")
    }

    // ---------------------------------------------------------------- what the engine asks for (camera thread)

    /** Where the pointer is shown and presses: on the button it is at, with aim assist, else where the finger points. */
    private fun aimed(x: Float, y: Float): FloatArray? =
        if (Store.bool("gest_aim", true)) Aim.snap(x, y, engine.screenW, engine.screenH) else null

    override fun pointer(x0: Float, y0: Float, visible: Boolean, pressed: Boolean, dwell: Float) {
        if (!on) return
        val x = x0; val y = y0
        // Aim assist only moves the press (see click), never the pointer: a pointer that jumps from
        // button to button by itself is hard to steer.
        if (visible && Store.bool("gest_aim", true)) Aim.refresh(displayId)
        if (visible && SystemClock.uptimeMillis() - displayChecked > 2000) refreshDisplay()
        // One pointer on the TV at a time: the remote's own pointer (Cursor.kt) steps aside.
        if (visible && !pointing) runCatching { Cursor.handle(JSONObject().put("show", false)) }
        pointing = visible
        overlay?.pointer(displayId, x, y, visible, pressed, dwell)
        // The app under the pointer hears a mouse moving, so tiles and buttons light up as it passes.
        // (Not with the menu open: what is underneath must not react to the pointer crossing it.)
        if (visible && !pressed && !menuOpen && (x.toInt() != hoverX || y.toInt() != hoverY)) {
            hoverX = x.toInt(); hoverY = y.toInt()
            try { RootInput.mouseMove(displayId, x, y); inputError = null } catch (e: Exception) { inputError = e.message }
        }
    }

    /** A left mouse click, the same kind the phone remote's pointer makes. */
    override fun click(x0: Float, y0: Float) {
        if (!on) return
        val d = displayId
        val a = aimed(x0, y0)
        val x = a?.get(0) ?: x0; val y = a?.get(1) ?: y0
        try {
            RootInput.mouseMove(d, x, y)
            RootInput.mouseButton(d, x, y, 1, true)
            main.postDelayed({ runCatching { RootInput.mouseButton(d, x, y, 1, false) } }, 40)
            inputError = null
        } catch (e: Exception) { inputError = e.message; Log.w(TAG, "click: ${e.message}") }
    }

    /** Pinch and drag turns the mouse wheel, the way a finger drags a page: hand down, page down. */
    override fun scroll(x: Float, y: Float, dx: Float, dy: Float) {
        if (!on) return
        try { RootInput.mouseWheel(displayId, x, y, dy / WHEEL_PX, -dx / WHEEL_PX); inputError = null }
        catch (e: Exception) { inputError = e.message; Log.w(TAG, "scroll: ${e.message}") }
    }

    override fun menu(open: Boolean, x: Float, y: Float, pick: Int, fill: Float) {
        menuOpen = open && on
        overlay?.menu(displayId, open && on, x, y, pick, fill)
    }

    override fun key(name: String) {
        if (!on) return
        try {
            if (name == "forward") forward() else Tv.key(name)
            inputError = null
        }
        catch (e: Exception) { inputError = e.message; Log.w(TAG, "key $name: ${e.message}") }
    }

    /** Forward, the opposite of Back (a mouse's second side button): the Couch browser goes forward itself, other apps get the Forward key. */
    private fun forward() {
        val b = BrowserActivity.inFront()
        if (b != null) main.post { b.forward() } else RootInput.key(android.view.KeyEvent.KEYCODE_FORWARD, Dex.target(), false)
    }

    /** What the engine has learnt about the hand is kept, so it is not learnt again after a restart. */
    private fun keepLearnt() { if (engine.tune.dirty) Store.putStr("gest_learnt", engine.tune.text()) }

    fun forgetLearnt() { engine.tune.reset(); keepLearnt() }

    override fun say(text: String) {
        keepLearnt()
        said = text; saidAt = SystemClock.uptimeMillis()
        show()
        main.postDelayed(showAgain, SAY_MS + 50)
    }

    override fun state(mode: Mode, hint: Hint, progress: Float) {
        if (mode != this.mode) keepLearnt()
        if (mode == Mode.LOCKED && this.mode != Mode.LOCKED) { lockedAt = SystemClock.uptimeMillis(); main.postDelayed(showAgain, LOCK_NOTE_MS + 50) }
        if (mode == Mode.AWAKE && this.mode != Mode.AWAKE) { main.removeCallbacks(hurry); main.post(hurry) }
        this.mode = mode; this.hint = hint; this.progress = progress
        show()
    }

    private val showAgain = Runnable { show() }

    /**
     * While the hand remote is in use, Couch Phone is treated like the app in front (root): Android
     * otherwise keeps a background app on the slow processor cores, which is what makes the pointer
     * late. Android puts it back by itself now and then, so this is done again every half minute.
     */
    private val hurry = object : Runnable {
        override fun run() {
            if (!on || mode != Mode.AWAKE || Root.available != true) return
            val pid = android.os.Process.myPid()
            Thread { Root.shOrNull("for f in /dev/cpuset/top-app/cgroup.procs /dev/stune/top-app/cgroup.procs /dev/cpuctl/top-app/cgroup.procs; do [ -e \$f ] && echo $pid > \$f; done 2>/dev/null") }.start()
            main.postDelayed(this, 30_000)
        }
    }

    /** The badge: a hold in progress first, then the word just said, then the mode. Nothing while asleep with no hand up. */
    private fun show() {
        val o = overlay ?: return
        if (!on) { o.badge(displayId, null, 0, 0f); return }
        val word = said?.takeIf { SystemClock.uptimeMillis() - saidAt < SAY_MS }
        when {
            hint == Hint.HOLD_PAUSE -> o.badge(displayId, "Hold to play or pause", Overlay.AMBER, progress)
            hint == Hint.HOLD_LOCK -> o.badge(displayId, "Hold to lock", Overlay.RED, progress)
            hint == Hint.HOLD_UNLOCK -> o.badge(displayId, "Hold to unlock", Overlay.GREEN, progress)
            // Just locked, or a hand is up while locked: say how to unlock. Otherwise nothing is drawn on the TV.
            mode == Mode.LOCKED && (hint == Hint.LOCKED_HAND || SystemClock.uptimeMillis() - lockedAt < LOCK_NOTE_MS) ->
                o.badge(displayId, "Hand remote locked. Hold a fist to unlock", Overlay.RED, 0f)
            word != null -> o.badge(displayId, word, Overlay.AMBER, 0f)
            // The number is how many times a second the camera sees the hand: the pointer cannot be smoother than that.
            mode == Mode.AWAKE -> o.badge(displayId, "Hand remote on  ${camera?.fps ?: 0}/s", Overlay.GREEN, 0f)
            mode == Mode.ASLEEP && hint == Hint.WAVE -> o.badge(displayId, "Wave to wake", Overlay.GREY, 0f)
            else -> o.badge(displayId, null, 0, 0f)
        }
    }

    private const val SAY_MS = 1400L
    private const val LOCK_NOTE_MS = 5000L
    @Volatile private var lockedAt = 0L
    /** Pointer pixels of drag per click of the wheel. */
    private const val WHEEL_PX = 45f
}
