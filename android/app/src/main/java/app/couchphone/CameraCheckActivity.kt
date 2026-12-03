package app.couchphone

import android.Manifest
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.couchphone.gesture.Gestures
import app.couchphone.gesture.Preview
import java.util.Locale

/**
 * Camera check: what the camera sees, as a mirror, with the hand it found drawn on. For setting the
 * phone up (is the couch in the picture, is it the right way up, is your hand big enough) and for
 * seeing which shape the app reads from your hand.
 */
class CameraCheckActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var picture: ImageView
    private lateinit var info: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(GROUND); setPadding(px(16), px(16), px(16), px(16)) }
        col.addView(TextView(this).apply {
            text = "Camera check"; textSize = 24f; setTextColor(CREAM); typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        picture = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        col.addView(picture, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = px(8) })
        info = TextView(this).apply { textSize = 15f; setTextColor(CREAM); setPadding(0, px(8), 0, 0); text = "Starting the camera…" }
        col.addView(info)
        col.addView(TextView(this).apply {
            textSize = 13f; setTextColor(CREAM_2); setPadding(0, px(4), 0, 0)
            text = "It should look like a mirror, the right way up, with the couch in the middle. Hold your hand up: " +
                "amber lines should follow your fingers."
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(t: String, on: (Button) -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; textSize = 14f; setTextColor(CREAM)
            background = GradientDrawable().apply { setColor(FLAP); cornerRadius = px(6).toFloat() }
            setOnFocusChangeListener { v, has -> (v.background as GradientDrawable).setStroke(if (has) px(3) else 0, AMBER) }
            setOnClickListener { on(this) }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = px(10); marginEnd = px(8) }
        }
        row.addView(button("Turn the picture") {
            Store.putInt("gest_rot", (Store.int("gest_rot", 0) + 90) % 360)
        })
        row.addView(button(cameraLabel()) {
            Store.putBool("gest_back_camera", !Store.bool("gest_back_camera", false))
            it.text = cameraLabel()
            Gestures.restartCamera()
        })
        row.addView(button("Done") { finish() })
        col.addView(row)
        setContentView(col)
    }

    private fun cameraLabel() = if (Store.bool("gest_back_camera", false)) "Camera: back" else "Camera: front"

    override fun onResume() {
        super.onResume()
        App.startService(this)   // started from an open screen, the service may use the camera in the background
        if (!Gestures.allowed) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        Gestures.check { p -> main.post { show(p) } }
        main.postDelayed(waiting, 2500)
    }

    override fun onPause() { super.onPause(); main.removeCallbacks(waiting); Gestures.check(null) }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        Gestures.apply()
    }

    /** No picture yet: say why (no permission, camera busy). */
    private val waiting = object : Runnable {
        override fun run() {
            if (!seen) info.text = "No picture yet. Camera: ${Gestures.status()["camera"]}"
            seen = false
            main.postDelayed(this, 2500)
        }
    }
    private var seen = false

    private fun show(p: Preview) {
        if (isFinishing || isDestroyed) return
        seen = true
        picture.setImageBitmap(p.picture)
        val e = Gestures.engine
        val r = e.last
        val sb = StringBuilder()
        if (!p.hand || r == null) sb.append("No hand found. Hold your open hand up, palm to the camera.")
        else {
            sb.append("Hand found. Shape: ").append(e.stable.name.lowercase())
            if (!r.upright) sb.append(" (fingers must point up)")
            val share = p.handShare * 100
            sb.append(String.format(Locale.US, "\nHand size: %.1f%% of the picture", share))
            sb.append(when { share < 2f -> " (very small: move the phone closer)"; share < 3f -> " (small: closer is steadier)"; else -> " (good)" })
            sb.append(String.format(Locale.US, "\nFingers %.2f %.2f %.2f %.2f, pinch %.2f / %.2f", r.fingers[0], r.fingers[1], r.fingers[2], r.fingers[3], r.pinch2, r.pinch3))
        }
        sb.append("\nRemote: ").append(e.mode.name.lowercase()).append(if (Gestures.on) "" else " (hand gestures are off: nothing is pressed)")
        sb.append(", ").append(p.fps).append(" looks a second")
        info.text = sb
    }

    companion object {
        private val GROUND = Color.parseColor("#0D1E19")
        private val FLAP = Color.parseColor("#131614")
        private val CREAM = Color.parseColor("#F2EAD8")
        private val CREAM_2 = Color.parseColor("#BDB6A7")
        private val AMBER = Color.parseColor("#FFB52E")
    }
}
