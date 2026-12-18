package com.astron.app.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TransferSessionEntity::class,
        TransferFileEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AstronDatabase : RoomDatabase() {
    abstract fun transferDao(): TransferDao

    companion object {
        const val DATABASE_NAME = "astron_database.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE transfer_sessions ADD COLUMN peerPort INTEGER NOT NULL DEFAULT 52737"
                )
            }
        }
    }
}
