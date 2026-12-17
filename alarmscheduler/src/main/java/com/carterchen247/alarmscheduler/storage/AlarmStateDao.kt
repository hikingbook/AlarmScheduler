package com.carterchen247.alarmscheduler.storage

import androidx.room.*

@Dao
internal interface AlarmStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntity(entity: AlarmStateEntity): Long

    @Query("UPDATE AlarmStateEntity SET removed = 1 WHERE id = :alarmId AND occurrenceId = :occurrenceId AND removed = 0")
    suspend fun markRemoved(alarmId: Int, occurrenceId: String): Int

    @Query("DELETE FROM AlarmStateEntity WHERE id = :alarmId AND occurrenceId = :occurrenceId AND removed = 1")
    suspend fun deleteRemoved(alarmId: Int, occurrenceId: String)

    @Query("SELECT id AS alarmId, occurrenceId FROM AlarmStateEntity WHERE removed = 1")
    suspend fun selectRemoved(): List<RemovedAlarm>

    @Query("SELECT * FROM AlarmStateEntity WHERE id = :alarmId AND removed = 0")
    suspend fun selectById(alarmId: Int): AlarmStateEntity?

    @Query("SELECT * FROM AlarmStateEntity WHERE removed = 0")
    suspend fun selectAll(): List<AlarmStateEntity>
}