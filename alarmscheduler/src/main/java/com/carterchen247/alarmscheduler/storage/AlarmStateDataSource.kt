package com.carterchen247.alarmscheduler.storage

import com.carterchen247.alarmscheduler.model.AlarmInfo

interface AlarmStateDataSource {
    suspend fun addAlarm(alarmInfo: AlarmInfo): Long
    suspend fun getAlarms(): List<AlarmInfo>
    suspend fun removeAlarm(alarmId: Int)

    suspend fun getAlarm(alarmId: Int): AlarmInfo? = getAlarms().firstOrNull { it.alarmId == alarmId }

    // Existing data sources can remove immediately; Room keeps a durable tombstone instead.
    suspend fun markRemoved(alarmId: Int, occurrenceId: String): Boolean {
        val current = getAlarm(alarmId) ?: return false
        if (current.occurrenceId != occurrenceId) return false
        removeAlarm(alarmId)
        return true
    }

    suspend fun deleteRemoved(alarmId: Int, occurrenceId: String) = Unit
    suspend fun getRemovedAlarms(): List<RemovedAlarm> = emptyList()
}