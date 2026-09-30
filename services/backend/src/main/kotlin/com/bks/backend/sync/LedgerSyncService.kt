package com.bks.backend.sync

import com.bks.api.LedgerSyncConflictChoiceContract
import com.bks.api.LedgerSyncInitializeResponseContract
import com.bks.api.LedgerSyncMutationContract
import com.bks.api.LedgerSyncPullResponseContract
import com.bks.api.LedgerSyncPushResponseContract
import com.bks.api.LedgerSyncResolveConflictResponseContract
import com.bks.api.LedgerSyncSnapshotResponseContract
import com.bks.backend.account.AccountService
import com.bks.backend.account.JdbcAccountStore
import java.time.Clock

sealed interface LedgerSyncServiceResult<out T> {
    data class Success<T>(val value: T) : LedgerSyncServiceResult<T>
    data class ResourceLimited(val code: String) : LedgerSyncServiceResult<Nothing>
    data object InvalidRequest : LedgerSyncServiceResult<Nothing>
    data object DeletionPending : LedgerSyncServiceResult<Nothing>
    data object CursorExpired : LedgerSyncServiceResult<Nothing>
    data object ConflictMissing : LedgerSyncServiceResult<Nothing>
    data object ConflictStale : LedgerSyncServiceResult<Nothing>
}

class LedgerSyncService(
    private val store: LedgerSyncStore = InMemoryLedgerSyncStore(),
    private val accountService: AccountService,
    private val clock: Clock = Clock.systemUTC()
) {
    fun initialize(accountId: Long): LedgerSyncInitializeResponseContract {
        val profile = store.getOrCreateProfile(accountId, clock.millis())
        return LedgerSyncInitializeResponseContract(
            profileKey = profile.profileKey,
            recordCount = store.recordCount(accountId),
            currentCursor = store.currentCursor(accountId)
        )
    }

    fun snapshot(
        accountId: Long,
        offset: Int,
        limit: Int,
        snapshotCursor: Long? = null
    ): LedgerSyncServiceResult<LedgerSyncSnapshotResponseContract> {
        return withResourceLimits {
            if (!isValidLedgerSyncSnapshotRequest(offset, limit)) return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
            if (snapshotCursor != null) {
                if (snapshotCursor < 0 || snapshotCursor > store.currentCursor(accountId)) {
                    return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
                }
            }
            val page = store.snapshotAt(accountId, offset, limit + 1, snapshotCursor)
            var visible = page.records.take(limit)
            while (com.bks.api.LedgerSyncJsonContracts.encodeSnapshotResponse(
                    LedgerSyncSnapshotResponseContract(visible, (offset + visible.size).takeIf { page.records.size > visible.size }, page.cursor)
                ).toByteArray(Charsets.UTF_8).size > com.bks.api.LEDGER_SYNC_MAX_RESPONSE_BYTES) {
                visible = visible.dropLast(1)
            }
            LedgerSyncServiceResult.Success(
                LedgerSyncSnapshotResponseContract(
                    records = visible,
                    nextOffset = (offset + visible.size).takeIf { page.records.size > visible.size },
                    currentCursor = page.cursor
                )
            )
        }
    }

    fun push(
        accountId: Long,
        deviceId: String,
        mutations: List<LedgerSyncMutationContract>
    ): LedgerSyncServiceResult<LedgerSyncPushResponseContract> {
        return withResourceLimits {
            if (!accountService.canWriteCloudData(accountId)) return@withResourceLimits LedgerSyncServiceResult.DeletionPending
            if (!isValidLedgerSyncPushRequest(deviceId, mutations)) return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
            store.getOrCreateProfile(accountId, clock.millis())
            val results = store.push(accountId, deviceId, mutations, clock.millis())
            LedgerSyncServiceResult.Success(
                LedgerSyncPushResponseContract(results, store.currentCursor(accountId))
            )
        }
    }

    fun pull(
        accountId: Long,
        deviceId: String,
        afterCursor: Long,
        limit: Int,
        conflictCursor: String? = null
    ): LedgerSyncServiceResult<LedgerSyncPullResponseContract> {
        return withResourceLimits {
            if (!isValidLedgerSyncPullRequest(deviceId, afterCursor, limit)) {
                return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
            }
            if (afterCursor > store.currentCursor(accountId)) return@withResourceLimits LedgerSyncServiceResult.CursorExpired
            if (conflictCursor != null && conflictCursor.length > 64) return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
            val page = store.pull(accountId, afterCursor, limit, conflictCursor)
            val result = boundedPullResponse(page, afterCursor, conflictCursor)
            if (conflictCursor == null && result.hasMoreConflicts) {
                return@withResourceLimits LedgerSyncServiceResult.ResourceLimited("SYNC_CLIENT_UPGRADE_REQUIRED")
            }
            LedgerSyncServiceResult.Success(result)
        }
    }

    fun resolve(
        accountId: Long,
        conflictId: String,
        expectedCanonicalVersion: Long,
        choice: LedgerSyncConflictChoiceContract
    ): LedgerSyncServiceResult<LedgerSyncResolveConflictResponseContract> {
        return withResourceLimits {
            if (!accountService.canWriteCloudData(accountId)) return@withResourceLimits LedgerSyncServiceResult.DeletionPending
            if (!isValidLedgerSyncResolveRequest(conflictId, expectedCanonicalVersion)) {
                return@withResourceLimits LedgerSyncServiceResult.InvalidRequest
            }
            when (val result = store.resolve(accountId, conflictId, expectedCanonicalVersion, choice, clock.millis())) {
                is LedgerSyncResolutionResult.Resolved -> LedgerSyncServiceResult.Success(
                    LedgerSyncResolveConflictResponseContract(result.record)
                )
                LedgerSyncResolutionResult.Missing -> LedgerSyncServiceResult.ConflictMissing
                LedgerSyncResolutionResult.Stale -> LedgerSyncServiceResult.ConflictStale
            }
        }
    }

    fun deleteForAccount(accountId: Long) = store.deleteForAccount(accountId)

    private inline fun <T> withResourceLimits(action: () -> LedgerSyncServiceResult<T>): LedgerSyncServiceResult<T> =
        try { action() } catch (error: SyncResourceLimitException) { LedgerSyncServiceResult.ResourceLimited(error.errorCode) }

    companion object {
        fun fromEnvironment(
            accountService: AccountService,
            env: Map<String, String> = System.getenv()
        ): LedgerSyncService {
            val config = JdbcAccountStore.configFromEnvironment(env)
                ?: error("BKS_DATABASE_URL is required for ledger sync persistence.")
            return LedgerSyncService(
                store = JdbcLedgerSyncStore(config.jdbcUrl, config.username, config.password),
                accountService = accountService
            )
        }
    }
}
