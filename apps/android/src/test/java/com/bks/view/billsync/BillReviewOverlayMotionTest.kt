package com.bks.view.billsync

import android.app.Activity
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BillReviewOverlayMotionTest {
    @Test
    fun disabledAnimationsShowAndCloseImmediately() {
        val view = View(ApplicationProvider.getApplicationContext())
        val motion = BillReviewOverlayMotion { false }
        motion.enter(view)
        assertEquals(1f, view.alpha)
        assertEquals(0f, view.translationY)
        var finished = false
        motion.exit(view) { finished = true }
        assertTrue(finished)
    }

    @Test
    fun cancellationBeforeLayoutDoesNotReviveRemovedSheet() {
        val view = View(ApplicationProvider.getApplicationContext())
        val motion = BillReviewOverlayMotion { true }
        motion.enter(view)
        motion.cancel(view)
        view.layout(0, 0, 400, 300)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(0f, view.translationY)
        assertEquals(1f, view.alpha)
    }

    @Test
    fun slideInCompletesAndCancelledExitDoesNotAdvanceQueue() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val view = View(controller.get())
            controller.get().setContentView(view)
            view.layout(0, 0, 400, 300)
            val motion = BillReviewOverlayMotion { true }
            motion.enter(view)
            assertTrue(view.translationY > 0f)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            assertEquals(0f, view.translationY)
            var completions = 0
            motion.exit(view) { completions++ }
            motion.cancel(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            assertEquals(0, completions)
            motion.exit(view) { completions++ }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            assertEquals(1, completions)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
