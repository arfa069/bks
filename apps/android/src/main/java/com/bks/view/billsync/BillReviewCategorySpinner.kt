package com.bks.view.billsync

import android.content.Context
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.PopupWindow
import androidx.appcompat.widget.AppCompatSpinner
import com.bks.R

/** Keeps the category list above its field instead of using Spinner's automatic placement. */
internal class BillReviewCategorySpinner(context: Context) :
    AppCompatSpinner(ContextThemeWrapper(context, R.style.Theme_Bks_ReviewCategory)) {
    internal var categoryPopup: PopupWindow? = null
        private set

    override fun performClick(): Boolean {
        if (!isEnabled || categoryPopup != null) return true
        if (adapter == null || adapter.count == 0) return true
        val anchor = parent as? View ?: this
        if (!anchor.isAttachedToWindow || anchor.width == 0) return true
        val style = BillReviewOverlayStyle(context)
        val item = adapter.getDropDownView(0, null, this)
        item.measure(MeasureSpec.makeMeasureSpec(anchor.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val rowHeight = maxOf(style.dp(48), item.measuredHeight)
        val list = createList(rowHeight)
        val popup = PopupWindow(list, anchor.width, rowHeight * minOf(5, adapter.count), true).apply {
            setBackgroundDrawable(style.rounded(style.surface, border = true))
            elevation = style.dp(6).toFloat()
            isOutsideTouchable = true
            isClippingEnabled = true
            setIsLaidOutInScreen(true)
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            animationStyle = 0
        }
        categoryPopup = popup
        list.setOnItemClickListener { _, _, position, _ ->
            setSelection(position)
            popup.dismiss()
        }
        showAbove(anchor, popup, rowHeight)
        list.setSelection(selectedItemPosition.coerceAtLeast(0))
        return true
    }

    private fun createList(rowHeight: Int) = ListView(context).apply {
        divider = null
        dividerHeight = 0
        setPadding(0, 0, 0, 0)
        isVerticalScrollBarEnabled = true
        adapter = object : BaseAdapter() {
            override fun getCount(): Int = this@BillReviewCategorySpinner.adapter.count
            override fun getItem(position: Int): Any? = this@BillReviewCategorySpinner.adapter.getItem(position)
            override fun getItemId(position: Int): Long = this@BillReviewCategorySpinner.adapter.getItemId(position)
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                this@BillReviewCategorySpinner.adapter.getDropDownView(position, convertView, parent).apply {
                    layoutParams = AbsListView.LayoutParams(-1, rowHeight)
                }
        }
    }

    private fun showAbove(anchor: View, popup: PopupWindow, rowHeight: Int) {
        val gap = BillReviewOverlayStyle(context).dp(6)
        fun bounds(): Rect {
            val location = IntArray(2).also(anchor::getLocationOnScreen)
            val visibleFrame = Rect().also(anchor::getWindowVisibleDisplayFrame)
            return categoryMenuBounds(
                Rect(location[0], location[1], location[0] + anchor.width, location[1] + anchor.height),
                visibleFrame, rowHeight * minOf(5, adapter.count), gap
            )
        }
        var lastBounds = bounds()
        val observer = anchor.viewTreeObserver
        val listener = ViewTreeObserver.OnPreDrawListener {
            val next = bounds()
            if (!anchor.isShown || next.isEmpty) {
                popup.dismiss()
            } else if (next != lastBounds) {
                popup.update(next.left, next.top, next.width(), next.height())
                lastBounds = next
            }
            true
        }
        popup.setOnDismissListener {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            categoryPopup = null
        }
        if (lastBounds.isEmpty) {
            categoryPopup = null
            return
        }
        popup.width = lastBounds.width()
        popup.height = lastBounds.height()
        observer.addOnPreDrawListener(listener)
        if (runCatching {
            popup.showAtLocation(anchor, Gravity.TOP or Gravity.LEFT, lastBounds.left, lastBounds.top)
        }.isFailure) {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            categoryPopup = null
        }
    }

    override fun onDetachedFromWindow() {
        categoryPopup?.dismiss()
        super.onDetachedFromWindow()
    }
}

internal fun categoryMenuBounds(anchor: Rect, visibleFrame: Rect, menuHeight: Int, gap: Int): Rect {
    val bottom = anchor.top - gap
    val available = (bottom - visibleFrame.top).coerceAtLeast(0)
    val height = minOf(menuHeight, available)
    val width = minOf(anchor.width(), visibleFrame.width()).coerceAtLeast(0)
    val left = anchor.left.coerceIn(visibleFrame.left, (visibleFrame.right - width).coerceAtLeast(visibleFrame.left))
    return Rect(left, bottom - height, left + width, bottom)
}
