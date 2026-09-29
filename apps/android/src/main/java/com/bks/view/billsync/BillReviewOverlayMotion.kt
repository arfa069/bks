package com.bks.view.billsync

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.core.view.doOnLayout

/** Cancelling a dismissed window also invalidates its queued layout/end callbacks. */
internal class BillReviewOverlayMotion(
    private val animationsEnabled: () -> Boolean = ValueAnimator::areAnimatorsEnabled
) {
    private var generation = 0

    fun enter(view: View) {
        cancel(view)
        if (!animationsEnabled()) return
        val expected = generation
        view.alpha = 0f
        view.doOnLayout {
            if (generation != expected) return@doOnLayout
            view.translationY = view.height.toFloat()
            view.alpha = 1f
            view.animate().translationY(0f).setDuration(250L)
                .setInterpolator(DecelerateInterpolator()).start()
        }
    }

    fun exit(view: View, onFinished: () -> Unit) {
        generation += 1
        val expected = generation
        view.animate().withEndAction(null).cancel()
        if (!animationsEnabled() || view.height == 0) {
            onFinished()
            return
        }
        view.animate().translationY(view.height.toFloat()).setDuration(180L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { if (generation == expected) onFinished() }.start()
    }

    fun cancel(view: View) {
        generation += 1
        view.animate().withEndAction(null).cancel()
        view.translationY = 0f
        view.alpha = 1f
    }
}
