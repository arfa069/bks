package com.bks.backend.sync

import com.bks.api.LEDGER_SYNC_MAX_ENTITY_BYTES
import com.bks.api.LedgerSyncEntityTypeContract
import com.bks.api.LedgerSyncJsonContracts
import com.bks.api.LedgerSyncPayloadContract
import java.sql.ResultSet
import java.sql.Connection

internal const val MAX_SYNC_PENDING_CONFLICTS = 1000
internal const val MAX_SYNC_PENDING_CONFLICT_BYTES = 8 * 1024 * 1024
internal class SyncResourceLimitException(val errorCode: String) : RuntimeException(errorCode)

internal fun checkSyncPayloadSize(encoded: String?) {
    if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > LEDGER_SYNC_MAX_ENTITY_BYTES) {
        throw SyncResourceLimitException("SYNC_PAYLOAD_TOO_LARGE")
    }
}

internal fun ResultSet.readSyncPayload(column: String): String? {
    if (getLong("${column}_bytes") > LEDGER_SYNC_MAX_ENTITY_BYTES) {
        throw SyncResourceLimitException("SYNC_STORED_PAYLOAD_TOO_LARGE")
    }
    return getCharacterStream(column)?.use { reader ->
        val text = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val read = reader.read(buffer, 0, minOf(buffer.size, LEDGER_SYNC_MAX_ENTITY_BYTES - text.length + 1))
            if (read < 0) break
            text.append(buffer, 0, read)
            enforcePayloadSize(text.length)
        }
        text.toString().also {
            enforcePayloadSize(it.toByteArray(Charsets.UTF_8).size)
        }
    }
}

private fun enforcePayloadSize(bytes: Int) {
    if (bytes > LEDGER_SYNC_MAX_ENTITY_BYTES) throw SyncResourceLimitException("SYNC_STORED_PAYLOAD_TOO_LARGE")
}

internal fun checkSyncConflictQuota(
    connection: Connection, accountId: Long, otherAccountId: Long = accountId,
    extraCount: Int = 0, extraBytes: Long = 0
) {
    connection.prepareStatement(
        "SELECT COUNT(*), COALESCE(SUM(OCTET_LENGTH(COALESCE(candidate_payload, '')) + " +
            "OCTET_LENGTH(COALESCE(canonical_payload, '')) + 512), 0) " +
            "FROM ledger_sync_conflicts WHERE account_id IN (?, ?) AND resolved = FALSE"
    ).use {
        it.setLong(1, accountId); it.setLong(2, otherAccountId)
        it.executeQuery().use { rows ->
            rows.next()
            if (rows.getLong(1) + extraCount > MAX_SYNC_PENDING_CONFLICTS ||
                rows.getLong(2) + extraBytes > MAX_SYNC_PENDING_CONFLICT_BYTES) {
                throw SyncResourceLimitException("SYNC_CONFLICT_QUOTA_EXCEEDED")
            }
        }
    }
}

internal fun LedgerSyncPayloadContract.fitsSyncPayload(type: LedgerSyncEntityTypeContract): Boolean =
    LedgerSyncJsonContracts.encodePayload(type, this).toByteArray(Charsets.UTF_8).size <= LEDGER_SYNC_MAX_ENTITY_BYTES
