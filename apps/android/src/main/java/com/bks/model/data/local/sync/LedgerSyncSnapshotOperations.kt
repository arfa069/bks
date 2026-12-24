package com.bks.model.data.local.sync

import com.bks.model.data.remote.sync.toEntity
import com.bks.model.data.remote.sync.entityId
import com.bks.model.data.remote.sync.entityType
import com.bks.model.data.remote.sync.isPristineGeneratedDefault
import com.bks.model.data.remote.sync.isPristineGeneratedDefaultCandidate
import com.bks.model.data.remote.sync.latestByEntity
import com.bks.model.data.remote.sync.remoteApplyComparator
import com.bks.model.data.remote.sync.toCanonicalRecord
import com.bks.model.data.remote.sync.toMetadata
import com.bks.model.data.remote.sync.toPayload
import com.bks.model.data.local.database.CategorizationRuleDao
import com.bks.model.data.local.database.CategoryDao
import com.bks.model.data.local.database.FundingAccountDao
import com.bks.model.data.local.database.IgnoredEntryDao
import com.bks.model.data.local.database.LedgerBookDao
import com.bks.model.data.local.database.LedgerEntryDao
import com.bks.model.data.local.database.LedgerSyncDao
import com.bks.model.data.local.database.LocalSettingsDao
import com.bks.model.data.local.database.PendingEntryDao
import com.bks.api.LedgerSyncConflictContract
import com.bks.api.LedgerSyncEntityTypeContract
import com.bks.api.LedgerSyncJsonContracts
import com.bks.api.LedgerSyncMutationResultContract
import com.bks.api.LedgerSyncPayloadContract
import com.bks.api.LedgerSyncRecordContract
import com.bks.model.data.local.database.AccountSyncMetadataEntity
import com.bks.model.data.local.database.AccountSyncOutboxEntity
import com.bks.model.data.local.database.BksDatabase
import com.bks.model.domain.ledger.FundingAccountSourceScope
import com.bks.model.domain.sync.LedgerSyncConflictChoice
import com.bks.model.data.local.database.IgnoredEntryEntity
import com.bks.model.data.local.database.PendingEntryEntity
internal class LedgerSyncSnapshotOperations(
    private val database: BksDatabase,
    private val recordApplier: LedgerSyncRecordApplier,
    private val clock: () -> Long,
    private val idGenerator: () -> String
) {
    suspend fun applyPushResults(results: List<LedgerSyncMutationResultContract>) {
        // A plain entry acknowledgement cannot remap parent identities. Defer the
        // full check until the last batch, but never defer an edit made in flight.
        var needsReconciliation = false
        for (result in results) {
            val sent = applyPushResult(database, recordApplier, result)
            val plainEntry = sent?.entityType == LedgerSyncEntityTypeContract.LEDGER_ENTRY.name &&
                !sent.hasNewerLocalChange && !sent.deleted
            val remapped = result.canonicalEntityId != null && result.canonicalEntityId != sent?.entityId
            if (!plainEntry || !result.accepted || remapped) {
                needsReconciliation = true
            }
        }
        val dao = database.ledgerSyncDao()
        if ((needsReconciliation || !dao.hasUploadableMutation()) && dao.getState()?.enabled == true) {
            recordApplier.ensureFundingSyncIds()
            reconcileOutbox()
        }
    }

    suspend fun applyRemote(
        records: List<LedgerSyncRecordContract>,
        conflicts: List<LedgerSyncConflictContract>
    ) {
        val conflictingKeys = conflicts.mapTo(mutableSetOf()) { it.entityType.name to it.entityId }
        val preserveLocalKeys = conflicts.filter { hasNewerLocalChange(database, it) }
            .mapTo(mutableSetOf()) { it.entityType.name to it.entityId }
        records.latestByEntity().sortedWith(remoteApplyComparator).forEach { record ->
            applyRemoteRecord(database, recordApplier, record, conflictingKeys, preserveLocalKeys)
        }
        conflicts.forEach { conflict -> applyRemoteConflict(conflict) }
    }

    private suspend fun applyRemoteConflict(conflict: LedgerSyncConflictContract) {
        val pending = database.ledgerSyncDao().findOutbox(conflict.entityType.name, conflict.entityId)
        val previous = database.ledgerSyncDao().getConflict(conflict.conflictId)
        if (conflict.isPristineGeneratedDefaultCandidate() &&
            pending?.hasNewerLocalChange != true && previous?.hasNewerLocalChange != true
        ) {
            val canonical = conflict.toCanonicalRecord()
            recordApplier.apply(canonical)
            database.ledgerSyncDao().upsertMetadata(canonical.toMetadata())
            database.ledgerSyncDao().deleteConflict(conflict.conflictId)
            pending?.let { database.ledgerSyncDao().deleteOutbox(it.mutationId) }
            return
        }
        val hasNewerLocalChange = pending?.hasNewerLocalChange
            ?: previous?.hasNewerLocalChange
            ?: false
        val localPayload = if (hasNewerLocalChange) {
            database.currentPayload(conflict.entityType, conflict.entityId)
        } else null
        val entity = conflict.toEntity()
        val updated = entity.copy(
            hasNewerLocalChange = hasNewerLocalChange,
            candidateDeleted = if (hasNewerLocalChange) localPayload == null else conflict.candidateDeleted,
            candidatePayload = if (hasNewerLocalChange) localPayload else entity.candidatePayload
        )
        database.ledgerSyncDao().upsertConflict(updated)
        pending?.let { database.ledgerSyncDao().deleteOutbox(it.mutationId) }
        val metadata = database.ledgerSyncDao().getMetadata(conflict.entityType.name, conflict.entityId)
        database.ledgerSyncDao().upsertMetadata(
            (metadata ?: AccountSyncMetadataEntity(
                conflict.entityType.name,
                conflict.entityId,
                conflict.canonicalVersion,
                entity.canonicalPayload,
                conflict.canonicalDeleted
            )).copy(blockedByConflict = true)
        )
    }

    suspend fun replaceFormalData(
        records: List<LedgerSyncRecordContract>,
        resetActiveLedger: Boolean
    ) {
        val pendingEntries = database.pendingEntryDao().listPendingEntries()
        val ignoredEntries = database.ignoredEntryDao().listAll()
        database.ledgerEntryDao().deleteAll()
        database.fundingAccountDao().deleteAll()
        database.categoryDao().deleteAll()
        database.ledgerBookDao().deleteAll()
        database.categorizationRuleDao().deleteAll()
        database.ledgerSyncDao().deleteAllMetadata()
        database.ledgerSyncDao().deleteAllOutbox()
        database.ledgerSyncDao().deleteAllConflicts()
        records.latestByEntity().sortedWith(remoteApplyComparator).forEach { record ->
            recordApplier.apply(record)
            database.ledgerSyncDao().upsertMetadata(record.toMetadata())
        }
        recordApplier.ensureAtLeastOneLedgerBook()
        restoreDeviceQueueReferences(pendingEntries, ignoredEntries)
        val firstLedger = database.ledgerBookDao().getAll().first()
        database.localSettingsDao().getById()?.let { settings ->
            if (resetActiveLedger || database.ledgerBookDao().getById(settings.activeLedgerId) == null) {
                database.localSettingsDao().upsert(settings.copy(activeLedgerId = firstLedger.id))
            }
        }
    }

    suspend fun mergeSnapshot(records: List<LedgerSyncRecordContract>) {
        recordApplier.ensureFundingSyncIds()
        canonicalizeBusinessKeys(database, recordApplier, records)
        val local = hashMapOf<Pair<LedgerSyncEntityTypeContract, String>, LedgerSyncPayloadContract>()
        forEachCurrentPayload { payload -> local[payload.entityType() to payload.entityId()] = payload }
        records.latestByEntity().sortedWith(remoteApplyComparator).forEach { record ->
            val key = record.entityType to record.entityId
            val localContract = local.remove(key)
            val localPayload = localContract?.let { LedgerSyncJsonContracts.encodePayload(record.entityType, it) }
            val metadata = record.toMetadata()
            database.ledgerSyncDao().upsertMetadata(metadata)
            if (localContract == null) {
                recordApplier.apply(record)
            } else if (localPayload != metadata.syncedPayload || record.deleted) {
                recordApplier.apply(record)
                if (!localContract.isPristineGeneratedDefault()) {
                    enqueue(record.entityType, record.entityId, baseVersion = 0, deleted = false, payload = localPayload)
                }
            }
        }
        reconcileOutbox()
    }

    suspend fun resolved(
        record: LedgerSyncRecordContract,
        conflictId: String,
        choice: LedgerSyncConflictChoice
    ) {
        val conflict = database.ledgerSyncDao().getConflict(conflictId)
        val localPayload = if (choice == LedgerSyncConflictChoice.CANDIDATE &&
            conflict?.hasNewerLocalChange == true) {
            database.currentPayload(record.entityType, record.entityId)
        } else null
        val metadata = record.toMetadata()
        val retainLocal = choice == LedgerSyncConflictChoice.CANDIDATE &&
            conflict?.hasNewerLocalChange == true &&
            (localPayload != metadata.syncedPayload || record.deleted)
        if (!retainLocal) recordApplier.apply(record)
        database.ledgerSyncDao().upsertMetadata(metadata)
        database.ledgerSyncDao().deleteConflict(conflictId)
        if (retainLocal) {
            enqueue(
                record.entityType, record.entityId, record.version,
                deleted = localPayload == null, payload = localPayload
            )
        }
    }

    suspend fun reconcileOutbox() {
        val dao = database.ledgerSyncDao()
        val unmatched = dao.getAllMetadata().associateByTo(linkedMapOf()) { it.entityType to it.entityId }
        val pending = dao.outboxKeys().mapTo(hashSetOf()) { it.entityType to it.entityId }
        forEachCurrentPayload { current ->
            val type = current.entityType()
            val id = current.entityId()
            val key = type.name to id
            val metadata = unmatched.remove(key)
            if (metadata?.blockedByConflict == true || key in pending) return@forEachCurrentPayload
            val payload = LedgerSyncJsonContracts.encodePayload(type, current)
            if (metadata?.syncedPayload != payload) {
                enqueue(type, id, metadata?.serverVersion ?: 0, deleted = false, payload = payload)
            }
        }
        unmatched.forEach { (key, metadata) ->
            if (!metadata.deleted && !metadata.blockedByConflict && key !in pending) {
                enqueue(
                    LedgerSyncEntityTypeContract.valueOf(metadata.entityType),
                    metadata.entityId,
                    metadata.serverVersion,
                    deleted = true,
                    payload = null
                )
            }
        }
    }

    private suspend fun forEachCurrentPayload(consume: suspend (LedgerSyncPayloadContract) -> Unit) {
        val funding = database.fundingAccountDao().getAllFundingAccounts()
        val fundingById = funding.associateBy { it.id }
        database.categoryDao().getAllCategories().forEach { consume(it.toPayload()) }
        funding.forEach { consume(it.toPayload()) }
        database.ledgerBookDao().getAll().forEach { consume(it.toPayload()) }
        database.ledgerEntryDao().listAllLedgerEntries().forEach { entry ->
            consume(entry.toPayload(fundingById[entry.fundingAccountId]?.syncId))
        }
        database.categorizationRuleDao().listRules().forEach { consume(it.toPayload()) }
    }

    private suspend fun enqueue(
        type: LedgerSyncEntityTypeContract,
        id: String,
        baseVersion: Long,
        deleted: Boolean,
        payload: String?
    ) {
        database.ledgerSyncDao().upsertOutbox(
            AccountSyncOutboxEntity(
                mutationId = idGenerator(),
                entityType = type.name,
                entityId = id,
                baseVersion = baseVersion,
                deleted = deleted,
                payload = payload,
                createdAtMillis = clock()
            )
        )
    }

    private suspend fun restoreDeviceQueueReferences(
        pendingEntries: List<PendingEntryEntity>,
        ignoredEntries: List<IgnoredEntryEntity>
    ) {
        val validCategoryIds = database.categoryDao().getAllCategories().mapTo(mutableSetOf()) { it.id }
        val validFundingIds = database.fundingAccountDao().getAllFundingAccounts().mapTo(mutableSetOf()) { it.id }
        pendingEntries.forEach { previous ->
            database.pendingEntryDao().getById(previous.id)?.let { current ->
                database.pendingEntryDao().upsert(
                    current.copy(
                        suggestedCategoryId = previous.suggestedCategoryId?.takeIf(validCategoryIds::contains),
                        fundingAccountId = previous.fundingAccountId?.takeIf(validFundingIds::contains)
                    )
                )
            }
        }
        ignoredEntries.forEach { previous ->
            database.ignoredEntryDao().getById(previous.id)?.let { current ->
                database.ignoredEntryDao().upsert(
                    current.copy(
                        suggestedCategoryId = previous.suggestedCategoryId?.takeIf(validCategoryIds::contains),
                        fundingAccountId = previous.fundingAccountId?.takeIf(validFundingIds::contains)
                    )
                )
            }
        }
    }

}

private suspend fun BksDatabase.currentPayload(type: LedgerSyncEntityTypeContract, id: String): String? {
    val payload = when (type) {
        LedgerSyncEntityTypeContract.CATEGORY -> categoryDao().getCategory(id)?.toPayload()
        LedgerSyncEntityTypeContract.FUNDING_ACCOUNT -> fundingAccountDao().findBySyncId(id)?.toPayload()
        LedgerSyncEntityTypeContract.LEDGER_BOOK -> ledgerBookDao().getById(id)?.toPayload()
        LedgerSyncEntityTypeContract.LEDGER_ENTRY -> ledgerEntryDao().getById(id)?.let { entry ->
            val syncId = entry.fundingAccountId?.let { fundingAccountDao().getById(it)?.syncId }
            entry.toPayload(syncId)
        }
        LedgerSyncEntityTypeContract.CATEGORIZATION_RULE -> categorizationRuleDao().getById(id)?.toPayload()
    }
    return payload?.let { LedgerSyncJsonContracts.encodePayload(type, it) }
}

private suspend fun hasNewerLocalChange(
    database: BksDatabase,
    conflict: LedgerSyncConflictContract
): Boolean = database.ledgerSyncDao().findOutbox(conflict.entityType.name, conflict.entityId)
    ?.hasNewerLocalChange == true ||
    database.ledgerSyncDao().getConflict(conflict.conflictId)?.hasNewerLocalChange == true

private suspend fun applyRemoteRecord(
    database: BksDatabase,
    recordApplier: LedgerSyncRecordApplier,
    record: LedgerSyncRecordContract,
    conflictingKeys: Set<Pair<String, String>>,
    preserveLocalKeys: Set<Pair<String, String>>
) {
    val key = record.entityType.name to record.entityId
    val blocked = database.ledgerSyncDao().getMetadata(record.entityType.name, record.entityId)
        ?.blockedByConflict == true
    val pending = database.ledgerSyncDao().findOutbox(record.entityType.name, record.entityId)
    if (shouldApplyRemoteRecord(key, pending, blocked, conflictingKeys, preserveLocalKeys)) {
        recordApplier.apply(record)
    }
    database.ledgerSyncDao().upsertMetadata(record.toMetadata().copy(blockedByConflict = blocked))
}

private fun shouldApplyRemoteRecord(
    key: Pair<String, String>,
    pending: AccountSyncOutboxEntity?,
    blocked: Boolean,
    conflictingKeys: Set<Pair<String, String>>,
    preserveLocalKeys: Set<Pair<String, String>>
): Boolean {
    if (key in preserveLocalKeys) return false
    if (blocked && key !in conflictingKeys) return false
    if (pending == null) return true
    return key in conflictingKeys && !pending.hasNewerLocalChange
}

private suspend fun applyPushResult(
    database: BksDatabase,
    recordApplier: LedgerSyncRecordApplier,
    result: LedgerSyncMutationResultContract
): AccountSyncOutboxEntity? {
    val outbox = database.ledgerSyncDao().getOutbox(result.mutationId) ?: return null
    val canonicalId = result.canonicalEntityId ?: outbox.entityId
    val canonicalPayload = remapCanonicalPayload(database, recordApplier, outbox, canonicalId)
    if (result.accepted) {
        if (!outbox.hasNewerLocalChange) {
            val type = LedgerSyncEntityTypeContract.valueOf(outbox.entityType)
            recordApplier.apply(
                LedgerSyncRecordContract(
                    entityType = type,
                    entityId = canonicalId,
                    version = requireNotNull(result.version),
                    revision = requireNotNull(result.revision),
                    deleted = outbox.deleted,
                    payload = canonicalPayload?.let { LedgerSyncJsonContracts.parsePayload(type, it) }
                )
            )
        }
        database.ledgerSyncDao().upsertMetadata(
            AccountSyncMetadataEntity(
                entityType = outbox.entityType,
                entityId = canonicalId,
                serverVersion = requireNotNull(result.version),
                syncedPayload = canonicalPayload,
                deleted = outbox.deleted,
                blockedByConflict = false
            )
        )
    } else {
        if (canonicalId != outbox.entityId) {
            database.ledgerSyncDao().upsertOutbox(
                outbox.copy(entityId = canonicalId, payload = canonicalPayload)
            )
        }
        val metadata = database.ledgerSyncDao().getMetadata(outbox.entityType, canonicalId)
        database.ledgerSyncDao().upsertMetadata(
            (metadata ?: AccountSyncMetadataEntity(
                outbox.entityType, canonicalId, outbox.baseVersion, canonicalPayload, true
            )).copy(blockedByConflict = true)
        )
    }
    if (canonicalId != outbox.entityId) {
        database.ledgerSyncDao().deleteMetadata(outbox.entityType, outbox.entityId)
    }
    if (result.accepted) database.ledgerSyncDao().deleteOutbox(result.mutationId)
    return outbox
}

private suspend fun remapCanonicalPayload(
    database: BksDatabase,
    recordApplier: LedgerSyncRecordApplier,
    outbox: AccountSyncOutboxEntity,
    canonicalId: String
): String? {
    if (canonicalId == outbox.entityId || outbox.payload == null) return outbox.payload
    val type = LedgerSyncEntityTypeContract.valueOf(outbox.entityType)
    val payload = LedgerSyncJsonContracts.parsePayload(type, outbox.payload)
    val remapped = when (payload) {
        is LedgerSyncPayloadContract.Category -> {
            database.categoryDao().getCategory(outbox.entityId)?.let { local ->
                recordApplier.remapCategoryIdentity(local, canonicalId, local.name)
            }
            payload.copy(id = canonicalId)
        }
        is LedgerSyncPayloadContract.FundingAccount -> {
            database.fundingAccountDao().findBySyncId(outbox.entityId)?.let { local ->
                check(database.fundingAccountDao().setSyncId(local.id, canonicalId) == 1)
            }
            payload.copy(syncId = canonicalId)
        }
        else -> payload
    }
    return LedgerSyncJsonContracts.encodePayload(type, remapped)
}

private suspend fun canonicalizeBusinessKeys(
    database: BksDatabase,
    recordApplier: LedgerSyncRecordApplier,
    records: List<LedgerSyncRecordContract>
) {
    records.forEach { record ->
        if (record.deleted) return@forEach
        when (val payload = record.payload) {
            is LedgerSyncPayloadContract.Category ->
                canonicalizeCategory(database, recordApplier, payload)
            is LedgerSyncPayloadContract.FundingAccount ->
                canonicalizeFundingAccount(database, payload)
            else -> Unit
        }
    }
}

private suspend fun canonicalizeCategory(
    database: BksDatabase,
    recordApplier: LedgerSyncRecordApplier,
    payload: LedgerSyncPayloadContract.Category
) {
    val local = database.categoryDao().findByName(payload.name)
    if (local == null || local.id == payload.id) return
    recordApplier.remapCategoryIdentity(local, payload.id, payload.name)
    database.ledgerSyncDao().deleteOutboxForEntity(
        LedgerSyncEntityTypeContract.CATEGORY.name,
        local.id
    )
}

private suspend fun canonicalizeFundingAccount(
    database: BksDatabase,
    payload: LedgerSyncPayloadContract.FundingAccount
) {
    val scope = FundingAccountSourceScope.valueOf(payload.sourceScope)
    val local = database.fundingAccountDao().findByScopeAndLabel(scope, payload.label)
    if (local == null || local.syncId == payload.syncId) return
    local.syncId?.let { oldSyncId ->
        database.ledgerSyncDao().deleteOutboxForEntity(
            LedgerSyncEntityTypeContract.FUNDING_ACCOUNT.name,
            oldSyncId
        )
    }
    check(database.fundingAccountDao().setSyncId(local.id, payload.syncId) == 1)
}
