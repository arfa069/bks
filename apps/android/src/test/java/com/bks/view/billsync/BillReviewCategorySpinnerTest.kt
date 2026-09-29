package com.bks.view.billsync

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ListView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-mdpi")
class BillReviewCategorySpinnerTest {
    @Test
    fun menuHasFiveRowsAndSelectionBeyondFirstPageUpdatesFieldAndDismisses() {
        withSpinner { spinner, _ ->
            spinner.performClick()
            val popup = requireNotNull(spinner.categoryPopup)
            assertTrue(popup.isShowing)
            val anchor = spinner.parent as View
            val location = IntArray(2).also(anchor::getLocationOnScreen)
            val params = popup.contentView.rootView.layoutParams as WindowManager.LayoutParams
            assertEquals(location[0], params.x)
            assertEquals(location[1] - 6, params.y + popup.height)
            assertEquals(anchor.width, popup.width)
            val list = popup.contentView as ListView
            list.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(popup.width, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(popup.height, android.view.View.MeasureSpec.EXACTLY)
            )
            list.layout(0, 0, popup.width, popup.height)
            assertEquals("height=${popup.height}, padding=${list.paddingTop}/${list.paddingBottom}, rows=" +
                (0 until list.childCount).map { list.getChildAt(it).let { child -> "${child.top}:${child.bottom}" } },
                5, list.childCount)
            assertEquals(list.getChildAt(0).height * 5 + list.paddingTop + list.paddingBottom, popup.height)
            assertEquals(13, list.count)
            list.setSelection(8)
            shadowOf(Looper.getMainLooper()).idle()
            list.layout(0, 0, popup.width, popup.height)
            assertTrue(list.firstVisiblePosition > 0)
            list.performItemClick(list.getChildAt(0), 8, 8)
            assertEquals("分类8", spinner.selectedItem)
            assertFalse(popup.isShowing)
            assertNull(spinner.categoryPopup)
        }
    }

    @Test
    fun menuIsDismissedWhenOverlayDetaches() {
        withSpinner { spinner, parent ->
            spinner.performClick()
            val popup = requireNotNull(spinner.categoryPopup)
            assertNotNull(popup)
            parent.removeAllViews()
            assertFalse(popup.isShowing)
            assertNull(spinner.categoryPopup)
        }
    }

    @Test
    fun openMenuTracksFieldMovementWithoutFlippingBelowIt() {
        withSpinner { spinner, _ ->
            spinner.performClick()
            val popup = requireNotNull(spinner.categoryPopup)
            val anchor = spinner.parent as View
            anchor.offsetTopAndBottom(-80)
            anchor.viewTreeObserver.dispatchOnPreDraw()
            val location = IntArray(2).also(anchor::getLocationOnScreen)
            val params = popup.contentView.rootView.layoutParams as WindowManager.LayoutParams
            assertEquals(location[1] - 6, params.y + popup.height)
        }
    }

    @Test
    fun placementAlwaysUsesFieldTopAndWidthIncludingAfterKeyboardMovesIt() {
        for (width in listOf(400, 610, 900)) {
            for (top in listOf(680, 390)) {
                val anchor = Rect(width / 2, top, width - 16, top + 76)
                val bounds = categoryMenuBounds(anchor, Rect(0, 24, width, 860), 242, 6)
                assertEquals(anchor.left, bounds.left)
                assertEquals(anchor.right, bounds.right)
                assertEquals(anchor.top - 6, bounds.bottom)
                assertEquals(242, bounds.height())
            }
        }
        val limited = categoryMenuBounds(Rect(200, 180, 384, 256), Rect(0, 24, 400, 860), 362, 6)
        assertEquals(24, limited.top)
        assertEquals(174, limited.bottom)
        val short = categoryMenuBounds(Rect(200, 680, 384, 756), Rect(0, 24, 400, 860), 146, 6)
        assertEquals(146, short.height())
    }

    private fun withSpinner(block: (BillReviewCategorySpinner, FrameLayout) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val context = controller.get()
            val root = FrameLayout(context)
            context.setContentView(root)
            val style = BillReviewOverlayStyle(context)
            val spinner = style.category((1..12).map { "分类$it" }, 1)
            root.addView(style.field("分类", spinner), FrameLayout.LayoutParams(180, 76, Gravity.BOTTOM or Gravity.RIGHT).apply {
                bottomMargin = 80
                rightMargin = 16
            })
            shadowOf(Looper.getMainLooper()).idle()
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(860, android.view.View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 400, 860)
            block(spinner, root)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
