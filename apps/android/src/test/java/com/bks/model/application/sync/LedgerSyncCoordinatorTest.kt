package com.bks.model.application.sync

import com.bks.model.application.sync.LedgerSyncCoordinator
import com.bks.model.application.sync.LedgerSyncOperationResult
import com.bks.model.data.local.sync.LedgerSyncLocalStore
import com.bks.model.domain.sync.LedgerSyncRemoteResult
import com.bks.model.domain.sync.LedgerSyncRepository
import com.bks.model.domain.sync.LedgerSyncLocalState
import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bks.model.domain.sync.LedgerSyncConflictChoice
import com.bks.model.domain.sync.LedgerSyncInitializeResult
import com.bks.model.domain.sync.LedgerSyncMutation
import com.bks.model.domain.sync.LedgerSyncPullResult
import com.bks.model.domain.sync.LedgerSyncPushResult
import com.bks.model.domain.sync.LedgerSyncRecord
import com.bks.model.domain.sync.LedgerSyncSnapshotPage
import com.bks.model.data.local.database.AccountSyncStateEntity
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.data.local.database.LedgerBookEntity
import com.bks.model.data.local.sync.LocalSyncMutationRecorder
import com.bks.model.domain.sync.LedgerSyncEntityType
import com.bks.model.domain.sync.LedgerSyncMutationResult
import com.bks.model.domain.sync.LedgerSyncPayload
import com.bks.api.LedgerSyncEntityTypeContract
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerSyncCoordinatorTest {
    @Test
    fun conflictOnlyPagesAdvanceWithoutRecordChanges() = runTest {
        verifyConflictPages(recovery = false)
    }

    @Test
    fun expiredCursorRecoveryDownloadsEveryConflictPage() = runTest {
        verifyConflictPages(recovery = true)
    }

    @Test
    fun incompleteLegacyResponseFailsWithoutMarkingSynchronizationSuccessful() = runTest {
        localStore.enable("profile-a")
        val repository = ConflictPagesRepository(stalled = true)
        val result = LedgerSyncCoordinator(localStore, repository) { "device" }.synchronize("token")
        assertEquals("SYNC_PAGE_STALLED", (result as LedgerSyncOperationResult.Failure).code)
        assertEquals(null, localStore.currentState().lastSuccessAtMillis)
        assertEquals(listOf(""), repository.requestedConflictCursors)
    }

    private suspend fun verifyConflictPages(recovery: Boolean) {
        localStore.enable("profile-a")
        val repository = ConflictPagesRepository(recovery = recovery)
        assertTrue(LedgerSyncCoordinator(localStore, repository) { "device" }.synchronize("token") is LedgerSyncOperationResult.Success)
        assertEquals(if (recovery) listOf("", "", "c1") else listOf("", "c1"), repository.requestedConflictCursors)
        assertEquals(2, localStore.conflicts.first().size)
        assertEquals(NOW, localStore.currentState().lastSuccessAtMillis)
    }

    private class ConflictPagesRepository(private val recovery: Boolean = false, private val stalled: Boolean = false) : LedgerSyncRepository {
        override val available = true
        override val insecureHttpTestMode = false
        val requestedConflictCursors = mutableListOf<String?>()
        override suspend fun initialize(token: String, deviceId: String) =
            LedgerSyncRemoteResult.Success(LedgerSyncInitializeResult("profile-a", 0, 0))
        override suspend fun snapshot(token: String, offset: Int) =
            LedgerSyncRemoteResult.Success(LedgerSyncSnapshotPage(emptyList(), null, 0))
        override suspend fun push(token: String, deviceId: String, mutations: List<LedgerSyncMutation>) =
            LedgerSyncRemoteResult.Success(LedgerSyncPushResult(mutations.map {
                LedgerSyncMutationResult(it.mutationId, true, 1, 0, null)
            }, 0))
        override suspend fun pull(token: String, deviceId: String, cursor: Long): LedgerSyncRemoteResult<LedgerSyncPullResult> =
            pull(token, deviceId, cursor, "")
        override suspend fun pull(token: String, deviceId: String, cursor: Long, conflictCursor: String?): LedgerSyncRemoteResult<LedgerSyncPullResult> {
            requestedConflictCursors += conflictCursor
            if (recovery && requestedConflictCursors.size == 1) return LedgerSyncRemoteResult.Failure("SYNC_CURSOR_EXPIRED", "expired", true)
            if (stalled) return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(emptyList(), emptyList(), cursor, true))
            val id = if (conflictCursor == "") "c1" else "c2"
            val payload = LedgerSyncPayload.LedgerBook("book-a", "Original", NOW)
            val conflict = com.bks.model.domain.sync.LedgerSyncConflict(id, LedgerSyncEntityType.LEDGER_BOOK, "book-a", 1, false,
                payload, false, payload.copy(name = id), NOW)
            return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(emptyList(), listOf(conflict), cursor, id == "c1", id, id == "c1"))
        }
        override suspend fun resolve(token: String, conflictId: String, expectedVersion: Long, choice: LedgerSyncConflictChoice): LedgerSyncRemoteResult<LedgerSyncRecord> = error("unused")
    }
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var database: BksDatabase
    private lateinit var localStore: LedgerSyncLocalStore

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            BksDatabase::class.java
        ).allowMainThreadQueries().build()
        localStore = LedgerSyncLocalStore(database, clock = { NOW })
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun disableWaitsForInFlightSynchronizationAndWinsFinalLocalState() = runTest {
        localStore.enable("profile-a")
        val repository = BlockingInitializeRepository()
        val coordinator = LedgerSyncCoordinator(localStore, repository) { "device" }

        val synchronization = async { coordinator.synchronize("token") }
        repository.initializeStarted.await()
        val disable = async { coordinator.disable() }
        runCurrent()

        assertFalse(disable.isCompleted)

        repository.releaseInitialize.complete(Unit)
        assertTrue(synchronization.await() is LedgerSyncOperationResult.Success)
        assertEquals(1, repository.pullCalls)
        disable.await()

        assertEquals(LedgerSyncLocalState(), localStore.currentState())
        assertEquals(0, localStore.pendingMutationCount())
    }

    @Test
    fun localDataReplacementBlocksNewSynchronizationUntilReplacementFinishes() = runTest {
        localStore.enable("profile-a")
        val repository = BlockingInitializeRepository()
        val coordinator = LedgerSyncCoordinator(localStore, repository) { "device" }
        val replacementStarted = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()

        val replacement = async {
            coordinator.withLocalDataReplacement {
                replacementStarted.complete(Unit)
                releaseReplacement.await()
            }
        }
        replacementStarted.await()
        val synchronization = async { coordinator.synchronize("token") }
        runCurrent()

        assertFalse(repository.initializeStarted.isCompleted)

        releaseReplacement.complete(Unit)
        replacement.await()
        repository.initializeStarted.await()
        repository.releaseInitialize.complete(Unit)

        assertTrue(synchronization.await() is LedgerSyncOperationResult.Success)
        assertEquals(1, repository.pullCalls)
    }

    @Test
    fun inFlightSynchronizationBlocksLocalDataReplacementUntilSyncFinishes() = runTest {
        localStore.enable("profile-a")
        val repository = BlockingInitializeRepository()
        val coordinator = LedgerSyncCoordinator(localStore, repository) { "device" }
        val replacementStarted = CompletableDeferred<Unit>()

        val synchronization = async { coordinator.synchronize("token") }
        repository.initializeStarted.await()
        val replacement = async {
            coordinator.withLocalDataReplacement {
                replacementStarted.complete(Unit)
            }
        }
        runCurrent()

        assertFalse(replacementStarted.isCompleted)

        repository.releaseInitialize.complete(Unit)
        assertTrue(synchronization.await() is LedgerSyncOperationResult.Success)
        replacement.await()

        assertTrue(replacementStarted.isCompleted)
        assertEquals(1, repository.pullCalls)
    }

    @Test
    fun editDuringPullKeepsLocalIntentAndUploadsItOnNextSync() = runTest {
        localStore.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "edit-${System.nanoTime()}" }
        val original = LedgerBookEntity("book-a", "初始", NOW)
        database.ledgerBookDao().insert(original)
        recorder.record(original)
        val remote = BlockingPullRepository()
        val coordinator = LedgerSyncCoordinator(localStore, remote) { "device" }

        val firstSync = async { coordinator.synchronize("token") }
        remote.pullStarted.await()
        val edited = original.copy(name = "拉取期间编辑")
        database.ledgerBookDao().upsert(edited)
        recorder.record(edited)
        remote.releasePull.complete(Unit)

        assertTrue(firstSync.await() is LedgerSyncOperationResult.Success)
        assertEquals("拉取期间编辑", database.ledgerBookDao().getById("book-a")?.name)
        assertEquals("拉取期间编辑", (localStore.listMutations(10).single().payload as LedgerSyncPayload.LedgerBook).name)
        assertTrue(coordinator.synchronize("token") is LedgerSyncOperationResult.Success)
        assertEquals("拉取期间编辑", (remote.pushed.last().payload as LedgerSyncPayload.LedgerBook).name)
    }

    @Test
    fun deleteDuringPullIsNotResurrectedAndUploadsTombstone() = runTest {
        localStore.enable("profile-a")
        val recorder = LocalSyncMutationRecorder(database, { NOW }) { "delete-${System.nanoTime()}" }
        val original = LedgerBookEntity("book-a", "初始", NOW)
        database.ledgerBookDao().insert(original)
        recorder.record(original)
        val remote = BlockingPullRepository()
        val coordinator = LedgerSyncCoordinator(localStore, remote) { "device" }

        val firstSync = async { coordinator.synchronize("token") }
        remote.pullStarted.await()
        database.ledgerBookDao().deleteById("book-a")
        recorder.recordDelete(LedgerSyncEntityTypeContract.LEDGER_BOOK, "book-a")
        remote.releasePull.complete(Unit)

        assertTrue(firstSync.await() is LedgerSyncOperationResult.Success)
        assertEquals(null, database.ledgerBookDao().getById("book-a"))
        assertTrue(localStore.listMutations(10).single().deleted)
        assertTrue(coordinator.synchronize("token") is LedgerSyncOperationResult.Success)
        assertTrue(remote.pushed.any { it.entityId == "book-a" && it.deleted })
    }

    @Test
    fun snapshotContinuationUsesFirstPageCursorForEveryPageAndIncrementalPull() = runTest {
        localStore.enable("profile-a")
        val repository = PinnedSnapshotRepository()
        val coordinator = LedgerSyncCoordinator(localStore, repository) { "device" }

        assertTrue(coordinator.synchronize("token") is LedgerSyncOperationResult.Success)

        assertEquals(listOf(null, 2L), repository.snapshotCursors)
        assertEquals(2L, repository.pullCursor)
        assertEquals(listOf("book-a", "book-b"), database.ledgerBookDao().getAll().map { it.id })
    }

    private class PinnedSnapshotRepository : LedgerSyncRepository {
        override val available = true
        override val insecureHttpTestMode = false
        val snapshotCursors = mutableListOf<Long?>()
        var pullCursor: Long? = null
        private var pullCount = 0

        override suspend fun initialize(token: String, deviceId: String) =
            LedgerSyncRemoteResult.Success(LedgerSyncInitializeResult("profile-a", 2, 2))

        override suspend fun snapshot(token: String, offset: Int): LedgerSyncRemoteResult<LedgerSyncSnapshotPage> =
            snapshot(token, offset, null)

        override suspend fun snapshot(
            token: String, offset: Int, snapshotCursor: Long?
        ): LedgerSyncRemoteResult<LedgerSyncSnapshotPage> {
            snapshotCursors += snapshotCursor
            val id = if (offset == 0) "book-a" else "book-b"
            return LedgerSyncRemoteResult.Success(LedgerSyncSnapshotPage(records = listOf(
                LedgerSyncRecord(LedgerSyncEntityType.LEDGER_BOOK, id, 1, offset + 1L, false,
                    LedgerSyncPayload.LedgerBook(id, id, NOW))
            ), nextOffset = if (offset == 0) 1 else null, currentCursor = 2))
        }

        override suspend fun push(
            token: String, deviceId: String, mutations: List<LedgerSyncMutation>
        ): LedgerSyncRemoteResult<LedgerSyncPushResult> = error("push should not run")

        override suspend fun pull(
            token: String, deviceId: String, cursor: Long
        ): LedgerSyncRemoteResult<LedgerSyncPullResult> {
            pullCount += 1
            if (pullCount == 1) return LedgerSyncRemoteResult.Failure("SYNC_CURSOR_EXPIRED", "expired", true)
            pullCursor = cursor
            return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(emptyList(), emptyList(), cursor, false))
        }

        override suspend fun resolve(
            token: String, conflictId: String, expectedVersion: Long, choice: LedgerSyncConflictChoice
        ): LedgerSyncRemoteResult<LedgerSyncRecord> = error("resolve should not run")
    }

    private class BlockingPullRepository : LedgerSyncRepository {
        override val available = true
        override val insecureHttpTestMode = false
        val pullStarted = CompletableDeferred<Unit>()
        val releasePull = CompletableDeferred<Unit>()
        val pushed = mutableListOf<LedgerSyncMutation>()
        private var pullCount = 0

        override suspend fun initialize(token: String, deviceId: String) =
            LedgerSyncRemoteResult.Success(LedgerSyncInitializeResult("profile-a", 0, 0))

        override suspend fun snapshot(token: String, offset: Int): LedgerSyncRemoteResult<LedgerSyncSnapshotPage> =
            error("snapshot should not run")

        override suspend fun push(token: String, deviceId: String, mutations: List<LedgerSyncMutation>) =
            LedgerSyncRemoteResult.Success(LedgerSyncPushResult(mutations.map { mutation ->
                pushed += mutation
                LedgerSyncMutationResult(
                    mutation.mutationId, true, mutation.baseVersion + 1, pushed.size.toLong(), null
                )
            }, pushed.size.toLong()))

        override suspend fun pull(token: String, deviceId: String, cursor: Long): LedgerSyncRemoteResult<LedgerSyncPullResult> {
            pullCount += 1
            if (pullCount == 1) {
                pullStarted.complete(Unit)
                releasePull.await()
                return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(listOf(
                    LedgerSyncRecord(
                        LedgerSyncEntityType.LEDGER_BOOK, "book-a", 1, 1, false,
                        LedgerSyncPayload.LedgerBook("book-a", "初始", NOW)
                    )
                ), emptyList(), 1, false))
            }
            return LedgerSyncRemoteResult.Success(LedgerSyncPullResult(emptyList(), emptyList(), 2, false))
        }

        override suspend fun resolve(
            token: String, conflictId: String, expectedVersion: Long, choice: LedgerSyncConflictChoice
        ): LedgerSyncRemoteResult<LedgerSyncRecord> = error("resolve should not run")
    }

    private class BlockingInitializeRepository : LedgerSyncRepository {
        override val available = true
        override val insecureHttpTestMode = false
        val initializeStarted = CompletableDeferred<Unit>()
        val releaseInitialize = CompletableDeferred<Unit>()
        var pullCalls = 0

        override suspend fun initialize(token: String, deviceId: String): LedgerSyncRemoteResult<LedgerSyncInitializeResult> {
            initializeStarted.complete(Unit)
            releaseInitialize.await()
            return LedgerSyncRemoteResult.Success(
                LedgerSyncInitializeResult("profile-a", 0, 0)
            )
        }

        override suspend fun snapshot(token: String, offset: Int): LedgerSyncRemoteResult<LedgerSyncSnapshotPage> =
            error("snapshot should not run")

        override suspend fun push(
            token: String,
            deviceId: String,
            mutations: List<LedgerSyncMutation>
        ): LedgerSyncRemoteResult<LedgerSyncPushResult> = error("push should not run")

        override suspend fun pull(
            token: String,
            deviceId: String,
            cursor: Long
        ): LedgerSyncRemoteResult<LedgerSyncPullResult> {
            pullCalls += 1
            return LedgerSyncRemoteResult.Success(
                LedgerSyncPullResult(emptyList(), emptyList(), 41, false)
            )
        }

        override suspend fun resolve(
            token: String,
            conflictId: String,
            expectedVersion: Long,
            choice: LedgerSyncConflictChoice
        ): LedgerSyncRemoteResult<LedgerSyncRecord> =
            error("resolve should not run")
    }

    private companion object {
        const val NOW = 1_750_000_000_000L
    }
}
