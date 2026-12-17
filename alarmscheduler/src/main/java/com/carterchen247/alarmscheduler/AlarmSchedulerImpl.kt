package com.carterchen247.alarmscheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.AlarmManagerCompat
import com.carterchen247.alarmscheduler.compat.CompatService
import com.carterchen247.alarmscheduler.constant.Constant
import com.carterchen247.alarmscheduler.error.AlarmSchedulerErrorHandler
import com.carterchen247.alarmscheduler.error.ErrorHandler
import com.carterchen247.alarmscheduler.error.ExceptionFactory
import com.carterchen247.alarmscheduler.event.AlarmSchedulerEventObserver
import com.carterchen247.alarmscheduler.event.EventDispatcher
import com.carterchen247.alarmscheduler.extension.toBundle
import com.carterchen247.alarmscheduler.logger.AlarmSchedulerLogger
import com.carterchen247.alarmscheduler.logger.LogMessage
import com.carterchen247.alarmscheduler.logger.Logger
import com.carterchen247.alarmscheduler.model.*
import com.carterchen247.alarmscheduler.receiver.AlarmTriggerReceiver
import com.carterchen247.alarmscheduler.storage.AlarmStateDataSource
import com.carterchen247.alarmscheduler.task.AlarmTaskFactory
import com.carterchen247.alarmscheduler.worker.RescheduleAlarmWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal class AlarmSchedulerImpl(
    private val context: Context,
    private val alarmManager: AlarmManager,
    private val alarmStateDataSource: AlarmStateDataSource,
    private val compatService: CompatService,
) : AlarmSchedulerContract {

    private var alarmTaskFactory: AlarmTaskFactory? = null
    private var errorHandler = ErrorHandler
    private val idProvider by lazy { AlarmIdProvider(context) }
    private val alarmOperationsMutex = Mutex()
    // Only system registration and pending-removal bookkeeping use this lock; never database I/O.
    private val alarmRegistrationLock = Any()
    private val pendingRemovals = mutableMapOf<Int, PendingRemoval>()

    private class PendingRemoval(var occurrenceId: String? = null)

    override fun setAlarmTaskFactory(alarmTaskFactory: AlarmTaskFactory) {
        this.alarmTaskFactory = alarmTaskFactory
    }

    override fun setLogger(loggerImpl: AlarmSchedulerLogger) {
        Logger.setDelegate(loggerImpl)
    }

    override fun setErrorHandler(errorHandler: AlarmSchedulerErrorHandler) {
        this.errorHandler.handler = errorHandler
    }

    override fun isAlarmTaskScheduled(alarmId: Int): Boolean {
        return getPendingIntentById(alarmId) != null
    }

    override fun cancelAlarmTask(alarmId: Int) {
        Logger.info(LogMessage.onCancelAlarmTask())
        removeAlarm(alarmId)
    }

    override fun cancelAllAlarmTasks() {
        Logger.info(LogMessage.onCancelAllAlarmTasks())
        applicationScope.launch {
            try {
                alarmStateDataSource.getAlarms().forEach {
                    cancelAlarmTask(it.alarmId)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Throwable) {
                ErrorHandler.handleError(ExceptionFactory.failedToCancelAllAlarmTasks(exception))
            }
        }
    }

    suspend fun completeAlarm(alarmId: Int, occurrenceId: String): Boolean {
        var retryCleanup = false
        val completed = alarmOperationsMutex.withLock {
            val current = alarmStateDataSource.getAlarm(alarmId)
            if (current == null || current.occurrenceId != occurrenceId) {
                return@withLock false
            }
            if (!alarmStateDataSource.markRemoved(alarmId, occurrenceId)) {
                return@withLock false
            }
            val deliver = synchronized(alarmRegistrationLock) {
                try {
                    cancelSystemAlarm(alarmId)
                } catch (exception: Exception) {
                    ErrorHandler.handleError(ExceptionFactory.failedToRemoveAlarmState(exception))
                }
                !pendingRemovals.containsKey(alarmId)
            }
            try {
                alarmStateDataSource.deleteRemoved(alarmId, occurrenceId)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                retryCleanup = true
                ErrorHandler.handleError(ExceptionFactory.failedToRemoveAlarmState(exception))
            }
            deliver
        }
        if (retryCleanup) enqueueRemoval(alarmId, occurrenceId)
        return completed
    }

    private fun removeAlarm(alarmId: Int) {
        synchronized(alarmRegistrationLock) {
            val removal = PendingRemoval()
            pendingRemovals[alarmId] = removal
            try {
                cancelSystemAlarm(alarmId)
            } catch (exception: Exception) {
                ErrorHandler.handleError(ExceptionFactory.failedToCancelAlarmTask(exception))
            }
            // Queue the write before another request can enqueue a change for this ID.
            applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    persistRemoval(alarmId, removal)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Throwable) {
                    val occurrenceId = synchronized(alarmRegistrationLock) { removal.occurrenceId }
                    if (occurrenceId != null) {
                        enqueueRemoval(alarmId, occurrenceId)
                    } else if (synchronized(alarmRegistrationLock) { pendingRemovals[alarmId] === removal }) {
                        RescheduleAlarmWorker.enqueue(context)
                    }
                    ErrorHandler.handleError(ExceptionFactory.failedToCancelAlarmTask(exception))
                }
            }
        }
    }

    private suspend fun persistRemoval(alarmId: Int, removal: PendingRemoval) {
        alarmOperationsMutex.withLock {
            if (!synchronized(alarmRegistrationLock) { pendingRemovals[alarmId] === removal }) {
                return@withLock
            }
            val current = alarmStateDataSource.getAlarm(alarmId)
            if (current != null) {
                synchronized(alarmRegistrationLock) {
                    removal.occurrenceId = current.occurrenceId
                }
                alarmStateDataSource.markRemoved(alarmId, current.occurrenceId)
            }
            synchronized(alarmRegistrationLock) {
                if (pendingRemovals[alarmId] === removal) {
                    pendingRemovals.remove(alarmId)
                }
            }
            removal.occurrenceId?.let { alarmStateDataSource.deleteRemoved(alarmId, it) }
        }
    }

    private fun enqueueRemoval(alarmId: Int, occurrenceId: String) {
        try {
            RescheduleAlarmWorker.enqueueRemoval(context, alarmId, occurrenceId)
        } catch (exception: Exception) {
            // Reboot restoration also sweeps persisted tombstones if cleanup could not be enqueued.
            ErrorHandler.handleError(ExceptionFactory.failedToRemoveAlarmState(exception))
        }
    }

    suspend fun retryRemoval(alarmId: Int, occurrenceId: String) {
        alarmOperationsMutex.withLock {
            alarmStateDataSource.markRemoved(alarmId, occurrenceId)
            synchronized(alarmRegistrationLock) {
                if (pendingRemovals[alarmId]?.occurrenceId == occurrenceId) {
                    pendingRemovals.remove(alarmId)
                }
            }
            alarmStateDataSource.deleteRemoved(alarmId, occurrenceId)
        }
    }

    private fun cancelSystemAlarm(alarmId: Int) {
        getPendingIntentById(alarmId)?.let { pendingIntent ->
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    override fun getScheduledAlarmsAsync(callback: ScheduledAlarmsCallback) {
        applicationScope.launch {
            try {
                val scheduledAlarms = alarmStateDataSource.getAlarms().filter {
                    isAlarmTaskScheduled(it.alarmId)
                }
                callback.onResult(scheduledAlarms)
            } catch (exception: Throwable) {
                ErrorHandler.handleError(ExceptionFactory.failedToGetScheduledAlarmTaskCountAsync(exception))
            }
        }
    }

    override fun addEventObserver(observer: AlarmSchedulerEventObserver) {
        EventDispatcher.addEventObserver(observer)
    }

    override fun removeEventObserver(observer: AlarmSchedulerEventObserver) {
        EventDispatcher.removeObserver(observer)
    }

    override fun schedule(config: AlarmConfig, callback: ScheduleResultCallback?) {
        scheduleAlarm(config.getInfo(), callback)
    }

    override fun canScheduleExactAlarms() = compatService.canScheduleExactAlarmsCompat()

    private fun getPendingIntentById(alarmId: Int): PendingIntent? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_NO_CREATE
        }
        val intent = Intent(context, AlarmTriggerReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            alarmId,
            intent,
            flags
        )
    }

    suspend fun rescheduleAlarms() {
        Logger.info(LogMessage.onRescheduleAlarms())
        var failure: Exception? = null
        val removals = synchronized(alarmRegistrationLock) { pendingRemovals.toList() }
        for ((alarmId, removal) in removals) {
            try {
                persistRemoval(alarmId, removal)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (failure == null) {
                    failure = exception
                } else if (failure !== exception) {
                    failure.addSuppressed(exception)
                }
            }
        }
        for (removed in alarmStateDataSource.getRemovedAlarms()) {
            try {
                retryRemoval(removed.alarmId, removed.occurrenceId)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (failure == null) {
                    failure = exception
                } else if (failure !== exception) {
                    failure.addSuppressed(exception)
                }
            }
        }
        if (!compatService.canScheduleExactAlarmsCompat()) {
            failure?.let { throw it }
            return
        }
        val alarms = alarmStateDataSource.getAlarms()
        Logger.info(LogMessage.onCalculateRescheduleAlarmsTotalCount(alarms.size))
        for (alarmInfo in alarms) {
            try {
                alarmOperationsMutex.withLock {
                    // The snapshot supplies IDs only: a cancelled, completed, or updated alarm
                    // may have changed while earlier alarms were being restored.
                    val currentAlarm = alarmStateDataSource.getAlarm(alarmInfo.alarmId)
                    if (currentAlarm != null) {
                        registerAlarm(currentAlarm)
                    }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (failure == null) {
                    failure = exception
                } else if (failure !== exception) {
                    failure.addSuppressed(exception)
                }
            }
        }
        failure?.let { throw it }
    }

    private fun scheduleAlarm(alarmInfo: AlarmInfo, callback: ScheduleResultCallback?) {
        Logger.info(LogMessage.onScheduleAlarm(alarmInfo))
        if (!compatService.canScheduleExactAlarmsCompat()) {
            callback?.onResult(ScheduleResult.Failure.CannotScheduleExactAlarm)
            return
        }
        synchronized(alarmRegistrationLock) {
            val id = idProvider.generateId(alarmInfo.alarmId)
            val priorRemoval = pendingRemovals[id]
            val calibratedAlarm = alarmInfo.copy(alarmId = id).apply {
                occurrenceId = UUID.randomUUID().toString()
            }
            applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    alarmOperationsMutex.withLock {
                        alarmStateDataSource.addAlarm(calibratedAlarm)
                        synchronized(alarmRegistrationLock) {
                            if (pendingRemovals[id] === priorRemoval) {
                                pendingRemovals.remove(id)
                            }
                        }
                        registerAlarm(calibratedAlarm)
                    }
                    withContext(Dispatchers.Main) {
                        callback?.onResult(ScheduleResult.Success(id))
                    }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Throwable) {
                    withContext(Dispatchers.Main) {
                        callback?.onResult(ScheduleResult.Failure.Error(exception))
                    }
                }
            }
        }
    }

    private suspend fun registerAlarm(alarmInfo: AlarmInfo) {
        withContext(Dispatchers.Main) {
            synchronized(alarmRegistrationLock) {
                val removal = pendingRemovals[alarmInfo.alarmId]
                if (removal == null || (removal.occurrenceId != null && removal.occurrenceId != alarmInfo.occurrenceId)) {
                    val alarmIntent = createPendingIntent(alarmInfo) ?: throw ExceptionFactory.nullPendingIntent()
                    AlarmManagerCompat.setAlarmClock(
                        alarmManager,
                        alarmInfo.triggerTime,
                        alarmIntent,
                        alarmIntent
                    )
                    Logger.info(LogMessage.onScheduleAlarmSuccessfully())
                }
            }
        }
    }

    private fun createPendingIntent(alarmInfo: AlarmInfo): PendingIntent? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(
            context,
            alarmInfo.alarmId,
            buildIntent(alarmInfo),
            flags
        )
    }

    private fun buildIntent(alarmInfo: AlarmInfo): Intent {
        return Intent(context, AlarmTriggerReceiver::class.java).apply {
            putExtra(Constant.ALARM_TYPE, alarmInfo.alarmType)
            putExtra(Constant.ALARM_ID, alarmInfo.alarmId)
            putExtra(Constant.ALARM_OCCURRENCE_ID, alarmInfo.occurrenceId)
            putExtra(Constant.ALARM_CUSTOM_DATA, alarmInfo.dataPayload?.dataMap.orEmpty().toBundle())
        }
    }

    fun getAlarmTaskFactory(): AlarmTaskFactory? {
        return alarmTaskFactory
    }
}