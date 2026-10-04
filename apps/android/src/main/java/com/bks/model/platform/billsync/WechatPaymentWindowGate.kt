package com.bks.model.platform.billsync

import android.view.accessibility.AccessibilityEvent

/** Text in a chat bubble is not evidence that the foreground window is a payment page. */
internal class WechatPaymentWindowGate {
    private var paymentWindowId: Int? = null
    private var lastWindowClass = "-"
    private var lastWindowId = -1
    private var ocrWindowId: Int? = null
    private var revision = 0L

    @Synchronized
    fun observe(event: AccessibilityEvent, activeWechatWindow: Int? = null) {
        val previousWindow = paymentWindowId
        val previousOcrWindow = ocrWindowId
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val className = event.className?.toString().orEmpty()
            lastWindowClass = className.takeIf { CLASS_NAME.matches(it) } ?: "-"
            lastWindowId = event.windowId
            val isChildViewEvent = className.startsWith("android.widget.") || className.startsWith("android.view.")
            // A delayed event from a background WeChat window cannot revoke the foreground payment window.
            when {
                event.windowId < 0 -> paymentWindowId = null
                event.packageName?.toString() != WECHAT_PACKAGE_NAME -> {
                    paymentWindowId = paymentWindowId.takeIf { it == activeWechatWindow }
                }
                className in PAYMENT_UI_CLASSES || PAYMENT_UI_PREFIXES.any(className::startsWith) -> {
                    paymentWindowId = event.windowId
                    ocrWindowId = event.windowId.takeIf { className in PAYMENT_UI_CLASSES }
                }
                event.windowId == paymentWindowId && !isChildViewEvent -> paymentWindowId = null
            }
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
            event.windowId == paymentWindowId) {
            paymentWindowId = null
        }
        if (paymentWindowId == null) ocrWindowId = null
        updateRevision(previousWindow, previousOcrWindow)
    }

    private fun updateRevision(previousWindow: Int?, previousOcrWindow: Int?) {
        if (previousWindow != paymentWindowId || previousOcrWindow != ocrWindowId) revision += 1
    }

    @Synchronized
    fun allows(windowId: Int): Boolean = paymentWindowId == windowId

    @Synchronized
    fun hasVerifiedWindow(): Boolean = paymentWindowId != null

    @Synchronized
    fun ocrToken(windowId: Int): Long? = revision.takeIf { paymentWindowId == windowId && ocrWindowId == windowId }

    @Synchronized
    fun diagnosticAttributes(): Map<String, String> = mapOf(
        "wechatStateClass" to lastWindowClass,
        "wechatStateWin" to lastWindowId.toString(),
        "wechatPaymentWin" to (paymentWindowId?.toString() ?: "-")
    )

    @Synchronized
    fun reset() {
        paymentWindowId = null
        ocrWindowId = null
        revision += 1
        lastWindowClass = "-"
        lastWindowId = -1
    }

    private companion object {
        val CLASS_NAME = Regex("[A-Za-z0-9_.$]{1,200}")
        // Verified on WeChat 8.0.78: this dedicated payment host is not a generic Lite/WebView page.
        val PAYMENT_UI_CLASSES = setOf("com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUI")
        // Unknown and generic WebView pages remain ineligible.
        val PAYMENT_UI_PREFIXES = listOf(
            "com.tencent.mm.plugin.wallet.pay.ui.",
            "com.tencent.mm.plugin.wallet_core.ui.",
            "com.tencent.mm.plugin.mall.ui."
        )
    }
}
