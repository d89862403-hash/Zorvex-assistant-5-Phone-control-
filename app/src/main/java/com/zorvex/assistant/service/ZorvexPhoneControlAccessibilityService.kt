package com.zorvex.assistant.service

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.zorvex.assistant.MainActivity
import java.util.Locale

class ZorvexPhoneControlAccessibilityService : AccessibilityService() {

    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerShortcutButton()
        statusListener?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen context and UI actions are only executed on explicit user voice/tap requests.
    }

    override fun onInterrupt() {
        // Required AccessibilityService override
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterShortcutButton()
        if (instance === this) {
            instance = null
        }
        statusListener?.invoke()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterShortcutButton()
        if (instance === this) {
            instance = null
        }
        statusListener?.invoke()
        super.onDestroy()
    }

    private fun registerShortcutButton() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val controller = runCatching { accessibilityButtonController }.getOrNull() ?: return
        val callback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                val launch = Intent(this@ZorvexPhoneControlAccessibilityService, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_START_VOICE
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(launch)
            }
        }
        accessibilityButtonCallback = callback
        runCatching { controller.registerAccessibilityButtonCallback(callback) }
    }

    private fun unregisterShortcutButton() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val cb = accessibilityButtonCallback ?: return
        accessibilityButtonCallback = null
        runCatching { accessibilityButtonController.unregisterAccessibilityButtonCallback(cb) }
    }

    /** Root of the app the user is actually looking at (never ZORVEX's own window if another app is available). */
    private fun targetRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != packageName) return active
        val other = runCatching {
            windows
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName?.toString() != packageName } }
        }.getOrNull()
        return other ?: active
    }

    fun captureSafeScreenSummary(): String {
        val root = targetRoot() ?: return ""
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (isBlockedPackage(pkg)) {
            return ""
        }
        val snippets = LinkedHashSet<String>()
        collectReadableText(root, snippets, depth = 0)
        return snippets.joinToString(" | ").take(1200)
    }

    private fun collectReadableText(node: AccessibilityNodeInfo?, out: MutableSet<String>, depth: Int) {
        if (node == null || depth > 14 || out.size >= 40) return
        if (node.isPassword) return
        val pkg = node.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (isBlockedPackage(pkg)) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && text.length <= 140) out.add(text)
        if (desc.isNotEmpty() && desc.length <= 140 && desc != text) out.add(desc)

        for (i in 0 until node.childCount) {
            collectReadableText(node.getChild(i), out, depth + 1)
        }
    }

    fun performNavigation(action: Int): Boolean {
        return performGlobalAction(action)
    }

    fun scrollCurrentScreen(down: Boolean): Boolean {
        val root = targetRoot()
        val pkg = root?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (isBlockedPackage(pkg)) return false

        if (root != null) {
            val scrollable = findScrollableNode(root)
            if (scrollable != null) {
                val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (scrollable.performAction(action)) return true
            }
        }

        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val startY = if (down) dm.heightPixels * 0.72f else dm.heightPixels * 0.30f
        val endY = if (down) dm.heightPixels * 0.28f else dm.heightPixels * 0.74f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun tapByText(rawQuery: String): Pair<Boolean, String> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return false to "Specify what to tap on screen."
        val lower = query.lowercase(Locale.ROOT)
        if (SENSITIVE_TAP_KEYWORDS.any { lower.contains(it) }) {
            return false to "Sensitive action ('$query') requires your manual Allow tap."
        }

        val root = targetRoot() ?: return false to "No active window available."
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (isBlockedPackage(pkg)) {
            return false to "Phone control ignores Settings, banking, UPI, and password screens for privacy."
        }

        val match = findNodeMatchingText(root, lower)
            ?: return false to "Could not find '$query' on the current screen."

        var clickable: AccessibilityNodeInfo? = match
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        var ok = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        if (!ok) {
            val r = android.graphics.Rect()
            match.getBoundsInScreen(r)
            if (!r.isEmpty) {
                val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L)).build()
                ok = dispatchGesture(g, null, null)
            }
        }
        return if (ok) true to "Tapped '$query'." else false to "Found '$query', but it could not be tapped."
    }

    fun typeIntoFocusedField(text: String): Pair<Boolean, String> {
        val root = targetRoot() ?: return false to "No active screen to type into."
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (isBlockedPackage(pkg)) {
            return false to "Phone control never types into Settings, banking, UPI, or password apps."
        }
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableNode(root)
            ?: return false to "No active text input field found on screen."
        if (target.isPassword) {
            return false to "Password fields are blocked for security."
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return if (ok) true to "Typed text on screen." else false to "Could not enter text into this field."
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = findScrollableNode(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || node.isPassword) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = findEditableNode(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    private fun findNodeMatchingText(node: AccessibilityNodeInfo?, queryLower: String): AccessibilityNodeInfo? {
        if (node == null || node.isPassword) return null
        val t = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (t.contains(queryLower) || d.contains(queryLower)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNodeMatchingText(node.getChild(i), queryLower)
            if (found != null) return found
        }
        return null
    }

    private fun isBlockedPackage(pkgLower: String): Boolean {
        if (pkgLower.isBlank()) return false
        return BLOCKED_PACKAGE_TOKENS.any { pkgLower.contains(it) }
    }

    companion object {
        @Volatile
        var instance: ZorvexPhoneControlAccessibilityService? = null
            private set

        @Volatile
        var statusListener: (() -> Unit)? = null

        private val BLOCKED_PACKAGE_TOKENS = listOf(
            "com.android.settings",
            "packageinstaller",
            "permissioncontroller",
            "com.google.android.apps.nbu.paisa.user", // Google Pay
            "phonepe",
            "paytm",
            "bhim",
            "upi.",
            "banking",
            "yono",
            "hdfcbank",
            "icicibank",
            "axisbank",
            "kotak",
            "com.sbi",
            "bitwarden",
            "1password",
            "lastpass",
            "keepass",
            "dashlane",
            "authenticator"
        )

        private val SENSITIVE_TAP_KEYWORDS = listOf(
            "send", "call", "delete", "remove", "pay", "transfer", "confirm", "buy", "order", "submit"
        )
    }
}
