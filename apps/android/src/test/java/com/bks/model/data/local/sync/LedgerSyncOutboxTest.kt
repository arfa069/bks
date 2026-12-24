package com.bks.model.data.local.sync

import com.bks.model.data.local.database.FundingAccountDao
import com.bks.model.data.local.database.LedgerBookDao
import com.bks.model.data.local.database.LedgerSyncDao
import com.bks.model.data.local.sync.LedgerSyncLocalStore
import com.bks.model.data.remote.sync.entityType
import com.bks.model.domain.ledger.Category
import com.bks.viewmodel.ledger.label
import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bks.model.domain.sync.LedgerSyncEntityType
import com.bks.model.domain.sync.LedgerSyncMutationResult
import com.bks.model.domain.sync.LedgerSyncPayload
import com.bks.model.domain.sync.LedgerSyncRecord
import com.bks.model.domain.sync.LedgerSyncConflict
import com.bks.model.domain.sync.LedgerSyncConflictChoice
import com.bks.model.data.local.database.AccountSyncMetadataEntity
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.data.local.database.CategoryEntity
import com.bks.model.data.local.database.FundingAccountEntity
import com.bks.model.domain.ledger.FundingAccountSourceScope
import com.bks.model.data.local.database.LedgerBookEntity
import com.bks.model.data.local.ledger.TestLedgerRepository
import com.bks.model.data.local.sync.LocalSyncMutationRecorder
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.domain.ledger.TransactionKind
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerSyncOutboxTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var database: BksDatabase
    private lateinit var store: LedgerSyncLocalStore
    private var nextId = 0

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            BksDatabase::class.java
        ).allowMainThreadQueries().build()
        store = LedgerSyncLocalStore(
            database = database,
            clock = { NOW },
            idGenerator = { "sync-${++nextId}" }
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun enablingBackfillsFundingSyncIdBeforeOutboxBootstrap() = runBlocking {
        database.ledgerBookDao().insert(localBook())
        database.fundingAccountDao().insertIgnore(
            FundingAccountEntity(
                sourceScope = FundingAccountSourceScope.WECHAT,
                paymentSource = PaymentSource.WECHAT,
                label = "零钱",
                createdAtEpochMillis = NOW
            )
        )

        store.enable("profile-a")

        assertEquals("sync-1", database.fundingAccountDao().getAllFundingAccounts().single().syncId)
        assertEquals(0, store.pendingMutationCount())

        store.reconcile()

        val mutations = store.listMutations(100)
        assertEquals(
            setOf(LedgerSyncEntityType.FUNDING_ACCOUNT, LedgerSyncEntityType.LEDGER_BOOK),
            mutations.map { it.entityType }.toSet()
        )
        assertTrue(mutations.all { it.baseVersion == 0L })
    }

    @Test
    fun repeatedReconciliationKeepsPendingMutationsAndOnlyDeletesMissingUnblockedRows() = runBlocking {
        store.enable("profile-a")
        database.ledgerBookDao().insert(localBook())
        val dao = database.ledgerSyncDao()
        val missing = AccountSyncMetadataEntity("LEDGER_BOOK", "missing", 5, null, false)
        dao.upsertMetadata(missing)
        dao.upsertMetadata(missing.copy(entityId = "blocked", blockedByConflict = true))
        dao.upsertMetadata(missing.copy(entityId = "deleted", deleted = true))
        dao.upsertMetadata(missing.copy(entityType = "CATEGORY", entityId = localBook().id))
        store.reconcile()
        val first = store.listMutations(100)
        assertEquals(3, first.size)
        assertEquals(setOf("missing", localBook().id), first.filter { it.deleted }.map { it.entityId }.toSet())
        assertEquals(5L, first.single { it.entityId == "missing" }.baseVersion)
        assertEquals(LedgerSyncEntityType.LEDGER_BOOK, first.single { !it.deleted }.entityType)
        store.reconcile()
        assertEquals(first, store.listMutations(100))
    }

    @Test
    fun repeatedLocalEditKeepsOriginalMutationForIdempotentRetry() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "mutation-stable" }
        val first = CategoryEntity("food", "餐饮", TransactionKind.EXPENSE, 1, true, NOW)
        val latest = first.copy(sortOrder = 9)

        recorder.record(first)
        recorder.record(latest)

        val mutation = store.listMutations(100).single()
        assertEquals("mutation-stable", mutation.mutationId)
        assertEquals(1, (mutation.payload as LedgerSyncPayload.Category).sortOrder)
        assertTrue(database.ledgerSyncDao().getOutbox("mutation-stable")!!.hasNewerLocalChange)
    }

    @Test
    fun reseedingUnchangedSyncedSystemCategoriesDoesNotQueueMutations() = runBlocking {
        val repository = TestLedgerRepository(
            database = database,
            clock = { NOW },
            idGenerator = { "repository-${++nextId}" }
        )
        repository.seedSystemCategories()
        store.enable("profile-a")
        store.reconcile()
        val initialMutations = store.listMutations(100)
        assertEquals(49, initialMutations.size)
        assertTrue(initialMutations.all { it.entityType == LedgerSyncEntityType.CATEGORY })
        store.applyPushResults(
            initialMutations.mapIndexed { index, mutation ->
                LedgerSyncMutationResult(
                    mutationId = mutation.mutationId,
                    accepted = true,
                    version = 1,
                    revision = index + 1L,
                    conflictId = null
                )
            }
        )

        repository.seedSystemCategories()

        assertEquals(0, store.pendingMutationCount())
    }

    @Test
    fun acceptedPushRemovesOutboxAndPersistsServerVersion() = runBlocking {
        database.ledgerBookDao().insert(localBook())
        store.enable("profile-a")
        store.reconcile()
        val mutation = store.listMutations(100).single()

        store.applyPushResults(
            listOf(
                LedgerSyncMutationResult(
                    mutationId = mutation.mutationId,
                    accepted = true,
                    version = 3,
                    revision = 7,
                    conflictId = null
                )
            )
        )

        assertEquals(0, store.pendingMutationCount())
        val metadata = database.ledgerSyncDao().getMetadata("LEDGER_BOOK", "book-local")
        assertEquals(3L, metadata?.serverVersion)
        assertFalse(metadata?.blockedByConflict ?: true)
    }

    @Test
    fun acceptedInFlightEditQueuesLatestPayloadWithAcknowledgedBaseVersion() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "edit-${++nextId}" }
        val first = CategoryEntity("food", "餐饮", TransactionKind.EXPENSE, 1, true, NOW)
        database.categoryDao().upsert(first)
        recorder.record(first)
        val sent = store.listMutations(1).single()
        val latest = first.copy(sortOrder = 9)
        database.categoryDao().upsert(latest)
        recorder.record(latest)

        assertEquals(sent, store.listMutations(1).single())
        store.applyPushResults(listOf(accepted(sent.mutationId, 1)))
        store.reconcile()

        val next = store.listMutations(1).single()
        assertTrue(next.mutationId != sent.mutationId)
        assertEquals(1L, next.baseVersion)
        assertEquals(9, (next.payload as LedgerSyncPayload.Category).sortOrder)
        assertEquals(1, (com.bks.api.LedgerSyncJsonContracts.parsePayload(
            com.bks.api.LedgerSyncEntityTypeContract.CATEGORY,
            database.ledgerSyncDao().getMetadata("CATEGORY", "food")!!.syncedPayload!!
        ) as com.bks.api.LedgerSyncPayloadContract.Category).sortOrder)
    }

    @Test
    fun failedRequestRetryKeepsOriginalIdAndDeletionAfterAcceptance() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "retry-${++nextId}" }
        val first = CategoryEntity("food", "餐饮", TransactionKind.EXPENSE, 1, true, NOW)
        database.categoryDao().upsert(first)
        recorder.record(first)
        val original = store.listMutations(1).single()
        database.categoryDao().upsert(first.copy(sortOrder = 5))
        recorder.record(first.copy(sortOrder = 5))
        assertEquals(original, store.listMutations(1).single())

        store.applyPushResults(listOf(accepted(original.mutationId, 1)))
        store.reconcile()
        val edited = store.listMutations(1).single()
        assertEquals(5, (edited.payload as LedgerSyncPayload.Category).sortOrder)
        database.categoryDao().deleteById("food")
        recorder.recordDelete(com.bks.api.LedgerSyncEntityTypeContract.CATEGORY, "food")
        assertEquals(edited.mutationId, store.listMutations(1).single().mutationId)
        store.applyPushResults(listOf(accepted(edited.mutationId, 2)))
        store.reconcile()
        val deleted = store.listMutations(1).single()
        assertTrue(deleted.deleted)
        assertEquals(2L, deleted.baseVersion)
    }

    @Test
    fun conflictAfterInFlightEditPreservesLatestCandidateAndQueuesItAfterResolution() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "conflict-${++nextId}" }
        val first = CategoryEntity("food", "餐饮", TransactionKind.EXPENSE, 1, true, NOW)
        database.categoryDao().upsert(first)
        recorder.record(first)
        val sent = store.listMutations(1).single()
        val latest = first.copy(sortOrder = 9)
        database.categoryDao().upsert(latest)
        recorder.record(latest)
        val canonical = categoryRecord(2, 3, "food", 4)
        store.applyPushResults(listOf(
            LedgerSyncMutationResult(sent.mutationId, false, null, null, "conflict-1")
        ))
        assertTrue(store.listMutations(1).isEmpty())
        store.applyRemote(listOf(canonical), listOf(
            LedgerSyncConflict("conflict-1", LedgerSyncEntityType.CATEGORY, "food", 2, false,
                canonical.payload, false, sent.payload, NOW)
        ))
        assertEquals(9, database.categoryDao().getCategory("food")!!.sortOrder)
        assertEquals(9, (store.conflicts.first().single().candidatePayload as LedgerSyncPayload.Category).sortOrder)

        store.resolved(categoryRecord(3, 4, "food", 1), "conflict-1", LedgerSyncConflictChoice.CANDIDATE)
        val afterResolution = store.listMutations(1).single()
        assertEquals(3L, afterResolution.baseVersion)
        assertEquals(9, (afterResolution.payload as LedgerSyncPayload.Category).sortOrder)
        assertEquals(9, database.categoryDao().getCategory("food")!!.sortOrder)
    }

    @Test
    fun rejectedCanonicalRemapRetainsBlockedOutboxUnderCanonicalIdentity() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "canonical-${++nextId}" }
        val local = CategoryEntity("local-food", "餐饮", TransactionKind.EXPENSE, 1, true, NOW)
        database.categoryDao().upsert(local)
        recorder.record(local)
        val sent = store.listMutations(1).single()

        store.applyPushResults(listOf(
            LedgerSyncMutationResult(sent.mutationId, false, null, null, "canonical-conflict", "cloud-food")
        ))

        assertEquals("cloud-food", database.ledgerSyncDao().getOutbox(sent.mutationId)?.entityId)
        assertTrue(store.listMutations(1).isEmpty())
        val canonical = categoryRecord(2, 2, "cloud-food", 3)
        store.applyRemote(listOf(canonical), listOf(
            LedgerSyncConflict("canonical-conflict", LedgerSyncEntityType.CATEGORY, "cloud-food", 2,
                false, canonical.payload, false,
                (sent.payload as LedgerSyncPayload.Category).copy(id = "cloud-food"), NOW)
        ))
        assertTrue(store.listMutations(1).isEmpty())
        assertEquals("cloud-food", store.conflicts.first().single().entityId)
        assertEquals(3, database.categoryDao().getCategory("cloud-food")?.sortOrder)
    }

    @Test
    fun pristineDefaultConflictDoesNotDiscardInFlightUserEdit() = runBlocking {
        store.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "default-${++nextId}" }
        val original = com.bks.model.domain.ledger.DefaultCategories.systemDefaults(NOW + 1_000)
            .first { it.id == "food" }
        val first = CategoryEntity(
            original.id, original.name, original.kind, original.sortOrder,
            original.isSystem, original.createdAtEpochMillis
        )
        database.categoryDao().upsert(first)
        recorder.record(first)
        val sent = store.listMutations(1).single()
        val edited = first.copy(sortOrder = 99)
        database.categoryDao().upsert(edited)
        recorder.record(edited)
        val canonical = categoryRecord(2, 2, "food", first.sortOrder)
        store.applyPushResults(listOf(
            LedgerSyncMutationResult(sent.mutationId, false, null, null, "generated-conflict")
        ))
        store.applyRemote(listOf(canonical), listOf(
            LedgerSyncConflict("generated-conflict", LedgerSyncEntityType.CATEGORY, "food", 2, false,
                (sent.payload as LedgerSyncPayload.Category).copy(createdAtMillis = NOW),
                false, sent.payload, NOW)
        ))

        assertEquals(99, database.categoryDao().getCategory("food")?.sortOrder)
        assertEquals(99, (store.conflicts.first().single().candidatePayload as LedgerSyncPayload.Category).sortOrder)
        assertTrue(database.ledgerSyncDao().getMetadata("CATEGORY", "food")?.blockedByConflict == true)
        assertTrue(store.listMutations(1).isEmpty())
    }

    private fun accepted(id: String, version: Long) = LedgerSyncMutationResult(
        id, true, version, version, null
    )

    private fun categoryRecord(version: Long, revision: Long, id: String, sortOrder: Int) =
        LedgerSyncRecord(LedgerSyncEntityType.CATEGORY, id, version, revision, false,
            LedgerSyncPayload.Category(id, "餐饮", TransactionKind.EXPENSE.name, sortOrder, true, NOW))

    private fun localBook() = LedgerBookEntity("book-local", "本机账本", NOW)

    private companion object {
        const val NOW = 1_750_000_000_000L
    }
}
