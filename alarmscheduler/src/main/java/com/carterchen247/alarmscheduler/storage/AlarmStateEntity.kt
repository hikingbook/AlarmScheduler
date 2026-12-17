package com.carterchen247.alarmscheduler.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.TypeConverters
import com.carterchen247.alarmscheduler.model.AlarmInfo
import com.carterchen247.alarmscheduler.model.DataPayload
import com.carterchen247.alarmscheduler.storage.converter.DataPayloadTypeConverter

@Entity
@TypeConverters(DataPayloadTypeConverter::class)
internal data class AlarmStateEntity(
    val type: Int = -1,
    val triggerTime: Long = -1,
    val dataPayload: DataPayload? = null,
    @PrimaryKey val id: Int = 0,
    @ColumnInfo(defaultValue = "''") val occurrenceId: String = "",
    @ColumnInfo(defaultValue = "0") val removed: Boolean = false
) {
    fun toAlarmInfo(): AlarmInfo {
        return AlarmInfo(type, triggerTime, id, dataPayload).also {
            it.occurrenceId = occurrenceId
        }
    }

    companion object {
        fun create(alarmInfo: AlarmInfo): AlarmStateEntity {
            return alarmInfo.run {
                AlarmStateEntity(
                    alarmType,
                    triggerTime,
                    dataPayload,
                    alarmId,
                    occurrenceId
                )
            }
        }
    }
}