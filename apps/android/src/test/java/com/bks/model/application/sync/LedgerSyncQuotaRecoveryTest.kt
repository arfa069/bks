package com.bks.model.application.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.data.local.database.LedgerBookEntity
import com.bks.model.data.local.sync.LedgerSyncLocalStore
import com.bks.model.data.local.sync.LocalSyncMutationRecorder
import com.bks.model.domain.sync.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerSyncQuotaRecoveryTest {
    private lateinit var database: BksDatabase
    private lateinit var localStore: LedgerSyncLocalStore

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), BksDatabase::class.java)
            .allowMainThreadQueries().build()
        localStore = LedgerSyncLocalStore(database, clock = { NOW })
    }

    @After
    fun tearDown() { database.close() }

    @Test
    fun quotaFailureStillDownloadsEveryConflictAndPreservesUnuploadedCandidate() = runTest {
        verifyQuotaRecovery(expiredCursor = false)
    }

    @Test
    fun quotaFailureSnapshotRecoveryPreservesOutboxAndDoesNotMarkSuccess() = runTest {
        verifyQuotaRecovery(expiredCursor = true)
    }

    private suspend fun verifyQuotaRecovery(expiredCursor: Boolean) {
        localStore.enable("profile")
        var sequence = 0
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "mutation-${sequence++}" }
        (0..100).forEach {
            val book = LedgerBookEntity("book-${it.toString().padStart(3, '0')}", "Candidate $it", NOW)
            database.ledgerBookDao().insert(book)
            recorder.record(book)
        }
        val remote = QuotaRepository(expiredCursor)
        val coordinator = LedgerSyncCoordinator(localStore, remote) { "device" }
        val failed = coordinator.synchronize("token") as LedgerSyncOperationResult.Failure
        assertEquals("SYNC_CONFLICT_QUOTA_EXCEEDED", failed.code)
        assertEquals("Resolve conflicts first", localStore.currentState().lastError)
        assertNull(localStore.currentState().lastSuccessAtMillis)
        assertEquals(100, localStore.conflicts.first().size)
        assertEquals(1, localStore.pendingMutationCount())
        val unuploaded = localStore.listMutations(10).single()
        assertTrue((unuploaded.payload as LedgerSyncPayload.LedgerBook).name.startsWith("Candidate"))
        assertTrue(remote.pullCalls >= 2)
        val conflict = localStore.conflicts.first().first()
        assertTrue(coordinator.resolveConflict("token", conflict.conflictId, conflict.canonicalVersion, LedgerSyncConflictChoice.CANONICAL)
            is LedgerSyncOperationResult.Success)
        assertTrue(coordinator.synchronize("token") is LedgerSyncOperationResult.Success)
        assertTrue(remote.uploadedMutationIds.contains(unuploaded.mutationId))
        assertEquals(0, localStore.pendingMutationCount())
        assertEquals(100, localStore.conflicts.first().size)
        assertEquals(NOW, localStore.currentState().lastSuccessAtMillis)
        assertNull(localStore.currentState().lastError)
    }

    private class QuotaRepository(private var expiredCursor: Boolean) : LedgerSyncRepository {
        override val available = true
        override val insecureHttpTestMode = false
        private val conflicts = linkedMapOf<String, LedgerSyncConflict>()
        val uploadedMutationIds = mutableSetOf<String>()
        var pullCalls = 0
        override suspend fun initialize(token: String, deviceId: String) =
            LedgerSyncRemoteResult.Success(LedgerSyncInitializeResult("profile", 101, 0))
        override suspend fun snapshot(token: String, offset: Int) = LedgerSyncRemoteResult.Success(
            LedgerSyncSnapshotPage((0..100).map {
                val id = "book-${it.toString().padStart(3, '0')}"
                LedgerSyncRecord(LedgerSyncEntityType.LEDGER_BOOK, id, 1, 0, false, LedgerSyncPayload.LedgerBook(id, "Original", NOW))
            }, null, 0)
        )
        override suspend fun push(token: String, deviceId: String, mutations: List<LedgerSyncMutation>): LedgerSyncRemoteResult<LedgerSyncPushResult> {
            if (conflicts.size + mutations.size > 100) return LedgerSyncRemoteResult.Failure("SYNC_CONFLICT_QUOTA_EXCEEDED", "Resolve conflicts first", true)
            return LedgerSyncRemoteResult.Success(LedgerSyncPushResult(mutations.map { mutation ->
                val id = "c-${mutation.entityId}"
                uploadedMutationIds += mutation.mutationId
                conflicts[id] = LedgerSyncConflict(id, mutation.entityType, mutation.entityId, 1, false,
                    LedgerSyncPayload.LedgerBook(mutation.entityId, "Original", NOW), mutation.deleted, mutation.payload, NOW)
                LedgerSyncMutationResult(mutation.mutationId, false, null, null, id)
            }, 0))
        }
        override suspend fun pull(token: String, deviceId: String, cursor: Long): LedgerSyncRemoteResult<LedgerSyncPullResult> =
            pull(token, deviceId, cursor, "")
        override suspend fun pull(token: String, deviceId: String, cursor: Long, conflictCursor: String?): LedgerSyncRemoteResult<LedgerSyncPullResult> {
            pullCalls++
            if (expiredCursor) {
                expiredCursor = false
                return LedgerSyncRemoteResult.Failure("SYNC_CURSOR_EXPIRED", "expired", true)
            }
            val remaining = conflicts.values.sortedBy { it.conflictId }.filter { it.conflictId > conflictCursor.orEmpty() }
            val page = remaining.take(50)
            return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(emptyList(), page, cursor, remaining.size > page.size,
                page.lastOrNull()?.conflictId ?: conflictCursor, remaining.size > page.size))
        }
        override suspend fun resolve(token: String, conflictId: String, expectedVersion: Long, choice: LedgerSyncConflictChoice): LedgerSyncRemoteResult<LedgerSyncRecord> {
            val conflict = requireNotNull(conflicts.remove(conflictId))
            return LedgerSyncRemoteResult.Success(LedgerSyncRecord(conflict.entityType, conflict.entityId, conflict.canonicalVersion, 0,
                conflict.canonicalDeleted, conflict.canonicalPayload))
        }
    }

    companion object { private const val NOW = 1_750_000_000_000L }
}
