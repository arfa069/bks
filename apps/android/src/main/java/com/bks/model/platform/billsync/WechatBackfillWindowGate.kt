package com.bks.model.platform.billsync

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.bks.model.domain.ledger.PaymentSource

internal fun readBackfillPage(
    root: AccessibilityNodeInfo?,
    source: PaymentSource,
    screenReady: Boolean,
    wechatGate: WechatBackfillWindowGate,
    collectText: (AccessibilityNodeInfo) -> String = AccessibilityNodeInfo::collectReadableText
): BackfillPageSnapshot? {
    val pageRoot = root ?: return null
    if (!screenReady || pageRoot.packageName?.toString() != source.backfillPackageName()) return null
    if (source == PaymentSource.WECHAT && !wechatGate.allows(pageRoot.windowId)) return null
    return BackfillPageSnapshot(
        packageName = pageRoot.packageName?.toString().orEmpty(),
        windowId = pageRoot.windowId,
        text = collectText(pageRoot),
        safeForOcr = !pageRoot.hasSensitiveBackfillInput(),
        pageEligible = true
    )
}

/** A bill detail's window identity must be established before reading its text or taking a screenshot. */
internal class WechatBackfillWindowGate {
    private var detailWindowId: Int? = null

    @Synchronized
    fun observe(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val className = event.className?.toString().orEmpty()
                detailWindowId = event.windowId.takeIf {
                    it >= 0 && event.packageName?.toString() == WECHAT_PACKAGE_NAME &&
                        DETAIL_CLASSES.any(className::startsWith)
                }
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
                    event.windowId == detailWindowId
                ) detailWindowId = null
            }
        }
    }

    @Synchronized
    fun allows(windowId: Int): Boolean = detailWindowId == windowId

    @Synchronized
    fun reset() {
        detailWindowId = null
    }

    private companion object {
        val DETAIL_CLASSES = listOf(
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfo",
            "com.tencent.mm.plugin.mall.ui.MallOrderTransactionInfoUI",
            "com.tencent.mm.plugin.order.ui.MallOrderTransactionInfoUI",
            "com.tencent.mm.plugin.wallet.pay.ui.WalletPayOrderInfoUI"
        )
    }
}
