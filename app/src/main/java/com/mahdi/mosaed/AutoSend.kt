package com.mahdi.mosaed

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** A message waiting to be sent automatically in another app. */
object AutoSend {
    @Volatile var pkgs: Set<String> = emptySet()
    @Volatile var message = ""
    @Volatile var needType = false
    @Volatile var typed = false
    @Volatile private var until = 0L

    fun arm(pkgs: Set<String>, message: String, needType: Boolean) {
        this.pkgs = pkgs; this.message = message; this.needType = needType; typed = false
        until = SystemClock.uptimeMillis() + 60_000
    }

    fun active() = SystemClock.uptimeMillis() < until
    fun clear() { until = 0 }

    fun enabled(ctx: Context): Boolean {
        val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.split(':').any { it.startsWith(ctx.packageName + "/") && it.endsWith("AutoSendService") }
    }
}

/**
 * Optional accessibility helper: when the assistant prepared a message in WhatsApp / Telegram /
 * Instagram / Messenger / Viber, it types it (if needed) and presses the app's Send button once.
 * It does nothing unless a message was armed in the last minute.
 */
class AutoSendService : AccessibilityService() {

    private var lastTry = 0L
    private val labels = setOf("send", "إرسال", "ارسال", "send message", "إرسال رسالة", "ارسل", "أرسل")

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !AutoSend.active()) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in AutoSend.pkgs) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTry < 300) return
        lastTry = now
        val root = rootInActiveWindow ?: return

        if (AutoSend.needType && !AutoSend.typed) {
            val field = find(root) { it.isEditable && it.isVisibleToUser } ?: return
            val current = field.text?.toString()?.trim() ?: ""
            if (current != AutoSend.message.trim()) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, AutoSend.message)
                }
                if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return
            }
            AutoSend.typed = true
            return // wait for the send button to appear
        }

        val send = find(root) { n ->
            if (!n.isVisibleToUser) return@find false
            val id = n.viewIdResourceName ?: ""
            val desc = n.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            val txt = if (n.isEditable) "" else n.text?.toString()?.trim()?.lowercase() ?: ""
            id.endsWith(":id/send") || id.endsWith(":id/send_button") || id.endsWith(":id/chat_send_button") ||
                desc in labels || txt in labels
        } ?: return

        var n: AccessibilityNodeInfo? = send
        while (n != null && !n.isClickable) n = n.parent
        if (n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) AutoSend.clear()
    }

    private fun find(root: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 800) {
            val n = queue.removeFirst()
            seen++
            if (test(n)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    override fun onInterrupt() {}
}
