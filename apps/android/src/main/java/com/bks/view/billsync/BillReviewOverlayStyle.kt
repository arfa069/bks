package com.bks.view.billsync

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import com.bks.view.common.theme.BksColors

/** Native accessibility windows share the same palette as the Compose app. */
internal class BillReviewOverlayStyle(private val context: Context) {
    val surface = BksColors.surface.toArgb()
    val primary = BksColors.primary.toArgb()
    val muted = BksColors.onSurfaceVariant.toArgb()
    val outline = BksColors.outlineVariant.toArgb()
    val error = BksColors.error.toArgb()
    private val ink = BksColors.onSurface.toArgb()

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    fun rounded(color: Int, radius: Int = 12, border: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (border) setStroke(dp(1).coerceAtLeast(1), outline)
    }

    fun ripple(color: Int) = RippleDrawable(
        ColorStateList.valueOf(BksColors.primary.copy(alpha = 0.12f).toArgb()), rounded(color), null
    )

    fun text(value: String, size: Float, color: Int = ink) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        includeFontPadding = false
    }

    fun editor(label: String, value: String) = EditText(context).apply {
        contentDescription = label
        setText(value)
        textSize = 17f
        setTextColor(ink)
        setHintTextColor(muted)
        background = null
        setPadding(0, 0, 0, 0)
        minWidth = 0
        minimumWidth = 0
        setSingleLine(true)
        minHeight = dp(48)
        minimumHeight = dp(48)
        imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        includeFontPadding = false
        textCursorDrawable = rounded(primary, 1).apply { setSize(dp(2), dp(24)) }
    }

    fun field(label: String, child: View) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(2))
        background = rounded(surface, border = true)
        addView(text(label, 12f, muted))
        addView(child, LinearLayout.LayoutParams(-1, -2))
    }

    fun button(label: String, primary: Boolean) = Button(context).apply {
        text = label
        textSize = 16f
        isAllCaps = false
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setTextColor(if (primary) Color.WHITE else this@BillReviewOverlayStyle.primary)
        backgroundTintList = null
        background = ripple(if (primary) this@BillReviewOverlayStyle.primary else BksColors.primaryContainer.toArgb())
        stateListAnimator = null
        elevation = 0f
    }

    fun category(names: List<String>, selection: Int) = BillReviewCategorySpinner(context).apply {
        contentDescription = "分类"
        minimumHeight = dp(48)
        setPadding(0, 0, dp(20), 0)
        backgroundTintList = ColorStateList.valueOf(primary)
        adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, listOf("未分类") + names) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                item(position, dropdown = false)

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                item(position, dropdown = true)

            private fun item(position: Int, dropdown: Boolean) = text(getItem(position).orEmpty(), 17f).apply {
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(if (dropdown) dp(12) else 0, dp(4), dp(4), dp(4))
            }
        }
        setSelection(selection.coerceAtLeast(0))
    }
}
