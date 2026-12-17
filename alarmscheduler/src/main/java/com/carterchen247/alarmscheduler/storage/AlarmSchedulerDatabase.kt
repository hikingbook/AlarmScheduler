package com.carterchen247.alarmscheduler.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [AlarmStateEntity::class],
    version = 2
)
internal abstract class AlarmSchedulerDatabase : RoomDatabase() {

    abstract fun getAlarmStateDao(): AlarmStateDao

    companion object {
        private const val DB_NAME = "AlarmScheduler"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE AlarmStateEntity ADD COLUMN occurrenceId TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE AlarmStateEntity ADD COLUMN removed INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun buildDatabase(context: Context) =
            Room.databaseBuilder(
                context,
                AlarmSchedulerDatabase::class.java,
                DB_NAME,
            ).addMigrations(MIGRATION_1_2).build()
    }
}