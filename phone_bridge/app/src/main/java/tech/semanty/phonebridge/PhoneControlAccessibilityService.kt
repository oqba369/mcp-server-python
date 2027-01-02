package tech.semanty.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PhoneControlAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var active: PhoneControlAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    private fun dispatchAndWait(gesture: GestureDescription, timeoutSeconds: Long): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepted = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    completed.set(true)
                    latch.countDown()
                }

                override fun onCancelled(g: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
        } catch (_: RuntimeException) {
            false
        }

        if (!accepted) return false
        return try {
            latch.await(timeoutSeconds, TimeUnit.SECONDS) && completed.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
            .build()
        return dispatchAndWait(gesture, 3)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceIn(100, 2000)))
            .build()
        return dispatchAndWait(gesture, 4)
    }

    fun typeText(value: String): Boolean {
        require(value.length <= 2000) { "Text limit is 2000 characters." }
        val root = rootInActiveWindow ?: return false
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun press(action: String): Boolean = when (action.uppercase()) {
        "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "QUICK_SETTINGS" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        else -> throw IllegalArgumentException("Supported keys: BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS")
    }

    fun tree(): String {
        val root = rootInActiveWindow
            ?: return "No active accessibility window. Unlock the phone and enable the accessibility service."
        val out = StringBuilder()

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 32 || out.length > 38000) return
            val indent = "  ".repeat(depth)
            val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
            val text = if (node.isPassword) "[password field]"
                else (node.text ?: node.contentDescription)?.toString()?.replace("\\n", " ")?.take(180)

            out.append(indent).append(cls)
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { out.append(" id=\"").append(it).append("\"") }
            if (!text.isNullOrBlank()) out.append(" text=\"").append(text.replace("\"", "'")).append("\"")
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            out.append(" bounds=").append(bounds.flattenToString())
            out.append(" clickable=").append(node.isClickable)
                .append(" enabled=").append(node.isEnabled).append('\n')
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
        }

        visit(root, 0)
        return out.toString().take(40000)
    }
}
