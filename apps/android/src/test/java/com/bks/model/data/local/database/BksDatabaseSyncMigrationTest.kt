package com.bks.model.data.local.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BksDatabaseSyncMigrationTest {
    @Test
    fun migrationFromThirteenPreservesPendingMutationAndConflictWithNoNewerChange() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-13-14-${System.nanoTime()}.db"
        context.deleteDatabase(name)
        val initialized = Room.databaseBuilder(context, BksDatabase::class.java, name)
            .allowMainThreadQueries().build()
        initialized.openHelper.writableDatabase
        initialized.close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            restoreVersionThirteenSyncTables(old)
            old.execSQL(
                "INSERT INTO account_sync_outbox VALUES ('old-mutation', 'CATEGORY', 'food', 1, 0, '{}', 100)"
            )
            old.execSQL(
                "INSERT INTO account_sync_conflicts VALUES ('old-conflict', 'CATEGORY', 'food', 2, 0, '{}', 0, '{}', 100)"
            )
            old.execSQL("PRAGMA user_version = 13")
        }
        val migrated = Room.databaseBuilder(context, BksDatabase::class.java, name)
            .addMigrations(BksDatabase.MIGRATION_13_14)
            .allowMainThreadQueries().build()
        assertEquals(false, migrated.ledgerSyncDao().getOutbox("old-mutation")?.hasNewerLocalChange)
        assertEquals(false, migrated.ledgerSyncDao().getConflict("old-conflict")?.hasNewerLocalChange)
        assertEquals("{}", migrated.ledgerSyncDao().getOutbox("old-mutation")?.payload)
        migrated.close()
        context.deleteDatabase(name)
        Unit
    }
}

internal fun restoreVersionThirteenSyncTables(database: SQLiteDatabase) {
    database.execSQL("DROP TABLE account_sync_outbox")
    database.execSQL("DROP TABLE account_sync_conflicts")
    database.execSQL(
        """CREATE TABLE account_sync_outbox (
            mutation_id TEXT NOT NULL PRIMARY KEY, entity_type TEXT NOT NULL,
            entity_id TEXT NOT NULL, base_version INTEGER NOT NULL,
            deleted INTEGER NOT NULL, payload TEXT, created_at_millis INTEGER NOT NULL
        )""".trimIndent()
    )
    database.execSQL(
        "CREATE INDEX index_account_sync_outbox_entity_type_entity_id " +
            "ON account_sync_outbox(entity_type, entity_id)"
    )
    database.execSQL(
        """CREATE TABLE account_sync_conflicts (
            conflict_id TEXT NOT NULL PRIMARY KEY, entity_type TEXT NOT NULL,
            entity_id TEXT NOT NULL, canonical_version INTEGER NOT NULL,
            canonical_deleted INTEGER NOT NULL, canonical_payload TEXT,
            candidate_deleted INTEGER NOT NULL, candidate_payload TEXT,
            created_at_millis INTEGER NOT NULL
        )""".trimIndent()
    )
}
