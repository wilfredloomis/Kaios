package com.kaios.runner.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [InstalledApp::class], version = 3, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun appDao(): AppDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        /**
         * Adds the per-app legacy viewport columns. Existing rows keep NULL, which means
         * "no override" — those apps fall back to their compatibility profile's dimensions
         * until they are reinstalled.
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE apps ADD COLUMN viewport_width INTEGER")
                db.execSQL("ALTER TABLE apps ADD COLUMN viewport_height INTEGER")
                db.execSQL("ALTER TABLE apps ADD COLUMN viewport_source TEXT")
            }
        }

        /** Adds the per-app User-Agent preference. NULL means "follow the global setting". */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE apps ADD COLUMN user_agent_mode TEXT")
                db.execSQL("ALTER TABLE apps ADD COLUMN user_agent TEXT")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "kaios_runner.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build().also { INSTANCE = it }
            }
        }
    }
}
