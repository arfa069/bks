package com.bks.view.billsync

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.bks.R
import com.bks.viewmodel.billsync.BillReviewDraft

internal data class OverlayControls(
    val title: EditText,
    val amount: EditText,
    val category: Spinner,
    val note: EditText,
    val error: TextView,
    val later: Button,
    val confirm: Button,
    val close: Button
)

internal data class BillReviewOverlayPanel(val root: LinearLayout, val controls: OverlayControls) {
    companion object {
        fun create(context: Context, draft: BillReviewDraft): BillReviewOverlayPanel =
            OverlayPanelBuilder(context).create(draft)
    }
}

private class OverlayPanelBuilder(private val context: Context) {
    private val style = BillReviewOverlayStyle(context)

    fun create(draft: BillReviewDraft): BillReviewOverlayPanel {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(16))
            background = style.rounded(style.surface, 20)
            isFocusableInTouchMode = true
        }
        content.addView(View(context).apply {
            background = style.rounded(style.outline, 3)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(style.dp(32), style.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val close = addHeader(content)
        val title = style.editor("商户", draft.title)
        val amount = style.editor("金额", draft.amountText).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(style.primary)
            textSize = 22f
        }
        val amountRow = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(style.text("¥", 20f, style.primary))
            addView(amount, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val note = style.editor("备注", draft.note).apply { hint = "添加备注" }
        val category = style.category(draft.categories.map { it.name }, draft.categories.indexOfFirst {
            it.id == draft.categoryId
        } + 1)
        addRow(content, style.field("商户", title), style.field("金额", amountRow))
        addRow(content, style.field("备注", note), style.field("分类", category))
        content.addView(style.text(
            "入账：${draft.ledgerBookName} · ${draft.defaultFundingAccountLabel.ifBlank { "未指定资金账户" }}",
            12f, style.muted
        ), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = style.dp(12)
            bottomMargin = style.dp(12)
        })
        val error = style.text("", 13f, style.error).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(error)
        val later = style.button("稍后", primary = false)
        val confirm = style.button("确认入账", primary = true)
        val actions = LinearLayout(context).apply {
            addView(later, LinearLayout.LayoutParams(0, -2, 2f))
            addView(confirm, LinearLayout.LayoutParams(0, -2, 3f).apply { marginStart = style.dp(10) })
        }
        content.addView(actions)
        return BillReviewOverlayPanel(content, OverlayControls(title, amount, category, note, error, later, confirm, close))
    }

    private fun addHeader(content: LinearLayout): Button {
        val close = style.button("×", primary = false).apply {
            contentDescription = "关闭记账确认"
            background = style.ripple(style.surface)
            textSize = 28f
            setPadding(0, 0, 0, 0)
        }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(style.text("阿喵记账", 22f).apply {
                typeface = ResourcesCompat.getFont(context, R.font.xiaolai_regular)
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(close, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
        }
        content.addView(header, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = style.dp(4)
            bottomMargin = style.dp(8)
        })
        return close
    }

    private fun addRow(content: LinearLayout, left: View, right: View) {
        val row = LinearLayout(context).apply {
            isBaselineAligned = false
            addView(left, LinearLayout.LayoutParams(0, -1, 1f))
            addView(right, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = style.dp(10) })
        }
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })
    }
}
