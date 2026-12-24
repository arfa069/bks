package com.bks.model.data.local.database

import com.bks.model.data.remote.sync.entityId
import com.bks.model.data.remote.sync.entityType
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class SyncOutboxKey(val entityType: String, val entityId: String)

@Dao
interface LedgerSyncDao {
    @Query(
        """
        SELECT (SELECT COUNT(*) FROM categories)
             + (SELECT COUNT(*) FROM funding_accounts)
             + (SELECT COUNT(*) FROM ledger_books)
             + (SELECT COUNT(*) FROM ledger_entries)
             + (SELECT COUNT(*) FROM categorization_rules)
        """
    )
    suspend fun formalRecordCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertState(state: AccountSyncStateEntity)

    @Query("SELECT * FROM account_sync_state WHERE id = :id")
    suspend fun getState(id: String = ACCOUNT_SYNC_STATE_ID): AccountSyncStateEntity?

    @Query("SELECT * FROM account_sync_state WHERE id = :id")
    fun observeState(id: String = ACCOUNT_SYNC_STATE_ID): Flow<AccountSyncStateEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMetadata(metadata: AccountSyncMetadataEntity)

    @Query("SELECT * FROM account_sync_metadata WHERE entity_type = :entityType AND entity_id = :entityId")
    suspend fun getMetadata(entityType: String, entityId: String): AccountSyncMetadataEntity?

    @Query("SELECT * FROM account_sync_metadata")
    suspend fun getAllMetadata(): List<AccountSyncMetadataEntity>

    @Query("DELETE FROM account_sync_metadata")
    suspend fun deleteAllMetadata()

    @Query("UPDATE account_sync_metadata SET blocked_by_conflict = 0 WHERE blocked_by_conflict = 1")
    suspend fun unblockAllMetadata()

    @Query("DELETE FROM account_sync_metadata WHERE entity_type = :entityType AND entity_id = :entityId")
    suspend fun deleteMetadata(entityType: String, entityId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOutbox(item: AccountSyncOutboxEntity)

    @Query("SELECT entity_type AS entityType, entity_id AS entityId FROM account_sync_outbox")
    suspend fun outboxKeys(): List<SyncOutboxKey>

    @Query("SELECT * FROM account_sync_outbox WHERE entity_type = :entityType AND entity_id = :entityId LIMIT 1")
    suspend fun findOutbox(entityType: String, entityId: String): AccountSyncOutboxEntity?

    @Query("""
        SELECT o.* FROM account_sync_outbox o
        LEFT JOIN account_sync_metadata m ON m.entity_type = o.entity_type AND m.entity_id = o.entity_id
        WHERE COALESCE(m.blocked_by_conflict, 0) = 0
        ORDER BY o.created_at_millis, o.mutation_id LIMIT :limit
    """)
    suspend fun listOutbox(limit: Int): List<AccountSyncOutboxEntity>

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM account_sync_outbox o
            LEFT JOIN account_sync_metadata m ON m.entity_type = o.entity_type AND m.entity_id = o.entity_id
            WHERE COALESCE(m.blocked_by_conflict, 0) = 0
        )
        """
    )
    suspend fun hasUploadableMutation(): Boolean

    @Query("SELECT * FROM account_sync_outbox WHERE mutation_id = :mutationId")
    suspend fun getOutbox(mutationId: String): AccountSyncOutboxEntity?

    @Query("SELECT COUNT(*) FROM account_sync_outbox")
    fun observeOutboxCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM account_sync_outbox")
    suspend fun outboxCount(): Int

    @Query("DELETE FROM account_sync_outbox WHERE mutation_id = :mutationId")
    suspend fun deleteOutbox(mutationId: String): Int

    @Query("DELETE FROM account_sync_outbox WHERE entity_type = :entityType AND entity_id = :entityId")
    suspend fun deleteOutboxForEntity(entityType: String, entityId: String): Int

    @Query("DELETE FROM account_sync_outbox")
    suspend fun deleteAllOutbox()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConflict(conflict: AccountSyncConflictEntity)

    @Query("SELECT * FROM account_sync_conflicts ORDER BY created_at_millis, conflict_id")
    fun observeConflicts(): Flow<List<AccountSyncConflictEntity>>

    @Query("SELECT * FROM account_sync_conflicts WHERE conflict_id = :conflictId")
    suspend fun getConflict(conflictId: String): AccountSyncConflictEntity?

    @Query("SELECT * FROM account_sync_conflicts WHERE entity_type = :entityType AND entity_id = :entityId LIMIT 1")
    suspend fun getConflictForEntity(entityType: String, entityId: String): AccountSyncConflictEntity?

    @Query("DELETE FROM account_sync_conflicts WHERE conflict_id = :conflictId")
    suspend fun deleteConflict(conflictId: String): Int

    @Query("DELETE FROM account_sync_conflicts")
    suspend fun deleteAllConflicts()
}
