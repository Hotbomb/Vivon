package app.couchphone

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Notices when a text box is picked on the TV (a search bar in an app or on a website), so the
 * phone remote opens its keyboard by itself. Turned on with root; it only looks at whether the
 * focused thing takes text, and reads nothing else.
 */
class TypingWatch : AccessibilityService() {
    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = e.source ?: return
                Typing.set(src.isEditable, e.packageName?.toString())
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // a new screen: typing only if it opened with a text box already picked
                val f = runCatching { rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                Typing.set(f?.isEditable == true, e.packageName?.toString())
            }
        }
    }

    override fun onInterrupt() {}

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onUnbind(i: android.content.Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(i) }

    /** Where the things that can be pressed are, in the app in front on [display] (for the hand pointer's aim assist). */
    private fun pressable(display: Int): List<android.graphics.Rect> {
        val wins = if (android.os.Build.VERSION.SDK_INT >= 30) windowsOnAllDisplays.get(display) else if (display == 0) windows else null
        val out = ArrayList<android.graphics.Rect>()
        // The windows come front to back: the first app window is the app in front.
        val root = wins?.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }?.root ?: return out
        val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen++ < 1500) {
            val n = q.removeFirst()
            if (!n.isVisibleToUser) continue
            if (n.isClickable) { val r = android.graphics.Rect(); n.getBoundsInScreen(r); if (!r.isEmpty) out += r }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return out
    }

    companion object {
        @Volatile private var instance: TypingWatch? = null
        val running get() = instance != null
        fun targets(display: Int): List<android.graphics.Rect> = instance?.pressable(display) ?: emptyList()
    }
}

/** Whether a text box is picked on the TV right now; the remote hears of each change (Now). */
object Typing {
    @Volatile var on = false
        private set
    @Volatile var since = 0L
        private set

    fun set(typing: Boolean, pkg: String?) {
        if (pkg == "com.sec.android.inputmethod" || pkg == "com.samsung.android.honeyboard") return   // the keyboard itself
        if (typing == on) return
        on = typing; since = System.currentTimeMillis()
        Now.push()
    }
}
