package com.bks.model.application.sync

import com.bks.model.domain.sync.LEDGER_SYNC_BATCH_SIZE
import com.bks.model.domain.sync.LedgerSyncConflictChoice
import com.bks.model.domain.sync.LedgerSyncLocalRepository
import com.bks.model.domain.sync.LedgerSyncRecord
import com.bks.model.domain.sync.LedgerSyncRemoteResult
import com.bks.model.domain.sync.LedgerSyncRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LedgerSyncPreview(
    val profileKey: String,
    val localRecordCount: Int,
    val cloudRecordCount: Int,
    val insecureHttpTestMode: Boolean
)

enum class LedgerSyncInitialMode {
    MERGE,
    REPLACE_LOCAL
}

sealed interface LedgerSyncOperationResult<out T> {
    data class Success<T>(val value: T) : LedgerSyncOperationResult<T>
    data class Failure(val code: String?, val message: String, val retryable: Boolean) : LedgerSyncOperationResult<Nothing>
}

@Suppress("TooManyFunctions")
class LedgerSyncCoordinator(
    private val localStore: LedgerSyncLocalRepository,
    private val repository: LedgerSyncRepository,
    private val deviceId: () -> String
) {
    internal suspend fun <T> withLocalDataReplacement(block: suspend () -> T): T =
        mutex.withLock { block() }

    internal suspend fun disable() = mutex.withLock {
        localStore.disableAndUnbind()
    }

    suspend fun preview(token: String): LedgerSyncOperationResult<LedgerSyncPreview> = mutex.withLock {
        when (val initialized = repository.initialize(token, deviceId())) {
            is LedgerSyncRemoteResult.Failure -> initialized.toOperationFailure()
            is LedgerSyncRemoteResult.Success -> LedgerSyncOperationResult.Success(
                LedgerSyncPreview(
                    profileKey = initialized.value.profileKey,
                    localRecordCount = localStore.formalRecordCount(),
                    cloudRecordCount = initialized.value.recordCount,
                    insecureHttpTestMode = repository.insecureHttpTestMode
                )
            )
        }
    }

    suspend fun enable(
        token: String,
        mode: LedgerSyncInitialMode
    ): LedgerSyncOperationResult<Unit> = mutex.withLock {
        val initialized = when (val result = repository.initialize(token, deviceId())) {
            is LedgerSyncRemoteResult.Failure -> return@withLock result.toOperationFailure()
            is LedgerSyncRemoteResult.Success -> result.value
        }
        val snapshot = if (initialized.recordCount > 0) {
            when (val result = fetchSnapshot(token)) {
                is LedgerSyncOperationResult.Failure -> return@withLock result
                is LedgerSyncOperationResult.Success -> result.value
            }
        } else {
            SnapshotDownload(emptyList(), initialized.currentCursor)
        }
        val current = localStore.currentState()
        if (current.profileKey != null && current.profileKey != initialized.profileKey) {
            return@withLock LedgerSyncOperationResult.Failure(
                "SYNC_ACCOUNT_SWITCH_REQUIRED",
                "当前本机账本已绑定另一账户，请先完成账户切换",
                false
            )
        }
        localStore.enable(initialized.profileKey)
        when {
            snapshot.records.isEmpty() -> Unit
            mode == LedgerSyncInitialMode.REPLACE_LOCAL || localStore.formalRecordCount() == 0 ->
                localStore.replaceWithSnapshot(snapshot.records)
            else -> localStore.mergeSnapshot(snapshot.records)
        }
        synchronizeLocked(token)
    }

    suspend fun synchronize(token: String): LedgerSyncOperationResult<Unit> = mutex.withLock {
        synchronizeLocked(token)
    }

    suspend fun switchAccount(token: String): LedgerSyncOperationResult<Unit> = mutex.withLock {
        if (localStore.pendingMutationCount() > 0) {
            return@withLock LedgerSyncOperationResult.Failure(
                "SYNC_PENDING_CHANGES",
                "原账户仍有待上传数据，请先恢复原账户完成同步或导出加密备份",
                false
            )
        }
        val initialized = when (val result = repository.initialize(token, deviceId())) {
            is LedgerSyncRemoteResult.Failure -> return@withLock result.toOperationFailure()
            is LedgerSyncRemoteResult.Success -> result.value
        }
        val snapshot = when (val result = fetchSnapshot(token)) {
            is LedgerSyncOperationResult.Failure -> return@withLock result
            is LedgerSyncOperationResult.Success -> result.value
        }
        localStore.switchProfileWithSnapshot(initialized.profileKey, snapshot.records)
        localStore.reconcile()
        synchronizeLocked(token)
    }

    suspend fun resolveConflict(
        token: String,
        conflictId: String,
        expectedVersion: Long,
        choice: LedgerSyncConflictChoice
    ): LedgerSyncOperationResult<Unit> = mutex.withLock {
        when (val result = repository.resolve(token, conflictId, expectedVersion, choice)) {
            is LedgerSyncRemoteResult.Failure -> {
                if (result.code == "SYNC_CONFLICT_STALE") synchronizeLocked(token)
                result.toOperationFailure()
            }
            is LedgerSyncRemoteResult.Success -> {
                localStore.resolved(result.value, conflictId, choice)
                LedgerSyncOperationResult.Success(Unit)
            }
        }
    }

    private suspend fun synchronizeLocked(token: String): LedgerSyncOperationResult<Unit> {
        val state = localStore.currentState()
        if (!state.enabled) return LedgerSyncOperationResult.Success(Unit)
        val initialized = when (val result = repository.initialize(token, deviceId())) {
            is LedgerSyncRemoteResult.Failure -> {
                localStore.pauseWithError(result.message)
                return result.toOperationFailure()
            }
            is LedgerSyncRemoteResult.Success -> result.value
        }
        if (state.profileKey != initialized.profileKey) {
            localStore.pauseWithError("当前登录账户与本机同步账户不同，请确认切换账户数据")
            return LedgerSyncOperationResult.Failure(
                "SYNC_ACCOUNT_SWITCH_REQUIRED",
                "当前登录账户与本机同步账户不同，请确认切换账户数据",
                false
            )
        }
        localStore.reconcile()
        val pushed = pushMutations(token)
        if (pushed is LedgerSyncOperationResult.Failure) {
            if (pushed.code == "SYNC_CONFLICT_QUOTA_EXCEEDED") {
                pullMutations(token, recordSuccess = false)
                localStore.pauseWithError(pushed.message)
            }
            return pushed
        }
        return pullMutations(token)
    }

    private suspend fun pushMutations(token: String): LedgerSyncOperationResult<Unit> {
        while (true) {
            val mutations = localStore.listMutations(LEDGER_SYNC_BATCH_SIZE)
            if (mutations.isEmpty()) break
            when (val pushed = repository.push(token, deviceId(), mutations)) {
                is LedgerSyncRemoteResult.Failure -> {
                    localStore.pauseWithError(pushed.message)
                    return pushed.toOperationFailure()
                }
                is LedgerSyncRemoteResult.Success -> {
                    localStore.applyPushResults(pushed.value.results)
                    localStore.reconcile()
                }
            }
        }
        return LedgerSyncOperationResult.Success(Unit)
    }

    private suspend fun pullMutations(token: String, recordSuccess: Boolean = true): LedgerSyncOperationResult<Unit> {
        var cursor = localStore.currentState().cursor
        var conflictCursor: String? = ""
        while (true) {
            when (val pulled = repository.pull(token, deviceId(), cursor, conflictCursor)) {
                is LedgerSyncRemoteResult.Failure -> {
                    if (pulled.code == "SYNC_CURSOR_EXPIRED") {
                        return recoverExpiredCursor(token, recordSuccess)
                    }
                    localStore.pauseWithError(pulled.message)
                    return pulled.toOperationFailure()
                }
                is LedgerSyncRemoteResult.Success -> {
                    localStore.applyRemote(pulled.value.records, pulled.value.conflicts)
                    val nextConflictCursor = pulled.value.nextConflictCursor ?: conflictCursor
                    if (pulled.value.hasMore && pulled.value.nextCursor == cursor &&
                        nextConflictCursor == conflictCursor) {
                        localStore.pauseWithError("同步分页未前进，请升级客户端或稍后重试")
                        return LedgerSyncOperationResult.Failure("SYNC_PAGE_STALLED", "同步分页未前进", false)
                    }
                    cursor = pulled.value.nextCursor
                    conflictCursor = nextConflictCursor
                    if (!pulled.value.hasMore) break
                }
            }
        }
        if (recordSuccess) localStore.markSuccess(cursor)
        return LedgerSyncOperationResult.Success(Unit)
    }

    private suspend fun recoverExpiredCursor(token: String, recordSuccess: Boolean): LedgerSyncOperationResult<Unit> {
        val snapshot = when (val result = fetchSnapshot(token)) {
            is LedgerSyncOperationResult.Failure -> return result
            is LedgerSyncOperationResult.Success -> result.value
        }
        if (recordSuccess) {
            localStore.replaceWithSnapshot(snapshot.records)
        } else {
            localStore.applyRemote(snapshot.records, emptyList())
        }
        var cursor = snapshot.cursor
        var conflictCursor: String? = ""
        while (true) {
            when (val pulled = repository.pull(token, deviceId(), cursor, conflictCursor)) {
                is LedgerSyncRemoteResult.Failure -> {
                    localStore.pauseWithError(pulled.message)
                    return pulled.toOperationFailure()
                }
                is LedgerSyncRemoteResult.Success -> {
                    localStore.applyRemote(pulled.value.records, pulled.value.conflicts)
                    val nextConflictCursor = pulled.value.nextConflictCursor ?: conflictCursor
                    if (pulled.value.hasMore && pulled.value.nextCursor == cursor &&
                        nextConflictCursor == conflictCursor) {
                        localStore.pauseWithError("同步分页未前进，请升级客户端或稍后重试")
                        return LedgerSyncOperationResult.Failure("SYNC_PAGE_STALLED", "同步分页未前进", false)
                    }
                    cursor = pulled.value.nextCursor
                    conflictCursor = nextConflictCursor
                    if (!pulled.value.hasMore) break
                }
            }
        }
        if (recordSuccess) localStore.markSuccess(cursor)
        return LedgerSyncOperationResult.Success(Unit)
    }

    private suspend fun fetchSnapshot(token: String): LedgerSyncOperationResult<SnapshotDownload> {
        val records = mutableListOf<LedgerSyncRecord>()
        var offset = 0
        var cursor = 0L
        while (true) {
            when (val page = repository.snapshot(token, offset, cursor.takeIf { offset > 0 })) {
                is LedgerSyncRemoteResult.Failure -> return page.toOperationFailure()
                is LedgerSyncRemoteResult.Success -> {
                    records += page.value.records
                    if (offset > 0 && cursor != page.value.currentCursor) {
                        return LedgerSyncOperationResult.Failure(
                            "SYNC_SNAPSHOT_CHANGED", "账本快照分页游标不一致，请重试", true
                        )
                    }
                    cursor = page.value.currentCursor
                    offset = page.value.nextOffset ?: break
                }
            }
        }
        return LedgerSyncOperationResult.Success(SnapshotDownload(records, cursor))
    }

    companion object {
        private val mutex = Mutex()
    }

    private data class SnapshotDownload(
        val records: List<LedgerSyncRecord>,
        val cursor: Long
    )
}

private fun LedgerSyncRemoteResult.Failure.toOperationFailure() =
    LedgerSyncOperationResult.Failure(code, message, retryable)
