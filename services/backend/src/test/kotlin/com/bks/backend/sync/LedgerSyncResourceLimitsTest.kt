package com.bks.backend.sync

import com.bks.api.*
import com.bks.backend.account.AccountService
import com.bks.backend.account.JdbcAccountStore
import java.sql.DriverManager
import org.junit.Assert.*
import org.junit.Test

class LedgerSyncResourceLimitsTest {
    @Test
    fun paginatesConflictOnlyPagesAndRejectsIncompleteLegacyDownload() = forEachStore { store, accountId, service ->
        service.push(accountId, "device", listOf(book("initial", "book", "Original")))
        val results = service.push(accountId, "device", (1..8).map { book("candidate-$it", "book", "Candidate $it") })
            as LedgerSyncServiceResult.Success
        assertEquals(8, results.value.results.map { it.conflictId }.distinct().size)
        assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_CLIENT_UPGRADE_REQUIRED"), service.pull(accountId, "device", 1, 3))
        var cursor = ""
        val downloaded = mutableListOf<LedgerSyncConflictContract>()
        do {
            val page = (service.pull(accountId, "device", 1, 3, cursor) as LedgerSyncServiceResult.Success).value
            assertTrue(page.records.isEmpty())
            assertEquals(1L, page.nextCursor)
            assertTrue(LedgerSyncJsonContracts.encodePullResponse(page).toByteArray(Charsets.UTF_8).size <= LEDGER_SYNC_MAX_RESPONSE_BYTES)
            downloaded += page.conflicts
            cursor = requireNotNull(page.nextConflictCursor)
        } while (page.hasMore)
        assertEquals(8, downloaded.map { it.conflictId }.distinct().size)
        val first = downloaded.first()
        assertTrue(service.resolve(accountId, first.conflictId, first.canonicalVersion, LedgerSyncConflictChoiceContract.CANDIDATE) is LedgerSyncServiceResult.Success)
        assertEquals(7, store.pull(accountId, 1, 100, "").conflicts.size)
    }

    @Test
    fun equivalentStaleTombstonesShareConflictWithoutCopyingCanonical() = forEachStore { store, accountId, service ->
        service.push(accountId, "device", listOf(book("initial", "book", "Original")))
        val mutations = (1..100).map { LedgerSyncMutationContract("delete-$it", LedgerSyncEntityTypeContract.LEDGER_BOOK, "book", 0, true, null) }
        val pushed = (service.push(accountId, "device", mutations) as LedgerSyncServiceResult.Success).value
        assertEquals(1, pushed.results.map { it.conflictId }.distinct().size)
        assertEquals(1, store.pull(accountId, 1, 100, "").conflicts.size)
        assertEquals(pushed, (service.push(accountId, "device", mutations) as LedgerSyncServiceResult.Success).value)
        val rejected = service.push(accountId, "device", listOf(book("oversize", "book", "x".repeat(900 * 1024))))
        assertEquals(LedgerSyncServiceResult.InvalidRequest, rejected)
    }

    @Test
    fun conflictQuotaPreservesExistingCandidatesAndAllowsResolution() = forEachStore { store, accountId, service ->
        service.push(accountId, "device", listOf(book("initial", "book", "Original")))
        repeat(10) { batch ->
            assertTrue(service.push(accountId, "device", (1..100).map {
                val number = batch * 100 + it
                book("candidate-$number", "book", "Candidate $number")
            }) is LedgerSyncServiceResult.Success)
        }
        assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_CONFLICT_QUOTA_EXCEEDED"),
            service.push(accountId, "device", listOf(book("overflow", "book", "overflow"))))
        val first = store.pull(accountId, 1, 1, "").conflicts.single()
        service.resolve(accountId, first.conflictId, 1, LedgerSyncConflictChoiceContract.CANONICAL)
        assertTrue(service.push(accountId, "device", listOf(book("overflow", "book", "overflow"))) is LedgerSyncServiceResult.Success)
    }

    @Test
    fun snapshotAndPullHonorUtf8ResponseBudgetWithoutDroppingRecords() = forEachStore { _, accountId, service ->
        val mutations = (1..30).map { entry("entry-$it") }
        assertTrue(service.push(accountId, "device", mutations) is LedgerSyncServiceResult.Success)
        val first = (service.snapshot(accountId, 0, 100) as LedgerSyncServiceResult.Success).value
        assertTrue(first.records.size in 1..29)
        assertTrue(LedgerSyncJsonContracts.encodeSnapshotResponse(first).toByteArray(Charsets.UTF_8).size <= LEDGER_SYNC_MAX_RESPONSE_BYTES)
        val second = (service.snapshot(accountId, requireNotNull(first.nextOffset), 100, first.currentCursor) as LedgerSyncServiceResult.Success).value
        assertEquals(30, first.records.size + second.records.size)
        var cursor = 0L
        var downloaded = 0
        do {
            val page = (service.pull(accountId, "device", cursor, 100, "") as LedgerSyncServiceResult.Success).value
            assertTrue(LedgerSyncJsonContracts.encodePullResponse(page).toByteArray(Charsets.UTF_8).size <= LEDGER_SYNC_MAX_RESPONSE_BYTES)
            downloaded += page.records.size
            cursor = page.nextCursor
        } while (page.hasMore)
        assertEquals(30, downloaded)
    }

    @Test
    fun historicOversizePayloadFailsBeforeMaterializationAndLeavesStoredData() {
        val url = databaseUrl()
        val accounts = JdbcAccountStore(url)
        val account = requireNotNull(accounts.createAccountWithIdentifier("USERNAME", "legacyuser", "legacyuser", null, null, true, 0))
        val store = JdbcLedgerSyncStore(url)
        val service = LedgerSyncService(store, AccountService(store = accounts))
        service.push(account.accountId, "device", listOf(book("initial", "book", "Original")))
        val oversized = LedgerSyncJsonContracts.encodePayload(LedgerSyncEntityTypeContract.LEDGER_BOOK, LedgerSyncPayloadContract.LedgerBook("book", "x".repeat(900 * 1024), 0))
        DriverManager.getConnection(url).use { connection ->
            listOf("ledger_sync_records", "ledger_sync_changes").forEach { table ->
                connection.prepareStatement("UPDATE $table SET payload = ? WHERE account_id = ?").use {
                    it.setString(1, oversized); it.setLong(2, account.accountId); it.executeUpdate()
                }
            }
        }
        assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_STORED_PAYLOAD_TOO_LARGE"), service.pull(account.accountId, "device", 0, 100, ""))
        assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_STORED_PAYLOAD_TOO_LARGE"), service.snapshot(account.accountId, 0, 100))
        assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_STORED_PAYLOAD_TOO_LARGE"),
            service.push(account.accountId, "device", listOf(LedgerSyncMutationContract("delete", LedgerSyncEntityTypeContract.LEDGER_BOOK, "book", 0, true, null))))
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT OCTET_LENGTH(payload) FROM ledger_sync_records").use { rows ->
                    rows.next(); assertTrue(rows.getLong(1) > 900 * 1024)
                }
                statement.executeQuery("SELECT COUNT(*) FROM ledger_sync_conflicts").use { rows -> rows.next(); assertEquals(0, rows.getInt(1)) }
            }
        }
    }

    private fun forEachStore(test: (LedgerSyncStore, Long, LedgerSyncService) -> Unit) {
        val url = databaseUrl()
        val accounts = JdbcAccountStore(url)
        val account = requireNotNull(accounts.createAccountWithIdentifier("USERNAME", "resourceuser", "resourceuser", null, null, true, 0))
        listOf(InMemoryLedgerSyncStore(), JdbcLedgerSyncStore(url)).forEach { store ->
            test(store, account.accountId, LedgerSyncService(store, AccountService(store = accounts)))
        }
    }
    private fun book(mutationId: String, id: String, name: String) = LedgerSyncMutationContract(mutationId,
        LedgerSyncEntityTypeContract.LEDGER_BOOK, id, 0, false, LedgerSyncPayloadContract.LedgerBook(id, name, 0))
    private fun entry(id: String) = LedgerSyncMutationContract(id, LedgerSyncEntityTypeContract.LEDGER_ENTRY, id, 0, false,
        LedgerSyncPayloadContract.LedgerEntry(id, "book", null, null, "MANUAL", "EXPENSE", "EXPENSE", 1, "CNY",
            "商".repeat(4000), 0, null, null, null, 0, 0, null))
    private fun databaseUrl() = "jdbc:h2:mem:limits_${System.nanoTime()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
}
