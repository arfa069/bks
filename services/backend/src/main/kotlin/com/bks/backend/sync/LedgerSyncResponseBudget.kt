package com.bks.backend.sync

import com.bks.api.LedgerSyncPullResponseContract

internal fun boundedPullResponse(page: LedgerSyncPullPage, afterCursor: Long, conflictCursor: String?): LedgerSyncPullResponseContract {
    var records = page.records
    var conflicts = page.conflicts
    fun response() = LedgerSyncPullResponseContract(
        records, conflicts, records.lastOrNull()?.revision ?: afterCursor,
        page.hasMore || records.size < page.records.size || page.hasMoreConflicts || conflicts.size < page.conflicts.size,
        conflicts.lastOrNull()?.conflictId ?: conflictCursor,
        page.hasMoreConflicts || conflicts.size < page.conflicts.size
    )
    while (com.bks.api.LedgerSyncJsonContracts.encodePullResponse(response()).toByteArray(Charsets.UTF_8).size >
        com.bks.api.LEDGER_SYNC_MAX_RESPONSE_BYTES) {
        if (conflicts.isNotEmpty()) conflicts = conflicts.dropLast(1) else records = records.dropLast(1)
    }
    return response()
}
