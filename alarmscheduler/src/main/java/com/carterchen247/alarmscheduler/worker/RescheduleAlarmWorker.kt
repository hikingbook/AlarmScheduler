package com.carterchen247.alarmscheduler.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.carterchen247.alarmscheduler.ServiceLocator
import com.carterchen247.alarmscheduler.error.ErrorHandler
import com.carterchen247.alarmscheduler.error.ExceptionFactory
import kotlinx.coroutines.CancellationException

internal class RescheduleAlarmWorker(context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            val scheduler = ServiceLocator.provideAlarmSchedulerImpl()
            val occurrenceId = inputData.getString(OCCURRENCE_ID)
            if (occurrenceId != null) {
                scheduler.retryRemoval(inputData.getInt(ALARM_ID, 0), occurrenceId)
            } else {
                scheduler.rescheduleAlarms()
            }
            Result.success()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ErrorHandler.handleError(ExceptionFactory.failedToRescheduleAlarms(exception))
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "com.carterchen247.alarmscheduler.RESCHEDULE_ALARMS"

        private const val ALARM_ID = "alarmId"
        private const val OCCURRENCE_ID = "occurrenceId"

        fun enqueueRemoval(context: Context, alarmId: Int, occurrenceId: String) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "$WORK_NAME.REMOVE.$alarmId.$occurrenceId",
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<RescheduleAlarmWorker>()
                    .setInputData(workDataOf(ALARM_ID to alarmId, OCCURRENCE_ID to occurrenceId))
                    .build()
            )
        }

        fun enqueue(context: Context) {
            // Serialize restoration, retaining broadcasts received during an active pass.
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<RescheduleAlarmWorker>().build()
            )
        }
    }
}
