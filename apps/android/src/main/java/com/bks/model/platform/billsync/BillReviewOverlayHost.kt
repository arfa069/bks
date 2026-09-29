package com.bks.model.platform.billsync

import com.bks.model.domain.ledger.PendingEntry

/** UI implementation is supplied by the application's view composition root. */
interface BillReviewOverlayHost {
    fun offer(entries: List<PendingEntry>)
    fun onWindowChanged(packageName: String?, ownActivity: Boolean = false)
    fun close()
}
