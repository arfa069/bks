package com.bks.backend.sync

import com.bks.api.LedgerSyncConflictChoiceContract
import com.bks.api.LedgerSyncConflictContract
import com.bks.api.LedgerSyncMutationContract
import com.bks.api.LedgerSyncMutationResultContract
import com.bks.api.LedgerSyncRecordContract
import java.util.UUID

data class StoredLedgerSyncProfile(
    val accountId: Long,
    val profileKey: String,
    val createdAtMillis: Long
)

data class LedgerSyncPullPage(
    val records: List<LedgerSyncRecordContract>,
    val conflicts: List<LedgerSyncConflictContract>,
    val nextCursor: Long,
    val hasMore: Boolean,
    val nextConflictCursor: String? = null,
    val hasMoreConflicts: Boolean = false
)

data class StoredLedgerSyncSnapshotPage(
    val records: List<LedgerSyncRecordContract>,
    val cursor: Long
)

sealed interface LedgerSyncResolutionResult {
    data class Resolved(val record: LedgerSyncRecordContract) : LedgerSyncResolutionResult
    data object Missing : LedgerSyncResolutionResult
    data object Stale : LedgerSyncResolutionResult
}

interface LedgerSyncStore {
    fun getOrCreateProfile(accountId: Long, now: Long): StoredLedgerSyncProfile
    fun recordCount(accountId: Long): Int
    fun currentCursor(accountId: Long): Long
    fun snapshot(accountId: Long, offset: Int, limit: Int): List<LedgerSyncRecordContract>
    fun snapshotAt(accountId: Long, offset: Int, limit: Int, cursor: Long?): StoredLedgerSyncSnapshotPage
    fun push(
        accountId: Long,
        deviceId: String,
        mutations: List<LedgerSyncMutationContract>,
        now: Long
    ): List<LedgerSyncMutationResultContract>
    fun pull(accountId: Long, afterCursor: Long, limit: Int, conflictCursor: String? = null): LedgerSyncPullPage
    fun resolve(
        accountId: Long,
        conflictId: String,
        expectedCanonicalVersion: Long,
        choice: LedgerSyncConflictChoiceContract,
        now: Long
    ): LedgerSyncResolutionResult
    fun deleteForAccount(accountId: Long)
}

class InMemoryLedgerSyncStore : LedgerSyncStore {
    private val profiles = mutableMapOf<Long, StoredLedgerSyncProfile>()
    private val records = mutableMapOf<InMemoryLedgerSyncRecordKey, LedgerSyncRecordContract>()
    private val changes = mutableListOf<Pair<Long, LedgerSyncRecordContract>>()
    private val conflicts = mutableMapOf<String, Pair<Long, LedgerSyncConflictContract>>()
    private val mutationResults = mutableMapOf<Pair<Long, String>, LedgerSyncMutationResultContract>()
    private val businessKeys = mutableMapOf<InMemoryLedgerSyncRecordKey, String>()
    private var revision = 0L
    private val mutationOperations = InMemoryLedgerSyncMutationOperations(
        records = records,
        changes = changes,
        conflicts = conflicts,
        mutationResults = mutationResults,
        businessKeys = businessKeys,
        nextRevision = { ++revision }
    )

    @Synchronized
    override fun getOrCreateProfile(accountId: Long, now: Long): StoredLedgerSyncProfile =
        profiles.getOrPut(accountId) {
            StoredLedgerSyncProfile(accountId, UUID.randomUUID().toString(), now)
        }

    @Synchronized
    override fun recordCount(accountId: Long): Int = records.keys.count { it.accountId == accountId }

    @Synchronized
    override fun currentCursor(accountId: Long): Long = changes.asSequence()
        .filter { it.first == accountId }
        .maxOfOrNull { it.second.revision }
        ?: 0L

    @Synchronized
    override fun snapshot(accountId: Long, offset: Int, limit: Int): List<LedgerSyncRecordContract> =
        snapshotAt(accountId, offset, limit, null).records

    @Synchronized
    override fun snapshotAt(
        accountId: Long,
        offset: Int,
        limit: Int,
        cursor: Long?
    ): StoredLedgerSyncSnapshotPage {
        val boundary = cursor ?: currentCursor(accountId)
        val visible = changes.asSequence()
            .filter { it.first == accountId && it.second.revision <= boundary }
            .map { it.second }
            .groupBy { it.entityType to it.entityId }
            .values.map { versions -> versions.maxBy { it.revision } }
            .asSequence()
            .sortedWith(compareBy({ it.entityType.name }, { it.entityId }))
            .drop(offset)
            .take(limit)
            .toList()
        return StoredLedgerSyncSnapshotPage(visible, boundary)
    }

    @Synchronized
    override fun push(
        accountId: Long,
        deviceId: String,
        mutations: List<LedgerSyncMutationContract>,
        now: Long
    ): List<LedgerSyncMutationResultContract> {
        require(mutations.all { it.isValid() }) { "Invalid sync mutation" }
        val originalRecords = records.toMap()
        val originalChanges = changes.toList()
        val originalConflicts = conflicts.toMap()
        val originalResults = mutationResults.toMap()
        val originalBusinessKeys = businessKeys.toMap()
        val originalRevision = revision
        try {
            val normalized = normalizeBusinessMutations(mutations) { type, payload ->
                payload.businessKey()?.let { businessKey ->
                    records.entries.asSequence()
                        .filter { it.key.accountId == accountId && it.key.entityType == type }
                        .map { it.value }
                        .firstOrNull { record ->
                            businessKeys[
                                InMemoryLedgerSyncRecordKey(accountId, record.entityType, record.entityId)
                            ] == businessKey
                        }
                }
            }
            return normalized.map { item ->
                mutationOperations.apply(accountId, item, now)
            }
        } catch (error: Throwable) {
            records.clear(); records.putAll(originalRecords)
            changes.clear(); changes.addAll(originalChanges)
            conflicts.clear(); conflicts.putAll(originalConflicts)
            mutationResults.clear(); mutationResults.putAll(originalResults)
            businessKeys.clear(); businessKeys.putAll(originalBusinessKeys)
            revision = originalRevision
            throw error
        }
    }

    @Synchronized
    override fun pull(accountId: Long, afterCursor: Long, limit: Int, conflictCursor: String?): LedgerSyncPullPage {
        val page = changes.asSequence()
            .filter { it.first == accountId && it.second.revision > afterCursor }
            .map { it.second }
            .take(limit + 1)
            .toList()
        val visible = page.take(limit)
        val conflictPage = conflicts.values.asSequence()
            .filter { it.first == accountId && it.second.conflictId > (conflictCursor ?: "") }
            .map { mutationOperations.withCurrentCanonical(it.second, accountId) }
            .sortedBy { it.conflictId }.take(limit + 1).toList()
        return LedgerSyncPullPage(
            records = visible,
            conflicts = conflictPage.take(limit),
            nextCursor = visible.lastOrNull()?.revision ?: afterCursor,
            hasMore = page.size > limit,
            nextConflictCursor = conflictPage.take(limit).lastOrNull()?.conflictId ?: conflictCursor,
            hasMoreConflicts = conflictPage.size > limit
        )
    }

    @Synchronized
    override fun resolve(
        accountId: Long,
        conflictId: String,
        expectedCanonicalVersion: Long,
        choice: LedgerSyncConflictChoiceContract,
        now: Long
    ): LedgerSyncResolutionResult {
        val stored = conflicts[conflictId]?.takeIf { it.first == accountId }
            ?: return LedgerSyncResolutionResult.Missing
        val conflict = stored.second
        val key = InMemoryLedgerSyncRecordKey(accountId, conflict.entityType, conflict.entityId)
        val current = records[key]
        val currentVersion = current?.version ?: 0L
        if (currentVersion != expectedCanonicalVersion) return LedgerSyncResolutionResult.Stale
        val resolved = if (choice == LedgerSyncConflictChoiceContract.CANONICAL) {
            current ?: return LedgerSyncResolutionResult.Stale
        } else {
            mutationOperations.newRecord(
                key = key,
                version = currentVersion + 1,
                deleted = conflict.candidateDeleted,
                payload = conflict.candidatePayload
            ).also { records[key] = it; changes += accountId to it }
        }
        conflicts.remove(conflictId)
        return LedgerSyncResolutionResult.Resolved(resolved)
    }

    @Synchronized
    override fun deleteForAccount(accountId: Long) {
        profiles.remove(accountId)
        records.keys.removeAll { it.accountId == accountId }
        changes.removeAll { it.first == accountId }
        conflicts.entries.removeAll { it.value.first == accountId }
        mutationResults.keys.removeAll { it.first == accountId }
        businessKeys.keys.removeAll { it.accountId == accountId }
    }
}
