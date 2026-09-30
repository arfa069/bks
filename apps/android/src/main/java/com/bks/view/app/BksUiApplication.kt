package com.bks.view.app

import com.bks.model.platform.app.BksApplication
import com.bks.model.platform.billsync.BillReviewOverlayHost
import com.bks.model.platform.billsync.BillSyncAccessibilityService
import com.bks.view.billsync.AndroidBillReviewOverlayHost

class BksUiApplication : BksApplication() {
    override fun createReviewOverlayHost(service: BillSyncAccessibilityService): BillReviewOverlayHost =
        AndroidBillReviewOverlayHost(
            service = service,
            reviewQueueRepository = appContainer.reviewQueuePersistence,
            ledgerRepository = appContainer.ledgerRepository,
            enabled = appContainer.preferencesRepository.userPreferences,
            overlayEnabled = appContainer.confirmationOverlayPreferences.enabled,
            diagnosticRecorder = appContainer.diagnosticLogs
        )
}
