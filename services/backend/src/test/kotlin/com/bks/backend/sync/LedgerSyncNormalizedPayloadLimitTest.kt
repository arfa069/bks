package com.bks.backend.sync

import com.bks.api.*
import com.bks.backend.account.*
import org.junit.Assert.*
import org.junit.Test

class LedgerSyncNormalizedPayloadLimitTest {
    @Test
    fun acknowledgedBatchRemainsIdempotentWhenLaterCanonicalMappingWouldExceedLimit() {
        val url = databaseUrl()
        val accounts = JdbcAccountStore(url)
        val account = requireNotNull(accounts.createAccountWithIdentifier("USERNAME", "retryuser", "retryuser", null, null, true, 0))
        listOf(InMemoryLedgerSyncStore(), JdbcLedgerSyncStore(url)).forEach { store ->
            val service = LedgerSyncService(store, AccountService(store = accounts))
            val batch = aliasMutations() + nearLimitEntry()
            val acknowledged = (service.push(account.accountId, "device", batch) as LedgerSyncServiceResult.Success).value.results
            val renamed = batch.first().copy(mutationId = "rename-category", baseVersion = 1,
                payload = (batch.first().payload as LedgerSyncPayloadContract.Category).copy(name = "Renamed"))
            val renameResult = (service.push(account.accountId, "device", listOf(renamed)) as LedgerSyncServiceResult.Success).value
            assertTrue(renameResult.results.all { it.accepted })
            val canonicalResult = (service.push(account.accountId, "device", listOf(canonicalMutations().first())) as LedgerSyncServiceResult.Success).value
            assertTrue(canonicalResult.results.all { it.accepted })
            val cursor = store.currentCursor(account.accountId)
            val retried = service.push(account.accountId, "device", batch)
            assertTrue("Existing idempotent ACK must survive canonical changes", retried is LedgerSyncServiceResult.Success)
            assertEquals(acknowledged, (retried as LedgerSyncServiceResult.Success).value.results)
            assertEquals(cursor, store.currentCursor(account.accountId))
            assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_PAYLOAD_TOO_LARGE"),
                service.push(account.accountId, "device", batch.map { it.copy(mutationId = "new-${it.mutationId}") }))
            assertEquals(cursor, store.currentCursor(account.accountId))
            assertEquals(4, store.recordCount(account.accountId))
            assertTrue(store.pull(account.accountId, cursor, 100, "").conflicts.isEmpty())
        }
    }

    @Test
    fun oversizedFinalNormalizationRollsBackEntireBatchAndNormalMappingStillSucceeds() {
        val url = databaseUrl()
        val accounts = JdbcAccountStore(url)
        val account = requireNotNull(accounts.createAccountWithIdentifier("USERNAME", "normalizeuser", "normalizeuser", null, null, true, 0))
        listOf(InMemoryLedgerSyncStore(), JdbcLedgerSyncStore(url)).forEach { store ->
            val service = LedgerSyncService(store, AccountService(store = accounts))
            assertTrue(service.push(account.accountId, "device", canonicalMutations()) is LedgerSyncServiceResult.Success)
            val cursor = store.currentCursor(account.accountId)
            val entry = nearLimitEntry()
            val batch = listOf(LedgerSyncMutationContract("side", LedgerSyncEntityTypeContract.LEDGER_BOOK, "side", 0, false,
                LedgerSyncPayloadContract.LedgerBook("side", "Side", 0))) + aliasMutations() + entry
            assertTrue(batch.all { it.isValid() })
            assertEquals(LedgerSyncServiceResult.ResourceLimited("SYNC_PAYLOAD_TOO_LARGE"), service.push(account.accountId, "device", batch))
            assertEquals(cursor, store.currentCursor(account.accountId))
            assertEquals(2, store.recordCount(account.accountId))
            val safe = entry.copy(payload = (entry.payload as LedgerSyncPayloadContract.LedgerEntry).copy(note = "safe"))
            assertTrue(service.push(account.accountId, "device", batch.dropLast(1) + safe) is LedgerSyncServiceResult.Success)
            val stored = store.snapshot(account.accountId, 0, 100).single { it.entityType == LedgerSyncEntityTypeContract.LEDGER_ENTRY }
            assertCanonicalReferences(stored.payload as LedgerSyncPayloadContract.LedgerEntry)
            assertEquals(4, store.recordCount(account.accountId))
        }
    }

    @Test
    fun oversizedMergeRemappingRollsBackAccountTransferAndTicketRemainsUsableAfterRepair() {
        val url = databaseUrl()
        val accounts = JdbcAccountStore(url)
        val password = PasswordHash.create("Password123!")
        val source = requireNotNull(accounts.createAccountWithIdentifier("EMAIL", "merge-limit@example.test", "merge-limit@example.test", password.salt, password.hash, true, 0))
        val target = requireNotNull(accounts.createAccountWithIdentifier("USERNAME", "merge-limit-target", "merge-limit-target", null, null, true, 0))
        accounts.createSession(StoredSession(hashToken("merge-token"), target.accountId, issuedAtMillis = 0))
        val accountService = AccountService(store = accounts, clock = MutableClock(0))
        val store = JdbcLedgerSyncStore(url)
        val service = LedgerSyncService(store, accountService)
        service.push(target.accountId, "device", canonicalMutations())
        val entry = nearLimitEntry()
        assertTrue(service.push(source.accountId, "device", aliasMutations() + entry) is LedgerSyncServiceResult.Success)
        val preview = (accountService.prepareMergeWithIdentifierPassword("merge-token", "merge-limit@example.test", "Password123!") as AccountResult.Success).value
        val sourceCursor = store.currentCursor(source.accountId)
        val targetCursor = store.currentCursor(target.accountId)
        assertEquals(AccountError.SYNC_DATA_LIMIT_EXCEEDED, accountService.confirmMerge("merge-token", preview.mergeTicket, "MERGE_ACCOUNT").error)
        assertNotNull(accounts.findAccount(source.accountId))
        assertNull(accounts.findPasswordCredentialByAccountId(target.accountId))
        assertEquals(source.accountId, accounts.findAccountByIdentifier("EMAIL", "merge-limit@example.test")?.accountId)
        assertEquals(sourceCursor, store.currentCursor(source.accountId))
        assertEquals(targetCursor, store.currentCursor(target.accountId))
        assertEquals(3, store.recordCount(source.accountId))
        assertEquals(2, store.recordCount(target.accountId))
        val safe = entry.copy(mutationId = "entry-repair", baseVersion = 1,
            payload = (entry.payload as LedgerSyncPayloadContract.LedgerEntry).copy(note = "safe"))
        assertTrue(service.push(source.accountId, "device", listOf(safe)) is LedgerSyncServiceResult.Success)
        assertTrue(accountService.confirmMerge("merge-token", preview.mergeTicket, "MERGE_ACCOUNT") is AccountResult.Success)
        assertNull(accounts.findAccount(source.accountId))
        val stored = store.snapshot(target.accountId, 0, 100).single { it.entityType == LedgerSyncEntityTypeContract.LEDGER_ENTRY }
        assertCanonicalReferences(stored.payload as LedgerSyncPayloadContract.LedgerEntry)
    }

    private fun canonicalMutations() = metadataMutations(CATEGORY_ID, FUNDING_ID, "canonical")
    private fun aliasMutations() = metadataMutations("c", "f", "alias")
    private fun metadataMutations(categoryId: String, fundingId: String, prefix: String) = listOf(
        LedgerSyncMutationContract("$prefix-category", LedgerSyncEntityTypeContract.CATEGORY, categoryId, 0, false,
            LedgerSyncPayloadContract.Category(categoryId, "Category", "EXPENSE", 0, false, 0)),
        LedgerSyncMutationContract("$prefix-funding", LedgerSyncEntityTypeContract.FUNDING_ACCOUNT, fundingId, 0, false,
            LedgerSyncPayloadContract.FundingAccount(fundingId, "COMMON", null, "Wallet", 0))
    )

    private fun nearLimitEntry(): LedgerSyncMutationContract {
        val payload = LedgerSyncPayloadContract.LedgerEntry("entry", "book", null, null, "MANUAL", "EXPENSE", "EXPENSE", 1, "CNY",
            "商".repeat(4000), 0, "c", "f", "", 0, 0, null)
        val overhead = LedgerSyncJsonContracts.encodePayload(LedgerSyncEntityTypeContract.LEDGER_ENTRY, payload).toByteArray(Charsets.UTF_8).size
        val filled = payload.copy(note = "n".repeat(LEDGER_SYNC_MAX_ENTITY_BYTES - overhead - 16))
        assertTrue(requireNotNull(filled.note).length <= 4096)
        return LedgerSyncMutationContract("entry", LedgerSyncEntityTypeContract.LEDGER_ENTRY, "entry", 0, false, filled)
    }

    private fun assertCanonicalReferences(payload: LedgerSyncPayloadContract.LedgerEntry) {
        assertEquals(CATEGORY_ID, payload.categoryId)
        assertEquals(FUNDING_ID, payload.fundingAccountSyncId)
        assertTrue(payload.fitsSyncPayload(LedgerSyncEntityTypeContract.LEDGER_ENTRY))
    }
    private fun databaseUrl() = "jdbc:h2:mem:normalized_limits_${System.nanoTime()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

    companion object {
        private val CATEGORY_ID = "c".repeat(128)
        private val FUNDING_ID = "f".repeat(128)
    }
}
