package com.bks.view.billsync

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class BillReviewForegroundReaderTest {
    @Test
    fun activeImeAndOwnOverlayDoNotReplacePaymentApplication() {
        val result = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1),
                window(2, AccessibilityWindowInfo.TYPE_INPUT_METHOD, "com.example.keyboard", 3, active = true),
                window(3, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, OWN, 2, focused = true)
            )
        }.read()
        assertEquals(BillReviewForeground.Application(ALIPAY), result)
    }

    @Test
    fun unreadableHighestApplicationDoesNotFallBackToPaymentBelowIt() {
        val result = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1),
                window(2, AccessibilityWindowInfo.TYPE_APPLICATION, null, 2, active = true)
            )
        }.read()
        assertEquals(BillReviewForeground.Unknown("application_root_unavailable"), result)
    }

    @Test
    fun focusedSystemShadeIsUnknownButInactiveSystemBarsAreHarmless() {
        val bars = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1),
                window(2, AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", 2)
            )
        }.read()
        val shade = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1),
                window(2, AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", 2, focused = true)
            )
        }.read()
        assertEquals(BillReviewForeground.Application(ALIPAY), bars)
        assertEquals(BillReviewForeground.Unknown("system_window"), shade)
    }

    @Test
    fun ownCategoryPopupIsExcludedByItsOverlayParentButMainActivityIsNot() {
        val popup = reader {
            val overlay = window(2, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, OWN, 2)
            val child = window(3, AccessibilityWindowInfo.TYPE_APPLICATION, OWN, 3, active = true)
            shadowOf(overlay).addChild(child)
            listOf(window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1), overlay, child)
        }.read()
        val activity = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1),
                window(2, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, OWN, 2),
                window(3, AccessibilityWindowInfo.TYPE_APPLICATION, OWN, 3, active = true)
            )
        }.read()
        assertEquals(BillReviewForeground.Application(ALIPAY), popup)
        assertEquals(BillReviewForeground.Application(OWN), activity)
    }

    @Test
    @Config(sdk = [29])
    fun overlayParentQueryAlsoWorksBeforeObjectRecyclingBecameNoOp() {
        val result = reader {
            val overlay = window(2, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, OWN, 2)
            val child = window(3, AccessibilityWindowInfo.TYPE_APPLICATION, OWN, 3)
            shadowOf(overlay).addChild(child)
            listOf(window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1), overlay, child)
        }.read()
        assertEquals(BillReviewForeground.Application(ALIPAY), result)
    }

    @Test
    fun independentApplicationWinsEvenWithPaymentStillVisible() {
        val result = reader {
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1, active = true),
                window(2, AccessibilityWindowInfo.TYPE_APPLICATION, "com.example.other", 2)
            )
        }.read()
        assertEquals(BillReviewForeground.Application("com.example.other"), result)
    }

    @Test
    fun unreadableOverlayParentIsUnknownAndForeignOverlayChildIsNotIgnored() {
        fun result(parentPackage: String?) = reader {
            val overlay = window(2, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, parentPackage, 2)
            val child = window(3, AccessibilityWindowInfo.TYPE_APPLICATION, "com.example.foreign", 3)
            shadowOf(overlay).addChild(child)
            listOf(window(1, AccessibilityWindowInfo.TYPE_APPLICATION, ALIPAY, 1), overlay, child)
        }.read()
        assertEquals(BillReviewForeground.Unknown("overlay_parent_unavailable"), result(null))
        assertEquals(BillReviewForeground.Application("com.example.foreign"), result("com.example.foreign"))
    }

    @Test
    fun unavailableWindowsAndQueryFailuresRemainUnknown() {
        assertTrue(reader { emptyList() }.read() is BillReviewForeground.Unknown)
        assertEquals(BillReviewForeground.Unknown("window_query_failed"), reader { error("private data") }.read())
    }

    private fun reader(windows: () -> List<AccessibilityWindowInfo>) = BillReviewForegroundReader(OWN, windows)

    @Suppress("DEPRECATION", "LongParameterList")
    private fun window(
        id: Int,
        type: Int,
        packageName: String?,
        layer: Int,
        active: Boolean = false,
        focused: Boolean = false
    ) = AccessibilityWindowInfo.obtain().also { window ->
        shadowOf(window).apply {
            setId(id)
            setType(type)
            setLayer(layer)
            setActive(active)
            setFocused(focused)
            packageName?.let { setRoot(AccessibilityNodeInfo.obtain().apply { this.packageName = it }) }
        }
    }

    private companion object {
        const val OWN = "com.bks.debug"
        const val ALIPAY = "com.eg.android.AlipayGphone"
    }
}
