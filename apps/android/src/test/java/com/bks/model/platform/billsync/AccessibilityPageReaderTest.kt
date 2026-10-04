package com.bks.model.platform.billsync

import com.bks.model.platform.billsync.ALIPAY_PACKAGE_NAME
import com.bks.model.platform.billsync.WECHAT_PACKAGE_NAME
import com.bks.model.platform.billsync.CaptureRootSource
import com.bks.model.platform.billsync.collectReadablePageCapture
import com.bks.model.platform.billsync.collectReadableText
import com.bks.model.platform.billsync.MAX_CAPTURE_CHARACTERS
import com.bks.model.platform.billsync.MAX_CAPTURE_DEPTH
import com.bks.model.platform.billsync.MAX_CAPTURE_NODES
import com.bks.model.platform.billsync.selectCaptureRoot
import com.bks.model.platform.billsync.shouldCaptureEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccessibilityPageReaderTest {
    @Test
    fun readerReturnsEmptyCaptureForNodeWithoutReadableText() {
        val reader = AccessibilityPageReader(
            rootsProvider = { emptyList() },
            uptimeClock = { 0L }
        )

        val capture = reader.read(node())

        assertEquals("", capture.pageText)
        assertEquals(1, capture.visitedNodeCount)
        assertFalse(capture.nodeLimitReached)
    }

    @Test
    fun readerPropagatesExceptionalNodeReadToCoordinatorBoundary() {
        val expected = IllegalStateException("expected")
        val reader = AccessibilityPageReader(
            rootsProvider = { emptyList() },
            uptimeClock = { 0L },
            readablePageCollector = { throw expected }
        )

        assertSame(expected, assertThrows(IllegalStateException::class.java) { reader.read(node()) })
    }

    @Test
    fun captureRootSelectionUsesMatchingEventSourceWithoutActiveWindowLookup() {
        val eventRoot = node(packageName = PAYMENT_PACKAGE, windowId = 7)
        var activeWindowLookups = 0

        val eventSelection = selectCaptureRoot(
            eventRoot = eventRoot,
            eventWindowId = 7,
            activeRootsProvider = {
                activeWindowLookups += 1
                listOf(node(packageName = "com.example.unrelated"))
            }
        )

        assertSame(eventRoot, eventSelection.root)
        assertTrue(eventSelection.activeRoots.isEmpty())
        assertEquals(CaptureRootSource.Event, eventSelection.source)
        assertEquals(0, activeWindowLookups)
    }

    @Test
    fun wechatRootAndEventsAreEligible() {
        val root = node(packageName = WECHAT_PACKAGE_NAME, windowId = 9)
        val selected = selectCaptureRoot(root, 9) { listOf(root) }
        assertSame(root, selected.root)
        assertEquals(CaptureRootSource.Active, selected.source)
        assertTrue(shouldCaptureEvent(true, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, WECHAT_PACKAGE_NAME))
    }

    @Test
    fun wechatMultilineChatCannotReachParserEvenWhenReceiptTextIsValid() {
        val root = node("群聊\n张三\n支付成功\n￥12.34\n商户：测试便利店", WECHAT_PACKAGE_NAME, 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        val parser = com.bks.model.domain.billsync.BillPageParser()
        assertEquals(1, parser.parse(root.collectReadableText(), "2026-09-29 12:00").size)
        reader.observeWindow(windowEvent("com.tencent.mm.ui.chatting.ChattingUI", 9))
        assertEquals("", reader.read(root).pageText)
        assertTrue(parser.parse(reader.read(root).pageText, "2026-09-29 12:00").isEmpty())
    }

    @Test
    fun wechatPaymentContextMustMatchWindowAndIsClearedOnNavigationAndReconnect() {
        val root = node("支付成功\n￥12.34\n商户：测试便利店", WECHAT_PACKAGE_NAME, 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        assertEquals("", reader.read(root).pageText)
        for (className in listOf(
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
            "com.tencent.mm.plugin.mall.ui.MallOrderTransactionInfoUI"
        )) {
            reader.observeWindow(windowEvent(className, 9))
            assertEquals(root.text.toString(), reader.read(root).pageText)
            assertEquals("", reader.read(node(root.text.toString(), WECHAT_PACKAGE_NAME, 10)).pageText)
            reader.observeWindow(windowEvent("com.tencent.mm.ui.LauncherUI", 9))
            assertEquals("", reader.read(root).pageText)
        }
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI", 9))
        reader.resetWindow()
        assertEquals("", reader.read(root).pageText)
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.webview.ui.tools.WebViewUI", 9))
        assertEquals("", reader.read(root).pageText)
    }

    @Test
    fun wechatEventBubbleDoesNotReplaceActiveChatRoot() {
        val bubble = node("支付成功\n￥12.34\n商户：测试便利店", WECHAT_PACKAGE_NAME, 9)
        val chat = node("群聊", WECHAT_PACKAGE_NAME, 9)
        assertSame(chat, selectCaptureRoot(bubble, 9) { listOf(chat) }.root)
        assertNull(selectCaptureRoot(bubble, 9) { emptyList() }.root)
    }

    @Test
    fun sameWindowChildEventsKeepPaymentAdmissionButCannotEstablishIt() {
        val root = node("支付成功\n美团\n￥3.99\n返回商家", WECHAT_PACKAGE_NAME, 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        val widget = "android.widget.FrameLayout"
        reader.observeWindow(windowEvent(widget, 9))
        assertEquals("wechat_window_unverified", reader.read(root).failureReason)
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI", 9))
        for (className in listOf(widget, "android.widget.TextView", "android.view.View")) {
            reader.observeWindow(windowEvent(className, 9))
            val captured = reader.read(root)
            assertEquals(root.text.toString(), captured.pageText)
            assertEquals(className, captured.diagnosticAttributes["wechatStateClass"])
            assertEquals("9", captured.diagnosticAttributes["wechatPaymentWin"])
        }
        reader.observeWindow(windowEvent(widget, 10))
        assertEquals(root.text.toString(), reader.read(root).pageText)
        assertEquals("wechat_window_unverified", reader.read(node("支付成功", WECHAT_PACKAGE_NAME, 10)).failureReason)
    }

    @Test
    fun dedicatedLitePaymentHostIsAcceptedButGenericLiteAndBackgroundWebviewAreNot() {
        val root = node("支付成功\n美团\n￥2.99\n返回商家", WECHAT_PACKAGE_NAME, 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUI", 9))
        assertEquals(root.text.toString(), reader.read(root).pageText)
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI", 8))
        assertEquals(root.text.toString(), reader.read(root).pageText)
        assertEquals("wechat_window_unverified", reader.read(node("支付成功", WECHAT_PACKAGE_NAME, 8)).failureReason)
        for (className in listOf(
            "com.tencent.mm.plugin.lite.ui.WxaLiteAppUI",
            "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
            "com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUIFake"
        )) {
            reader.observeWindow(windowEvent(className, 9))
            assertEquals("wechat_window_unverified", reader.read(root).failureReason)
        }
    }

    @Test
    fun removedOrUnknownWindowCannotRetainPaymentAdmission() {
        val root = node("支付成功", WECHAT_PACKAGE_NAME, 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        val payment = "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI"
        for (className in listOf("com.tencent.mm.ui.chatting.ChattingUI", "com.tencent.mm.plugin.webview.ui.tools.WebViewUI")) {
            reader.observeWindow(windowEvent(payment, 9))
            reader.observeWindow(windowEvent(className, 9))
            reader.observeWindow(windowEvent("android.widget.FrameLayout", 9))
            assertEquals("wechat_window_unverified", reader.read(root).failureReason)
        }
        reader.observeWindow(windowEvent(payment, 9))
        reader.observeWindow(windowEvent(payment, 9).apply {
            eventType = AccessibilityEvent.TYPE_WINDOWS_CHANGED
            org.robolectric.util.ReflectionHelpers.setField(this, "mWindowChangeTypes", AccessibilityEvent.WINDOWS_CHANGE_REMOVED)
        })
        assertEquals("wechat_window_unverified", reader.read(root).failureReason)
    }

    @Test
    fun automaticOcrRequiresExactLiteHostAndRejectsSensitiveNodesAndStaleTokens() {
        val root = node(packageName = WECHAT_PACKAGE_NAME, windowId = 9)
        val reader = AccessibilityPageReader({ listOf(root) }, { 0L })
        assertNull(reader.ocrToken(root))
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI", 9))
        assertNull(reader.ocrToken(root))
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUI", 9))
        val token = requireNotNull(reader.ocrToken(root))
        assertNull(reader.ocrToken(node(packageName = WECHAT_PACKAGE_NAME, windowId = 10)))
        root.isEditable = true
        assertNull(reader.ocrToken(root))
        root.isEditable = false
        root.isPassword = true
        assertNull(reader.ocrToken(root))
        root.isPassword = false
        reader.observeWindow(windowEvent("com.tencent.mm.ui.chatting.ChattingUI", 9))
        assertNull(reader.ocrToken(root))
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUI", 9))
        assertTrue(requireNotNull(reader.ocrToken(root)) > token)
        reader.resetWindow()
        assertNull(reader.ocrToken(root))
    }

    @Test
    fun delayedLauncherEventCannotRevokeVerifiedForegroundButActualAppSwitchDoes() {
        val payment = node(packageName = WECHAT_PACKAGE_NAME, windowId = 9)
        var active = payment
        val reader = AccessibilityPageReader({ listOf(active) }, { 0L })
        reader.observeWindow(windowEvent("com.tencent.mm.plugin.lite.ui.WxaLiteAppPayTransparentLiteUI", 9))
        val token = requireNotNull(reader.ocrToken(payment))
        val launcher = windowEvent("com.miui.home.launcher.Launcher", 5).apply { packageName = "com.miui.home" }
        reader.observeWindow(launcher)
        assertEquals(token, reader.ocrToken(payment))
        active = node(packageName = "com.miui.home", windowId = 5)
        reader.observeWindow(launcher)
        assertNull(reader.ocrToken(payment))
    }

    private fun windowEvent(className: String, windowId: Int): AccessibilityEvent =
        AccessibilityEvent().apply {
            eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            packageName = WECHAT_PACKAGE_NAME
            this.className = className
            shadowOf(this).setWindowId(windowId)
        }

    @Test
    fun captureRootSelectionFallsBackToMatchingAlipayActiveWindow() {
        var activeWindowLookups = 0
        val unrelatedRoot = node(packageName = "com.example.unrelated", windowId = 7)
        val matchingActiveRoot = node(packageName = PAYMENT_PACKAGE, windowId = 8)

        val mismatchedEventSelection = selectCaptureRoot(
            eventRoot = unrelatedRoot,
            eventWindowId = 7,
            activeRootsProvider = {
                activeWindowLookups += 1
                listOf(matchingActiveRoot)
            }
        )

        assertSame(matchingActiveRoot, mismatchedEventSelection.root)
        assertEquals(listOf(matchingActiveRoot), mismatchedEventSelection.activeRoots)
        assertEquals(CaptureRootSource.Active, mismatchedEventSelection.source)
        assertEquals(1, activeWindowLookups)

        val mismatchedWindowSelection = selectCaptureRoot(
            eventRoot = node(packageName = PAYMENT_PACKAGE, windowId = 6),
            eventWindowId = 7,
            activeRootsProvider = {
                activeWindowLookups += 1
                listOf(matchingActiveRoot)
            }
        )

        assertSame(matchingActiveRoot, mismatchedWindowSelection.root)
        assertEquals(2, activeWindowLookups)

        val unrelatedActiveSelection = selectCaptureRoot(
            eventRoot = null,
            eventWindowId = 7,
            activeRootsProvider = {
                activeWindowLookups += 1
                listOf(unrelatedRoot)
            }
        )

        assertNull(unrelatedActiveSelection.root)
        assertEquals(CaptureRootSource.None, unrelatedActiveSelection.source)
        assertEquals(3, activeWindowLookups)
    }

    @Test
    fun captureGateAcceptsOnlySupportedAlipayEventsAndPackageLessWindowsChanges() {
        val supportedTypes = listOf(
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
        )

        supportedTypes.forEach { eventType ->
            assertTrue(shouldCaptureEvent(true, eventType, PAYMENT_PACKAGE))
        }
        assertTrue(shouldCaptureEvent(true, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null))
        assertFalse(shouldCaptureEvent(false, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null))
        assertFalse(shouldCaptureEvent(true, AccessibilityEvent.TYPE_VIEW_SCROLLED, PAYMENT_PACKAGE))
        assertFalse(shouldCaptureEvent(true, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, null))
        assertFalse(shouldCaptureEvent(true, AccessibilityEvent.TYPE_WINDOWS_CHANGED, OTHER_PACKAGE))
    }

    @Test
    fun readableTextUsesAllSemanticFieldsAndSkipsSensitiveNodes() {
        val root = node("root")
        shadowOf(root).addChild(
            node("text").apply {
                contentDescription = "description"
                hintText = "hint"
                paneTitle = "pane"
                tooltipText = "tooltip"
                stateDescription = "state"
            }
        )
        shadowOf(root).addChild(node("password").apply { isPassword = true })
        shadowOf(root).addChild(node("editable").apply { isEditable = true })
        val hiddenContainer = node("hidden").apply { isVisibleToUser = false }
        shadowOf(hiddenContainer).addChild(node("visible descendant"))
        shadowOf(root).addChild(hiddenContainer)
        shadowOf(root).addChild(node("text"))

        val capture = root.collectReadablePageCapture()
        assertEquals(
            "root\ntext\ndescription\nhint\npane\ntooltip\nstate\nvisible descendant",
            capture.pageText
        )
        assertEquals(7, capture.visitedNodeCount)
        assertFalse(capture.nodeLimitReached)
    }

    @Test
    fun readableTextUsesBreadthFirstTraversalWithinNodeDepthAndTextLimits() {
        val wideRoot = node("root")
        repeat(MAX_CAPTURE_NODES) { shadowOf(wideRoot).addChild(node("child-$it")) }
        val wideCapture = wideRoot.collectReadablePageCapture()
        assertEquals(MAX_CAPTURE_NODES, wideCapture.pageText.lineSequence().count())
        assertEquals(MAX_CAPTURE_NODES, wideCapture.visitedNodeCount)
        assertTrue(wideCapture.nodeLimitReached)

        val deepRoot = node("depth-0")
        var parent = deepRoot
        repeat(MAX_CAPTURE_DEPTH + 2) { index ->
            node("depth-${index + 1}").also {
                shadowOf(parent).addChild(it)
                parent = it
            }
        }
        val deepText = deepRoot.collectReadableText()
        assertTrue(deepText.contains("depth-$MAX_CAPTURE_DEPTH"))
        assertFalse(deepText.contains("depth-${MAX_CAPTURE_DEPTH + 1}"))

        val textRoot = node()
        repeat(40) { shadowOf(textRoot).addChild(node("$it-" + "x".repeat(1_000))) }
        assertTrue(textRoot.collectReadableText().length <= MAX_CAPTURE_CHARACTERS)

        val breadthFirstRoot = node()
        val denseFirstBranch = node()
        repeat(MAX_CAPTURE_NODES) { shadowOf(denseFirstBranch).addChild(node("decoy-$it")) }
        shadowOf(breadthFirstRoot).addChild(denseFirstBranch)
        shadowOf(breadthFirstRoot).addChild(node().apply { contentDescription = "支付成功￥4.99" })
        assertTrue(breadthFirstRoot.collectReadableText().contains("支付成功￥4.99"))
    }

    @Test
    fun nestedMerchantUsesVisualOrderForBothParsers() {
        val root = node()
        fun addAt(text: String, top: Int, parent: AccessibilityNodeInfo = root): AccessibilityNodeInfo =
            node(text).also {
                it.setBoundsInScreen(android.graphics.Rect(0, top, 300, top + 30))
                shadowOf(parent).addChild(it)
            }
        addAt("账单详情", 10)
        addAt("支出10.2元", 200)
        addAt("交易成功", 240)
        addAt("付款方式", 300)
        addAt("上海银行信用购", 340)
        addAt("支付时间", 380)
        addAt("2026-09-14 08:23:53", 420)
        val nested = addAt("", 100)
        addAt("肯德基（测试咖啡店）", 150, nested)
        val text = root.collectReadableText()
        assertTrue(text.indexOf("肯德基") < text.indexOf("支出10.2元"))
        assertEquals("肯德基（测试咖啡店）", com.bks.model.domain.billsync.BillPageParser()
            .parse(text, "2026-09-14 09:00").single().merchantTitle)
        assertEquals("肯德基（测试咖啡店）", com.bks.model.domain.billsync.BillBackfillParser()
            .parse(text, com.bks.model.domain.ledger.PaymentSource.ALIPAY, 1)?.merchantTitle)
    }

    @Test
    fun paymentResultFindsNestedMerchantBeforeFundingLabelOnFirstRead() {
        val root = node()
        val status = node("支付成功￥9.70").apply { setBoundsInScreen(android.graphics.Rect(0, 10, 300, 40)) }
        val completed = node("支付成功").apply { setBoundsInScreen(android.graphics.Rect(0, 50, 300, 80)) }
        val funding = node("交易方式").apply { setBoundsInScreen(android.graphics.Rect(0, 300, 300, 330)) }
        val container = node()
        listOf(status, completed, funding, container).forEach { shadowOf(root).addChild(it) }
        shadowOf(container).addChild(node("肯德基（测试咖啡店）").apply {
            setBoundsInScreen(android.graphics.Rect(0, 200, 300, 230))
        })
        val entry = com.bks.model.domain.billsync.BillPageParser()
            .parse(root.collectReadableText(), "2026-09-11 08:15").single()
        assertEquals("肯德基（测试咖啡店）", entry.merchantTitle)
        assertFalse(entry.merchantTitleFromFallback)
    }

    @Suppress("DEPRECATION")
    private fun node(
        text: String = "",
        packageName: String? = null,
        windowId: Int? = null
    ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        isVisibleToUser = true
        this.text = text
        this.packageName = packageName
        windowId?.let { id ->
            val window = AccessibilityWindowInfo.obtain()
            shadowOf(window).setId(id)
            shadowOf(this).setAccessibilityWindowInfo(window)
        }
    }

    private companion object {
        const val PAYMENT_PACKAGE = ALIPAY_PACKAGE_NAME
        const val OTHER_PACKAGE = "com.example.pay"
    }
}
