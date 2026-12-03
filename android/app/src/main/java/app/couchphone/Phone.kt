package app.couchphone

import android.app.Activity
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import app.couchphone.gesture.Gestures

/**
 * The phone's own screen. While the TV is plugged in, the TV shows Couch Phone and the phone stays
 * a normal phone: its own home screen, its own apps, and its lock button only locks the phone.
 *
 * Couch Phone's home page is made for a TV: it is dark, it fills the screen, it answers only to
 * arrow keys, and it swallows Back. On the phone's own screen it looks like a dead black screen.
 * It can land there in two ways: Android moves it there when the TV's display goes away (TV off,
 * cable out), and it is there all the time if Couch Phone was made the phone's home app. This
 * keeps it off the phone's screen in both cases.
 */
object Phone {
    private const val TAG = "couchphone.phone"
    private const val SAMSUNG_HOME = "com.sec.android.app.launcher"
    /** Not a phone home screen: the DeX desktop, and Android's stand-in before the first unlock. */
    private val NOT_HOMES = setOf("com.sec.android.app.desktoplauncher", "com.android.settings")

    /** The phone's normal home screen: Samsung's if it is there, else any other home app. Null if Couch Phone is the only one. */
    fun launcher(c: Context): ComponentName? {
        val homes = c.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo }.filter { it.packageName != c.packageName && it.packageName !in NOT_HOMES }
        val pick = homes.firstOrNull { it.packageName == SAMSUNG_HOME } ?: homes.firstOrNull() ?: return null
        return ComponentName(pick.packageName, pick.name)
    }

    /** Puts the phone's normal home screen on the phone's own screen. False if there is none. */
    fun showLauncher(c: Context): Boolean {
        val comp = launcher(c) ?: return false
        return try {
            c.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setComponent(comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle())
            true
        } catch (e: Exception) { Log.w(TAG, "phone home", e); false }
    }

    /**
     * From the remote, when the phone's screen is stuck: wake it and put its normal home screen in
     * front. Root does it even while this app is in the background. Returns what happened.
     */
    fun rescue(c: Context): String {
        runCatching { PhoneLock.hide() }
        runCatching { TvScreen.lightPhone() }
        val comp = launcher(c) ?: return "The phone's screen is lit. This phone has no other home app to show."
        if (Root.available == true) {
            val out = Root.shOrNull("input -d 0 keyevent KEYCODE_WAKEUP; am start --display 0 -a android.intent.action.MAIN " +
                "-c android.intent.category.HOME -n '${comp.flattenToShortString()}' 2>&1", 12_000)
            if (out != null && !out.contains("Error") && !out.contains("Exception")) return "The phone's home screen is in front. Unlock the phone if it asks."
            Log.w(TAG, "rescue: ${out?.trim()?.take(200)}")
        }
        return if (showLauncher(c)) "The phone's home screen is in front." else "Could not open the phone's home screen."
    }

    /** Everything about the screens, for finding out why the phone's screen is stuck. Plain text. */
    fun report(c: Context): String {
        val sb = StringBuilder()
        sb.append("Couch Phone ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("root: ${Root.status()}\n")
        sb.append("displays: ${Dex.describe()}\n")
        sb.append("home page: ${HomeActivity.where()}\n")
        sb.append("phone home app is Couch Phone: ${HomeRole.held(c)}; other home app: ${launcher(c)?.flattenToShortString()}\n")
        sb.append("phone screen: dark now ${TvScreen.phoneDark}, dark when the TV is plugged in ${TvScreen.phoneOffWanted}, lock button only darkens the phone ${TvScreen.lockPhoneOnly}\n")
        sb.append("gestures: ${Gestures.status()}\n")
        if (Root.available != true) return sb.append("\n(no root: no more to show)\n").toString()
        val p = c.packageName
        for ((title, cmd) in listOf(
            "apps in front" to "dumpsys activity activities | grep -E 'Display #|ResumedActivity|mFocusedApp' | head -40",
            "window focus" to "dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp|mDisplayId' | head -20",
            "screens" to "dumpsys display | grep -E 'mScreenState|mGlobalDisplayState|mActualState' | head -12",
            "power" to "dumpsys power | grep -E 'mWakefulness=|SleepReason' | head -4",
            "home app" to "cmd role get-role-holders android.app.role.HOME 2>&1 | head -3",
            "camera" to "dumpsys media.camera | grep -E 'Device [0-9]+ is|Client Package' | head -10; cmd appops get $p CAMERA 2>&1 | head -3"))
            sb.append("\n== $title ==\n").append(Root.shOrNull(cmd, 8000) ?: "(no answer)\n")
        return sb.toString()
    }
}

/**
 * What Android opens when Couch Phone is the phone's home app. With the TV plugged in, the phone's
 * own screen gets its normal home screen and the TV keeps Couch Phone. With no TV, it opens Couch
 * Phone's home here as before.
 */
class PhoneHomeActivity : Activity() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); go() }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); go() }

    private fun go() {
        @Suppress("DEPRECATION") val here = windowManager.defaultDisplay?.displayId ?: Display.DEFAULT_DISPLAY
        val tvOn = Dex.tvDisplay() != null
        if (tvOn && here == Display.DEFAULT_DISPLAY) {
            if (!Phone.showLauncher(this)) startActivity(Intent(this, SetupActivity::class.java))
        } else startActivity(Intent(this, HomeActivity::class.java))
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
