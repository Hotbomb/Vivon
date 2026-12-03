package app.couchphone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * The picture on the TV and the phone's own screen while DeX is on.
 *
 *  - The phone's own screen stays a normal phone screen while the TV shows Couch Phone, under
 *    Couch Phone's own lock screen (PhoneLock: black, dimmest, slide to use the phone). The lock
 *    button brings that lock screen back: Android puts the whole phone to sleep on that press, TV
 *    included, so the phone is woken at once and the lock screen put on top. "Phone screen: Off" in the remote starts
 *    with the panel dark each time the TV is plugged in. Unplugging the TV turns the panel back on.
 *  - Resolution and text size: `wm size` and `wm density` on the TV's display (root). This is the
 *    size DeX draws at; the signal to the TV stays what the phone and TV agreed on (Android 12 has no
 *    way to change that). Saved, and put back each time DeX starts.
 */
object TvScreen {
    private const val TAG = "couchphone.screen"
    private lateinit var ctx: Context
    private val main = Handler(Looper.getMainLooper())
    private val dm by lazy { ctx.getSystemService(DisplayManager::class.java) }

    fun init(c: Context) { ctx = c.applicationContext }

    // ---------------------------------------------------------------- the phone's own screen

    // A new name on purpose: the old setting ("phone_screen_off") was on unless switched off, and
    // left the phone's screen black with no way to light it.
    /** Start with the phone's panel dark each time the TV is plugged in. */
    val phoneOffWanted get() = Store.bool("phone_dark_on_tv", false)
    /** The lock button darkens only the phone; the TV keeps going. */
    val lockPhoneOnly get() = Store.bool("lock_phone_only", true)
    /** What the phone's panel should be right now (the lock button flips it). */
    @Volatile private var dark = false
    /** What the panel was last told. */
    @Volatile private var panelOff = false
    @Volatile private var lastLock = 0L
    val phoneDark get() = dark

    /** Powers the phone's panel off while DeX is on the TV (if it should be dark), or back on. */
    fun applyPhone() {
        val off = dark && Dex.tvDisplay() != null && Root.available != false
        if (!off && !panelOff) return
        runCatching { RootInput.phonePanel(off); panelOff = off }.onFailure { Log.w(TAG, "phone panel", it) }
    }

    /** Lights the phone's own screen (from the tools page, when it is dark and you need it). */
    fun lightPhone() { dark = false; panelOff = true; applyPhone() }

    /**
     * The phone went to sleep while DeX is on the TV. If that was the lock button, wake it at once
     * so the TV keeps going, and flip the phone's own panel: dark if it was lit, lit if it was dark.
     * The screen timeout and anything else put the phone to sleep as before.
     */
    private fun wentToSleep() {
        if (!lockPhoneOnly || Dex.tvDisplay() == null || Root.available != true) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastLock < 1500) return
        val why = Root.shOrNull("dumpsys power | grep -m1 -E 'mLast(Global)?SleepReason'", 4000)?.lowercase().orEmpty()
        if (why.isNotBlank() && !why.contains("power")) { Log.i(TAG, "asleep, not by the lock button: ${why.trim()}"); return }
        lastLock = now
        // The panel stays powered: Couch Phone's own lock screen (black, dimmest, slide to get the phone back) goes on top.
        dark = false
        Log.i(TAG, "lock button: phone lock screen shown, TV kept on")
        Root.shOrNull("input keyevent KEYCODE_WAKEUP")
        PhoneLock.show()
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { Thread { runCatching { wentToSleep() } }.start() }
    }

    private val keepOff = object : Runnable {
        override fun run() {
            if (Dex.tvDisplay() == null) return
            Thread { applyPhone() }.start()
            main.postDelayed(this, 20_000)
        }
    }

    private val screenOn = object : BroadcastReceiver() {
        // Android turns the panel back on when the phone wakes: off again if it should be dark.
        override fun onReceive(c: Context, i: Intent) { main.postDelayed({ Thread { panelOff = false; applyPhone() }.start() }, 400) }
    }

    // ---------------------------------------------------------------- DeX starting and stopping

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {
            // DeX takes a few seconds to set up its desktop.
            main.postDelayed({ if (Dex.tvDisplay() == id) { tvCame(); Thread { runCatching { restorePicture(id) }; dark = phoneOffWanted; applyPhone() }.start() } }, 5000)
            main.removeCallbacks(keepOff); main.postDelayed(keepOff, 8000)
        }
        override fun onDisplayRemoved(id: Int) {
            main.removeCallbacks(keepOff)
            if (Dex.tvDisplay() == null) { tvOff = false; removeBlackout(); main.removeCallbacks(sleeper); sleepEnds = 0L }
            if (Dex.tvDisplay() == null) Thread { dark = false; applyPhone() }.start()   // the TV is gone: phone screen back on
            // (the answer to "is there a TV" is remembered for a second: ask again after that)
            main.postDelayed({ if (Dex.tvDisplay() == null) tvWent() }, 1300)
        }
        override fun onDisplayChanged(id: Int) {}
    }

    /** The TV was plugged in: the hand remote's camera may start, and the phone gets its lock screen. */
    private fun tvCame() {
        app.couchphone.gesture.Gestures.apply()
        if (PhoneLock.onTv) PhoneLock.show()
    }

    /** The TV was unplugged: nothing of Couch Phone's keeps running that is only for the TV, the camera first of all. */
    private fun tvWent() {
        PhoneLock.hide()
        app.couchphone.gesture.Gestures.apply()
    }

    fun watch() {
        dm.registerDisplayListener(listener, main)
        ctx.registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        ctx.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        Dex.tvDisplay()?.let { id -> main.postDelayed({ tvCame(); Thread { runCatching { restorePicture(id) }; dark = phoneOffWanted; applyPhone() }.start() }, 4000); main.postDelayed(keepOff, 8000) }
    }

    // ---------------------------------------------------------------- the TV "off" (the remote's power button)

    /**
     * The phone cannot switch a TV off (no HDMI-CEC), so "off" stops the picture instead: the TV's
     * display is powered off (the signal stops, most TVs show "no signal" and go to standby by
     * themselves after a while, and the phone saves the battery), with a black screen on top in
     * case the signal keeps going. On again from the remote's power or wake button.
     */
    @Volatile var tvOff = false
        private set
    private var blackout: android.view.View? = null
    private var blackoutWm: android.view.WindowManager? = null

    fun setTvOff(off: Boolean) {
        val d = Dex.tvDisplay()
        if (off && d == null) throw ApiError(409, "DeX is not on the TV right now.")
        sleepEnds = 0L; main.removeCallbacks(sleeper)
        if (off) {
            tvOff = true
            runCatching { Cursor.handle(JSONObject().put("show", false)) }
            showBlackout(d!!)
            runCatching { RootInput.tvSignal(true) }.onFailure { Log.w(TAG, "tv signal off", it) }
        } else {
            tvOff = false
            runCatching { RootInput.tvSignal(false) }.onFailure { Log.w(TAG, "tv signal on", it) }
            main.post { removeBlackout() }
        }
        Now.push()
    }

    private fun showBlackout(d: Int) {
        val disp = dm.getDisplay(d) ?: return
        main.post {
            if (blackout != null) return@post
            runCatching {
                val dc = ctx.createDisplayContext(disp)
                val wc = if (android.os.Build.VERSION.SDK_INT >= 30) dc.createWindowContext(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) else dc
                val wm = wc.getSystemService(android.view.WindowManager::class.java)
                val v = android.view.View(wc).apply { setBackgroundColor(android.graphics.Color.BLACK); keepScreenOn = false }
                val lp = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.graphics.PixelFormat.OPAQUE)
                lp.title = "Couch Phone TV off"
                wm.addView(v, lp)
                blackout = v; blackoutWm = wm
            }.onFailure { Log.w(TAG, "blackout", it) }
        }
    }

    private fun removeBlackout() {
        blackout?.let { v -> runCatching { blackoutWm?.removeViewImmediate(v) } }
        blackout = null; blackoutWm = null
    }

    // The sleep timer: the TV goes "off" (as above) when it runs out.
    @Volatile var sleepEnds = 0L
        private set
    private val sleeper = Runnable { sleepEnds = 0L; Thread { runCatching { setTvOff(true) } }.start() }

    fun setSleep(minutes: Int) {
        main.removeCallbacks(sleeper)
        if (minutes <= 0) { sleepEnds = 0L; Now.push(); return }
        if (Dex.tvDisplay() == null) throw ApiError(409, "DeX is not on the TV right now.")
        sleepEnds = System.currentTimeMillis() + minutes.coerceAtMost(600) * 60_000L
        main.postDelayed(sleeper, minutes.coerceAtMost(600) * 60_000L)
        Now.push()
    }

    // ---------------------------------------------------------------- resolution and text size

    private fun wm(what: String, d: Int): Pair<String?, String?> {
        val out = Root.sh("wm $what -d $d 2>&1", 8000)
        fun pick(label: String) = Regex("$label (?:size|density): *(\\S+)").find(out)?.groupValues?.get(1)
        return pick("Physical") to pick("Override")
    }

    /** What the TV shows now, and the choices. */
    fun describe(): JSONObject {
        val o = JSONObject().put("phone_screen_off", phoneOffWanted).put("lock_phone_only", lockPhoneOnly).put("phone_dark", dark).put("phone_lock_on_tv", PhoneLock.onTv).put("phone_locked", PhoneLock.shown)
            .put("browser_dpad", Store.str("browser_dpad", "pointer"))
        val d = Dex.tvDisplay() ?: return o.put("tv", false)
        o.put("tv", true)
        dm.getDisplay(d)?.let { disp ->
            val m = disp.mode
            o.put("signal", JSONObject().put("w", m.physicalWidth).put("h", m.physicalHeight).put("fps", Math.round(m.refreshRate)))
            val modes = JSONArray()
            disp.supportedModes.map { Triple(it.physicalWidth, it.physicalHeight, Math.round(it.refreshRate)) }.distinct()
                .sortedByDescending { it.first * it.second }.forEach { (w, h, f) -> modes.put(JSONObject().put("w", w).put("h", h).put("fps", f)) }
            o.put("modes", modes)
        }
        if (Root.available == false) return o.put("root", false)
        runCatching {
            val (pSize, oSize) = wm("size", d)
            val (pDen, oDen) = wm("density", d)
            o.put("size", oSize ?: pSize).put("native_size", pSize).put("density", (oDen ?: pDen)?.toIntOrNull()).put("native_density", pDen?.toIntOrNull())
            val native = pSize?.split('x')?.mapNotNull { it.toIntOrNull() }
            // Sizes up to 2560 wide (the most DeX draws on a phone), never larger than twice the signal.
            val sizes = listOf("1280x720", "1600x900", "1920x1080", "2560x1440").filter { s ->
                val w = s.substringBefore('x').toInt(); native == null || native.size < 2 || w <= native[0] * 2
            }
            o.put("sizes", JSONArray(sizes))
        }.onFailure { o.put("error", it.message) }
        return o
    }

    private val SIZE = Regex("(\\d{3,4})x(\\d{3,4})")

    /** {"size": "1920x1080" | "reset", "density": 160 | "reset", "phone_screen_off": true} */
    fun set(b: JSONObject) {
        if (b.has("phone_lock_on_tv")) Store.putBool("phone_lock_on_tv", b.optBoolean("phone_lock_on_tv"))
        if (b.has("phone_locked")) { if (b.optBoolean("phone_locked") && Dex.tvDisplay() != null) PhoneLock.show() else PhoneLock.hide() }
        if (b.has("lock_phone_only")) Store.putBool("lock_phone_only", b.optBoolean("lock_phone_only"))
        if (b.has("phone_screen_off")) {
            Store.putBool("phone_dark_on_tv", b.optBoolean("phone_screen_off"))
            dark = b.optBoolean("phone_screen_off")
            if (!dark) panelOff = true   // so applyPhone turns it on
            Thread { applyPhone() }.start()
        }
        // The remote's arrows in browsers: "pointer" (they glide the pointer, OK clicks), "links"
        // (Chrome's own spatial navigation, see ChromeNav.kt) or "keys" (plain arrow keys: scrolling).
        if (b.has("browser_dpad")) {
            val m = b.optString("browser_dpad")
            if (m !in setOf("pointer", "links", "keys")) throw ApiError(400, "browser_dpad must be pointer, links or keys")
            val was = Store.str("browser_dpad", "pointer")
            if (m == "links" || was == "links") runCatching { ChromeNav.set(m == "links") }.onFailure { if (m == "links") throw it }
            Store.putStr("browser_dpad", m)
        }
        if (!b.has("size") && !b.has("density")) return
        val d = Dex.tvDisplay() ?: throw ApiError(409, "DeX is not on the TV right now.")
        if (b.has("size")) {
            val s = b.optString("size")
            if (s == "reset") { Root.sh("wm size reset -d $d"); Store.putStr("tv_size", "") }
            else {
                val m = SIZE.matchEntire(s) ?: throw ApiError(400, "size must look like 1920x1080")
                if (m.groupValues[1].toInt() !in 640..3840 || m.groupValues[2].toInt() !in 360..2160) throw ApiError(400, "that size is out of range")
                Root.sh("wm size $s -d $d"); Store.putStr("tv_size", s)
            }
        }
        if (b.has("density")) {
            val v = b.opt("density")
            if (v == "reset") { Root.sh("wm density reset -d $d"); Store.putStr("tv_density", "") }
            else {
                val n = b.optInt("density"); if (n !in 80..480) throw ApiError(400, "density must be 80 to 480")
                Root.sh("wm density $n -d $d"); Store.putStr("tv_density", n.toString())
            }
        }
    }

    /** DeX starts with its own sizes each time: put the saved ones back. */
    private fun restorePicture(d: Int) {
        if (Root.available == false) return
        Store.str("tv_size")?.takeIf { SIZE.matches(it) }?.let { Root.shOrNull("wm size $it -d $d") }
        Store.str("tv_density")?.toIntOrNull()?.let { Root.shOrNull("wm density $it -d $d") }
    }
}
