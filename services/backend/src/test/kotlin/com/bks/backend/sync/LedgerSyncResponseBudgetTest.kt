package com.bks.backend.sync

import com.bks.api.LEDGER_SYNC_MAX_RESPONSE_BYTES
import com.bks.api.LedgerSyncConflictContract
import com.bks.api.LedgerSyncEntityTypeContract
import com.bks.api.LedgerSyncJsonContracts
import com.bks.api.LedgerSyncPayloadContract
import com.bks.api.LedgerSyncPullResponseContract
import com.bks.api.LedgerSyncRecordContract
import com.bks.api.LedgerSyncSnapshotResponseContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerSyncResponseBudgetTest {
    private val type = LedgerSyncEntityTypeContract.CATEGORIZATION_RULE

    private fun record(index: Int, padding: Int = 0) = LedgerSyncRecordContract(
        type, "id$index", 1, index.toLong(), false,
        LedgerSyncPayloadContract.CategorizationRule(
            "id$index", "账".repeat(3400), "\"\n😀" + "a".repeat(padding),
            "source", "EXPENSE", "category", 2, true, 0
        )
    )

    @Test
    fun snapshotAcceptsExactLimitAndTrimsOneByteOverWithCorrectOffset() {
        val records = (1..24).map { record(it) }
        fun size(rows: List<LedgerSyncRecordContract>) = LedgerSyncJsonContracts.encodeSnapshotResponse(
            LedgerSyncSnapshotResponseContract(rows, null, 123)
        ).toByteArray().size
        val padding = LEDGER_SYNC_MAX_RESPONSE_BYTES - size(records)
        val full = records.mapIndexed { i, _ -> record(i + 1, padding / 24 + if (i < padding % 24) 1 else 0) }
        assertEquals(LEDGER_SYNC_MAX_RESPONSE_BYTES, size(full))
        fun snapshot(rows: List<LedgerSyncRecordContract>) =
            boundedSnapshotResponse(StoredLedgerSyncSnapshotPage(rows, 123), 80, 24)
        assertEquals(LedgerSyncSnapshotResponseContract(full, null, 123), snapshot(full))
        val over = full.dropLast(1) + record(24, padding / 24 + 1)
        assertEquals(LEDGER_SYNC_MAX_RESPONSE_BYTES + 1, size(over))
        assertEquals(LedgerSyncSnapshotResponseContract(full.dropLast(1), 103, 123), snapshot(over))
    }

    @Test
    fun pullPreservesRecordsFirstAndUsesLastIncludedConflictCursor() {
        val conflicts = (1..16).map { i ->
            val row = record(i)
            LedgerSyncConflictContract("c$i", type, row.entityId, 1, false, row.payload, false, row.payload, 0)
        }
        for (n in listOf(0, 8, 25)) {
            val rows = (1..n).map { record(it) }
            val page = LedgerSyncPullPage(rows, conflicts, n.toLong(), false)
            val actual = boundedPullResponse(page, 0, "prior")
            fun response(count: Int): LedgerSyncPullResponseContract {
                val kept = rows.take(count)
                val included = conflicts.take(count - kept.size)
                return LedgerSyncPullResponseContract(
                    kept, included, kept.size.toLong(), true, included.lastOrNull()?.conflictId ?: "prior", true
                )
            }
            fun bytes(count: Int) = LedgerSyncJsonContracts.encodePullResponse(response(count)).toByteArray().size
            val count = actual.records.size + actual.conflicts.size
            assertEquals(response(count), actual)
            assertTrue(bytes(count) <= LEDGER_SYNC_MAX_RESPONSE_BYTES)
            assertTrue(bytes(count + 1) > LEDGER_SYNC_MAX_RESPONSE_BYTES)
        }
    }
}
