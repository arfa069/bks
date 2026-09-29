package com.bks.model.platform.billsync

import android.view.accessibility.AccessibilityEvent

/** Text in a chat bubble is not evidence that the foreground window is a payment page. */
internal class WechatPaymentWindowGate {
    private var paymentWindowId: Int? = null

    @Synchronized
    fun observe(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val className = event.className?.toString().orEmpty()
            paymentWindowId = event.windowId.takeIf {
                it >= 0 && event.packageName?.toString() == WECHAT_PACKAGE_NAME &&
                    PAYMENT_UI_PREFIXES.any(className::startsWith)
            }
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
            event.windowId == paymentWindowId) {
            paymentWindowId = null
        }
    }

    @Synchronized
    fun allows(windowId: Int): Boolean = paymentWindowId == windowId

    @Synchronized
    fun reset() {
        paymentWindowId = null
    }

    private companion object {
        // Unknown and WebView-hosted pages remain ineligible until their payment context is verifiable.
        val PAYMENT_UI_PREFIXES = listOf(
            "com.tencent.mm.plugin.wallet.pay.ui.",
            "com.tencent.mm.plugin.wallet_core.ui.",
            "com.tencent.mm.plugin.mall.ui."
        )
    }
}
