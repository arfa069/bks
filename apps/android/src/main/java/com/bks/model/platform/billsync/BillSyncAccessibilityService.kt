package com.bks.model.platform.billsync

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.bks.model.platform.app.bksAppContainer
import com.ven.assists.service.AssistsService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class BillSyncAccessibilityService : AssistsService() {
    private val captureCoordinator by lazy { bksAppContainer.billSyncCaptureCoordinator }
    private var reviewOverlayHost: BillReviewOverlayHost? = null
    private val backfillScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val backfillOcr by lazy { BillBackfillOcr(this) }
    private val wechatBackfillWindowGate = WechatBackfillWindowGate()
    private val backfillRuntime by lazy {
        BillBackfillCaptureRuntime(
            coordinator = bksAppContainer.billBackfillCoordinator,
            scope = backfillScope,
            readPage = {
                val session = bksAppContainer.billBackfillCoordinator.state.value
                if (session.isRunning) readBackfillPage(
                    rootInActiveWindow, session.source, backfillOcr.screenReady(),
                    wechatBackfillWindowGate
                ) else null
            },
            recognizeScreenshot = backfillOcr::recognize
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        wechatBackfillWindowGate.reset()
        reviewOverlayHost = (application as com.bks.model.platform.app.BksApplication)
            .createReviewOverlayHost(this)
        captureCoordinator.setInsertedListener { entries -> reviewOverlayHost?.offer(entries) }
        captureCoordinator.setScreenshotRecognizer(backfillOcr::recognize, backfillOcr::screenReady)
        captureCoordinator.onServiceConnected()
        backfillRuntime.start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val callbackEnterAtEpochMillis = System.currentTimeMillis()
        val callbackEnterUptimeMillis = SystemClock.uptimeMillis()
        super.onAccessibilityEvent(event)
        wechatBackfillWindowGate.observe(event)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            reviewOverlayHost?.onWindowChanged(
                event.packageName?.toString(),
                event.className?.toString() == "com.bks.view.app.MainActivity"
            )
        }
        backfillRuntime.pageChanged()
        val superReturnUptimeMillis = SystemClock.uptimeMillis()
        captureCoordinator.onAccessibilityEvent(
            event = event,
            callbackTiming = BillSyncAccessibilityCallbackTiming(
                callbackEnterAtEpochMillis = callbackEnterAtEpochMillis,
                callbackEnterUptimeMillis = callbackEnterUptimeMillis,
                superReturnUptimeMillis = superReturnUptimeMillis
            )
        )
    }

    override fun onUnbind(intent: Intent?): Boolean {
        captureCoordinator.setScreenshotRecognizer(null)
        captureCoordinator.setInsertedListener { }
        reviewOverlayHost?.close()
        reviewOverlayHost = null
        backfillRuntime.stop()
        wechatBackfillWindowGate.reset()
        captureCoordinator.onUnbind()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        captureCoordinator.setScreenshotRecognizer(null)
        captureCoordinator.setInsertedListener { }
        reviewOverlayHost?.close()
        reviewOverlayHost = null
        backfillRuntime.stop()
        wechatBackfillWindowGate.reset()
        backfillScope.cancel()
        captureCoordinator.onServiceDestroyed()
        super.onDestroy()
    }
}
