package com.carterchen247.alarmscheduler.storage

import com.carterchen247.alarmscheduler.model.AlarmInfo

internal class AlarmStateRepository(
    private val alarmStateDao: AlarmStateDao
) : AlarmStateDataSource {

    override suspend fun addAlarm(alarmInfo: AlarmInfo): Long {
        return alarmStateDao.insertEntity(AlarmStateEntity.create(alarmInfo))
    }

    override suspend fun getAlarm(alarmId: Int): AlarmInfo? {
        return alarmStateDao.selectById(alarmId)?.toAlarmInfo()
    }

    override suspend fun getAlarms(): List<AlarmInfo> {
        return alarmStateDao.selectAll().map { it.toAlarmInfo() }
    }

    override suspend fun removeAlarm(alarmId: Int) {
        val current = getAlarm(alarmId) ?: return
        markRemoved(alarmId, current.occurrenceId)
        deleteRemoved(alarmId, current.occurrenceId)
    }

    override suspend fun markRemoved(alarmId: Int, occurrenceId: String): Boolean {
        return alarmStateDao.markRemoved(alarmId, occurrenceId) != 0
    }

    override suspend fun deleteRemoved(alarmId: Int, occurrenceId: String) {
        alarmStateDao.deleteRemoved(alarmId, occurrenceId)
    }

    override suspend fun getRemovedAlarms(): List<RemovedAlarm> {
        return alarmStateDao.selectRemoved()
    }
}