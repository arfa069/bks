package com.bks.model.platform.billsync

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.bks.model.domain.ledger.PaymentSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WechatBackfillWindowGateTest {
    @Test
    fun chatTextIsRejectedBeforeReadingAndBillDetailIsAllowed() {
        val gate = WechatBackfillWindowGate()
        val root = root(WECHAT_PACKAGE_NAME, 9)
        var reads = 0
        val read = {
            readBackfillPage(root, PaymentSource.WECHAT, true, gate) {
                reads++
                "账单详情\n支付成功\n交易金额 12.34\n商户：测试便利店\n交易时间 2026-08-19 10:20"
            }
        }

        gate.observe(window("com.tencent.mm.ui.chatting.ChattingUI", 9))
        assertNull(read())
        assertEquals(0, reads)
        gate.observe(window("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI", 9))
        assertTrue(read()!!.text.startsWith("账单详情"))
        assertEquals(1, reads)
        assertNull(readBackfillPage(root(WECHAT_PACKAGE_NAME, 10), PaymentSource.WECHAT, true, gate) { reads++; "x" })
        gate.observe(window("com.tencent.mm.ui.LauncherUI", 9))
        assertNull(read())
        gate.observe(window("com.tencent.mm.plugin.webview.ui.tools.WebViewUI", 9))
        assertNull(read())
        gate.observe(window("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI", 9))
        gate.reset()
        assertNull(read())
        assertEquals(1, reads)
    }

    @Test
    fun alipayDetailRemainsReadableWithoutWechatWindowEvidence() {
        val result = readBackfillPage(root(ALIPAY_PACKAGE_NAME, 4), PaymentSource.ALIPAY, true,
            WechatBackfillWindowGate()) { "账单详情" }
        assertEquals("账单详情", result?.text)
    }

    private fun root(packageName: String, windowId: Int) = AccessibilityNodeInfo.obtain().apply {
        this.packageName = packageName
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setId(windowId)
        shadowOf(this).setAccessibilityWindowInfo(window)
    }

    private fun window(className: String, windowId: Int) = AccessibilityEvent().apply {
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        packageName = WECHAT_PACKAGE_NAME
        this.className = className
        shadowOf(this).setWindowId(windowId)
    }
}
