package com.bks.model.data.local.database

import com.bks.model.data.local.settings.DefaultCategorizationRules
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

object BksDatabaseProvider {
    @Volatile
    private var instance: BksDatabase? = null

    fun get(context: Context): BksDatabase =
        instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                BksDatabase::class.java,
                "bks.db"
            )
                .addMigrations(
                    BksDatabase.MIGRATION_1_2,
                    BksDatabase.MIGRATION_2_3,
                    BksDatabase.MIGRATION_3_4,
                    BksDatabase.MIGRATION_4_5,
                    BksDatabase.MIGRATION_5_6,
                    BksDatabase.MIGRATION_6_7,
                    BksDatabase.MIGRATION_7_8,
                    BksDatabase.MIGRATION_8_9,
                    BksDatabase.MIGRATION_9_10,
                    BksDatabase.MIGRATION_10_11,
                    BksDatabase.MIGRATION_11_12,
                    BksDatabase.MIGRATION_12_13,
                    BksDatabase.MIGRATION_13_14
                )
                .addCallback(DEFAULT_CATEGORIZATION_RULES_CALLBACK)
                .build()
                .also { instance = it }
        }
}

internal val DEFAULT_CATEGORIZATION_RULES_CALLBACK = object : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) {
        DefaultCategorizationRules.insertMissing(db)
        db.execSQL(
            """
            INSERT OR IGNORE INTO ledger_books (id, name, created_at_epoch_millis)
            VALUES (?, ?, 0)
            """.trimIndent(),
            arrayOf(DEFAULT_LEDGER_BOOK_ID, DEFAULT_LEDGER_BOOK_NAME)
        )
        db.execSQL(
            """
            INSERT OR IGNORE INTO local_settings (
                id, ai_consent_granted, enhanced_context_granted,
                active_ledger_id, automatic_bookkeeping_enabled
            ) VALUES (?, 0, 0, ?, 0)
            """.trimIndent(),
            arrayOf(LOCAL_SETTINGS_ID, DEFAULT_LEDGER_BOOK_ID)
        )
    }
}
