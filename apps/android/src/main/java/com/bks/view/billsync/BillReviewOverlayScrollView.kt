package com.bks.view.billsync

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.ScrollView

/** Bounds the sheet by both the screen and the space remaining above the IME. */
internal class BillReviewOverlayScrollView(context: Context, private val onBack: () -> Unit) : ScrollView(context) {
    var interactionBlocked = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        interactionBlocked || super.dispatchTouchEvent(event)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val screenLimit = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val boundedSpec = when (mode) {
            MeasureSpec.EXACTLY -> heightMeasureSpec
            MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(
                minOf(screenLimit, MeasureSpec.getSize(heightMeasureSpec)), MeasureSpec.AT_MOST
            )
            else -> MeasureSpec.makeMeasureSpec(screenLimit, MeasureSpec.AT_MOST)
        }
        super.onMeasure(widthMeasureSpec, boundedSpec)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (interactionBlocked) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
