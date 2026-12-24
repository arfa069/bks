package com.bks.backend.sync

import com.bks.api.LEDGER_SYNC_MAX_RESPONSE_BYTES
import com.bks.api.LedgerSyncJsonContracts
import com.bks.api.LedgerSyncPullResponseContract
import com.bks.api.LedgerSyncSnapshotResponseContract

internal fun boundedSnapshotResponse(
    page: StoredLedgerSyncSnapshotPage,
    offset: Int,
    limit: Int
): LedgerSyncSnapshotResponseContract {
    fun envelope(count: Int) = LedgerSyncSnapshotResponseContract(
        records = emptyList(),
        nextOffset = (offset + count).takeIf { page.records.size > count },
        currentCursor = page.cursor
    )
    val count = fittingPrefix(
        size = minOf(limit, page.records.size),
        elementBytes = { LedgerSyncJsonContracts.recordByteSize(page.records[it]) },
        envelopeJson = { LedgerSyncJsonContracts.encodeSnapshotResponse(envelope(it)) }
    )
    return envelope(count).copy(records = page.records.take(count))
}

internal fun boundedPullResponse(
    page: LedgerSyncPullPage,
    afterCursor: Long,
    conflictCursor: String?
): LedgerSyncPullResponseContract {
    val recordCount = page.records.size
    fun envelope(count: Int): LedgerSyncPullResponseContract {
        val records = minOf(count, recordCount)
        val conflicts = count - records
        val moreConflicts = page.hasMoreConflicts || conflicts < page.conflicts.size
        return LedgerSyncPullResponseContract(
            records = emptyList(),
            conflicts = emptyList(),
            nextCursor = page.records.getOrNull(records - 1)?.revision ?: afterCursor,
            hasMore = page.hasMore || records < recordCount || moreConflicts,
            nextConflictCursor = page.conflicts.getOrNull(conflicts - 1)?.conflictId ?: conflictCursor,
            hasMoreConflicts = moreConflicts
        )
    }
    val count = fittingPrefix(
        size = recordCount + page.conflicts.size,
        secondArrayStart = recordCount,
        elementBytes = { index ->
            if (index < recordCount) LedgerSyncJsonContracts.recordByteSize(page.records[index])
            else LedgerSyncJsonContracts.conflictByteSize(page.conflicts[index - recordCount])
        },
        envelopeJson = { LedgerSyncJsonContracts.encodePullResponse(envelope(it)) }
    )
    return envelope(count).copy(
        records = page.records.take(minOf(count, recordCount)),
        conflicts = page.conflicts.take((count - recordCount).coerceAtLeast(0))
    )
}

// Empty arrays already include the brackets. Only elements within the same compact
// JSON array need commas. Measure the actual cursor fields for each possible tail.
private inline fun fittingPrefix(
    size: Int,
    secondArrayStart: Int = size,
    elementBytes: (Int) -> Int,
    envelopeJson: (Int) -> String
): Int {
    val bytes = IntArray(size + 1)
    var count = 0
    while (count < size) {
        val comma = if (count == 0 || count == secondArrayStart) 0 else 1
        val next = bytes[count] + comma + elementBytes(count)
        if (next > LEDGER_SYNC_MAX_RESPONSE_BYTES) break
        bytes[++count] = next
    }
    while (bytes[count] + envelopeJson(count).toByteArray(Charsets.UTF_8).size > LEDGER_SYNC_MAX_RESPONSE_BYTES) {
        check(count > 0)
        count--
    }
    return count
}
