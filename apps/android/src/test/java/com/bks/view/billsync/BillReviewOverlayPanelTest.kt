package com.bks.view.billsync

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.widget.TextView
import android.widget.LinearLayout
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import com.bks.model.domain.ledger.CaptureReason
import com.bks.model.domain.ledger.Category
import com.bks.model.domain.ledger.ConfidenceState
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.domain.ledger.PendingEntry
import com.bks.model.domain.ledger.TransactionKind
import com.bks.viewmodel.billsync.BillReviewDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BillReviewOverlayPanelTest {
    @Test
    fun resizedViewportKeepsConfirmationReachableWithKeyboardAndLargeText() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        for (widthDp in listOf(400, 610, 900)) {
            val context = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                screenWidthDp = widthDp
                fontScale = 1.5f
            })
            val panel = BillReviewOverlayPanel.create(context, draft())
            val scroll = BillReviewOverlayScrollView(context) { }.apply {
                addView(panel.root)
                setPadding(0, 0, 0, 24)
            }
            val width = (widthDp * context.resources.displayMetrics.density).toInt()
            val height = context.resources.displayMetrics.heightPixels / 3
            scroll.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST)
            )
            scroll.layout(0, 0, scroll.measuredWidth, scroll.measuredHeight)
            assertTrue(scroll.measuredHeight <= height)
            assertTrue(panel.root.height > scroll.height)
            scroll.scrollTo(0, panel.root.height)
            val buttonRect = android.graphics.Rect()
            panel.controls.confirm.getDrawingRect(buttonRect)
            scroll.offsetDescendantRectToMyCoords(panel.controls.confirm, buttonRect)
            assertTrue(buttonRect.top >= scroll.scrollY)
            assertTrue(buttonRect.bottom <= scroll.scrollY + scroll.height - scroll.paddingBottom)
            var confirmed = false
            panel.controls.confirm.setOnClickListener { confirmed = true }
            panel.controls.confirm.performClick()
            assertTrue(confirmed)
        }
    }

    @Test
    fun exactParentHeightIsHonored() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scroll = BillReviewOverlayScrollView(context) { }.apply {
            addView(BillReviewOverlayPanel.create(context, draft()).root)
        }
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY)
        )
        assertEquals(180, scroll.measuredHeight)
    }

    @Test
    fun contentAndEditableFieldsFitCommonWindowWidthsAndLargeText() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        for (widthDp in listOf(400, 610, 900)) {
            for (fontScale in listOf(1f, 1.5f)) {
                val configuration = Configuration(base.resources.configuration).apply {
                    screenWidthDp = widthDp
                    this.fontScale = fontScale
                }
                val context = base.createConfigurationContext(configuration)
                val panel = BillReviewOverlayPanel.create(context, draft())
                val widthPx = (widthDp * context.resources.displayMetrics.density).toInt()
                panel.root.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                panel.root.layout(0, 0, panel.root.measuredWidth, panel.root.measuredHeight)
                assertEquals(widthPx, panel.root.measuredWidth)
                assertTrue(panel.root.measuredHeight > 0)
                assertEquals("原始商户", panel.controls.title.text.toString())
                assertEquals("12.00", panel.controls.amount.text.toString())
                assertEquals("测试分类", panel.controls.category.selectedItem.toString())
                assertEquals("原始备注", panel.controls.note.text.toString())
                assertEquals("稍后", panel.controls.later.text.toString())
                assertEquals("确认入账", panel.controls.confirm.text.toString())
                val header = panel.root.getChildAt(1) as LinearLayout
                assertEquals("阿喵记账", (header.getChildAt(0) as TextView).text.toString())
                val firstRow = panel.root.getChildAt(2) as LinearLayout
                val secondRow = panel.root.getChildAt(3) as LinearLayout
                for (column in 0..1) {
                    assertEquals(firstRow.getChildAt(column).left, secondRow.getChildAt(column).left)
                    assertEquals(firstRow.getChildAt(column).right, secondRow.getChildAt(column).right)
                    assertEquals(firstRow.getChildAt(0).height, firstRow.getChildAt(1).height)
                    assertEquals(firstRow.getChildAt(column).height, secondRow.getChildAt(column).height)
                }
                assertTrue(panel.controls.title.height >= 48 * context.resources.displayMetrics.density)
                assertTrue(panel.controls.note.height >= 48 * context.resources.displayMetrics.density)
                assertEquals("商户", ((firstRow.getChildAt(0) as LinearLayout).getChildAt(0) as TextView).text)
                assertEquals("金额", ((firstRow.getChildAt(1) as LinearLayout).getChildAt(0) as TextView).text)
                assertEquals("备注", ((secondRow.getChildAt(0) as LinearLayout).getChildAt(0) as TextView).text)
                assertEquals("分类", ((secondRow.getChildAt(1) as LinearLayout).getChildAt(0) as TextView).text)
                assertEquals(View.GONE, panel.controls.error.visibility)
                savePreview(panel.root, "overlay-$widthDp-$fontScale.png")
            }
        }
    }

    @Test
    fun editsAndCategorySelectionRemainAvailableInCompactFields() {
        val panel = BillReviewOverlayPanel.create(ApplicationProvider.getApplicationContext(), draft())
        panel.controls.title.setText("修改后的商户名称很长仍应保留完整内容")
        panel.controls.amount.setText("6.60")
        panel.controls.note.setText("午餐备注")
        panel.controls.category.setSelection(0)
        assertEquals("修改后的商户名称很长仍应保留完整内容", panel.controls.title.text.toString())
        assertEquals("6.60", panel.controls.amount.text.toString())
        assertEquals("午餐备注", panel.controls.note.text.toString())
        assertEquals("未分类", panel.controls.category.selectedItem)
        panel.controls.category.setSelection(1)
        assertEquals("测试分类", panel.controls.category.selectedItem)
        var closed = false
        panel.controls.close.setOnClickListener { closed = true }
        panel.controls.close.performClick()
        assertTrue(closed)
    }

    private fun savePreview(view: View, name: String) {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .first { it.resolve("settings.gradle.kts").exists() }
        val directory = root.resolve("apps/android/build/outputs/overlay-preview").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        directory.resolve(name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun draft(): BillReviewDraft {
        val entry = PendingEntry(
            id = "panel-1",
            source = PaymentSource.WECHAT,
            captureReason = CaptureReason.ACCESSIBILITY_AUTO,
            confidence = ConfidenceState.NEEDS_REVIEW,
            transactionKind = TransactionKind.EXPENSE,
            amountMinor = 1200L,
            currency = "CNY",
            merchantTitle = "原始商户",
            transactionTimeEpochMillis = 1_780_000_000_000L,
            capturedAtEpochMillis = 1_780_000_000_000L,
            suggestedCategoryId = "test-category",
            fundingAccountId = null,
            fundingAccountLabel = null,
            note = "原始备注",
            evidenceSummary = null,
            parsedFieldsText = null,
            suggestedCategoryLabel = "测试分类"
        )
        return BillReviewDraft(
            entry = entry,
            ledgerBookId = "book-1",
            ledgerBookName = "日常账本",
            categories = listOf(Category("test-category", "测试分类", null, 0, false, 0L)),
            defaultFundingAccountId = null,
            defaultFundingAccountLabel = "",
            amountText = "12.00",
            title = "原始商户",
            categoryId = "test-category",
            note = "原始备注"
        )
    }
}
