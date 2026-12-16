package com.leads365.apk.work

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.leads365.apk.core.AppResult
import com.leads365.apk.data.repository.PolicyRepository
import com.leads365.apk.data.repository.UploadQueueRepository
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.network.auth.TokenProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
open class WorkManagerScheduler(
    private val context: Context,
    private val workManager: WorkManager,
    private val uploadQueueRepository: UploadQueueRepository? = null,
    private val policyRepository: PolicyRepository? = null,
    private val tokenProvider: TokenProvider? = null,
    @Suppress("UNUSED_PARAMETER") dummy: Unit = Unit
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        workManager: WorkManager,
        uploadQueueRepository: UploadQueueRepository,
        policyRepository: PolicyRepository,
        tokenProvider: TokenProvider
    ) : this(
        context = context,
        workManager = workManager,
        uploadQueueRepository = uploadQueueRepository,
        policyRepository = policyRepository,
        tokenProvider = tokenProvider,
        dummy = Unit
    )

    constructor(
        context: Context,
        workManager: WorkManager,
        uploadQueueRepository: UploadQueueRepository? = null,
        policyRepository: PolicyRepository? = null
    ) : this(
        context = context,
        workManager = workManager,
        uploadQueueRepository = uploadQueueRepository,
        policyRepository = policyRepository,
        tokenProvider = null,
        dummy = Unit
    )

    open fun scheduleUploadTask(
        taskId: String,
        fileUri: String,
        callId: String? = null
    ) {
        scheduleUploadTask(taskId, fileUri, callId, ExistingWorkPolicy.KEEP)
    }

    open fun scheduleUploadTask(
        taskId: String,
        fileUri: String,
        callId: String?,
        policy: ExistingWorkPolicy
    ) {
        scheduleUploadTask(taskId, fileUri, callId, policy, 0L)
    }

    open fun scheduleUploadTask(
        taskId: String,
        fileUri: String,
        callId: String?,
        policy: ExistingWorkPolicy,
        initialDelaySeconds: Long = 0L
    ) {
        val prefs = context.getSharedPreferences(RecordingUploadWorker.PREFS_NAME, Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean(RecordingUploadWorker.PREF_UPLOAD_WIFI_ONLY, false)
        // Use NetworkType.CONNECTED so WorkManager is not blocked by metered Wi-Fi / hotspots.
        // Wi-Fi requirement is enforced directly in RecordingUploadWorker.doWork().
        val networkType = NetworkType.CONNECTED

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val resolvedCallId = if (!callId.isNullOrBlank()) callId else taskId

        val builder = OneTimeWorkRequestBuilder<RecordingUploadWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                30,
                TimeUnit.SECONDS
            )
            .setInputData(
                workDataOf(
                    RecordingUploadWorker.KEY_TASK_ID to taskId,
                    RecordingUploadWorker.KEY_CALL_ID to resolvedCallId,
                    RecordingUploadWorker.KEY_FILE_URI to fileUri
                )
            )
            .addTag("recording_upload")
            .addTag("task_$taskId")

        if (initialDelaySeconds > 0L) {
            builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
        } else {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }

        // Enqueue with configured policy (KEEP for normal scheduling, REPLACE when constraints/settings change)
        workManager.enqueueUniqueWork(
            "${RecordingUploadWorker.WORK_NAME_PREFIX}$resolvedCallId",
            policy,
            builder.build()
        )
    }

    open suspend fun resumePendingUploads(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP): Int {
        val repo = uploadQueueRepository
        if (repo == null) {
            Log.d(TAG, "UploadQueueRepository not provided in scheduler; skipping upload resumption")
            return 0
        }

        val policyRepo = policyRepository
        if (policyRepo != null && policyRepo.isRecordingSyncPaused()) {
            Log.i(TAG, "Recording sync is paused by agency policy; skipping upload resumption")
            return 0
        }

        // 0. Enforce strict tenant isolation before resuming any uploads
        val activeTenantId = tokenProvider?.getAgencyAccountId()?.trim()?.ifEmpty { null }
        if (tokenProvider != null && activeTenantId.isNullOrBlank()) {
            Log.i(TAG, "No authenticated tenant identity; skipping upload resumption.")
            return 0
        }

        if (activeTenantId != null) {
            try {
                repo.quarantineMismatchedTasks(
                    activeTenantId = activeTenantId,
                    reason = "Quarantined mismatched upload task (active tenant=$activeTenantId)"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error quarantining mismatched upload tasks: ${e.message}")
            }
        }

        // 0b. Clean expired terminal tasks older than 7 days to safely bound queue growth
        try {
            repo.cleanExpiredTerminalTasks()
        } catch (e: Exception) {
            Log.w(TAG, "Error cleaning expired terminal tasks: ${e.message}")
        }

        var resumedCount = 0

        // 1. Recover any tasks stuck in UPLOADING due to process termination / reboot
        val stuckTasks = (if (activeTenantId != null) {
            repo.getTasksByStatusForTenant(UploadTaskEntity.STATE_UPLOADING, activeTenantId)
        } else {
            repo.getTasksByStatus(UploadTaskEntity.STATE_UPLOADING)
        } as? AppResult.Success)?.data.orEmpty()
        for (task in stuckTasks) {
            Log.i(TAG, "Resetting interrupted upload task ${task.id} to RETRY_WAIT after process termination")
            repo.updateStatus(task.id, UploadTaskEntity.STATE_RETRY_WAIT, "Resumed after process death / reboot")
        }

        // 2. Resume all pending and retryable tasks belonging strictly to the active tenant
        val pending = (if (activeTenantId != null) {
            repo.getPendingTasksForTenant(activeTenantId)
        } else {
            repo.getPendingTasks()
        } as? AppResult.Success)?.data.orEmpty()
        val retryWait = (if (activeTenantId != null) {
            repo.getTasksByStatusForTenant(UploadTaskEntity.STATE_RETRY_WAIT, activeTenantId)
        } else {
            repo.getTasksByStatus(UploadTaskEntity.STATE_RETRY_WAIT)
        } as? AppResult.Success)?.data.orEmpty()
        val allToResume = (pending + retryWait).distinctBy { it.id }

        val nowEpochMs = System.currentTimeMillis()
        for (task in allToResume) {
            val remainingDelaySec = if (task.nextRetryAtEpochMs > nowEpochMs) {
                ((task.nextRetryAtEpochMs - nowEpochMs + 999L) / 1000L).coerceAtLeast(1L)
            } else {
                0L
            }
            scheduleUploadTask(
                taskId = task.id,
                fileUri = task.localFileUri,
                callId = task.callId,
                policy = policy,
                initialDelaySeconds = remainingDelaySec
            )
            resumedCount++
        }

        Log.i(TAG, "Resumed $resumedCount pending/retryable upload tasks safely into WorkManager (policy=$policy)")
        return resumedCount
    }

    open suspend fun rescheduleAllPendingUploads(): Int {
        return resumePendingUploads(policy = ExistingWorkPolicy.REPLACE)
    }

    fun getWorkInfosByTagFlow(tag: String): Flow<List<WorkInfo>> {
        return workManager.getWorkInfosByTagFlow(tag)
    }

    open fun cancelUploadTask(taskId: String) {
        workManager.cancelUniqueWork("${RecordingUploadWorker.WORK_NAME_PREFIX}$taskId")
    }

    open fun cancelAllRecordingUploads() {
        workManager.cancelAllWorkByTag("recording_upload")
    }

    open fun cancelAllWorkForIdentityChange() {
        workManager.cancelAllWork()
    }

    open fun schedulePeriodicLeadSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val periodicSyncRequest = androidx.work.PeriodicWorkRequestBuilder<LeadSyncWorker>(
            15, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(LeadSyncWorker.TAG)
            .build()

        // Phase 12: ExistingPeriodicWorkPolicy.KEEP prevents duplicate periodic jobs and retains schedule
        workManager.enqueueUniquePeriodicWork(
            LeadSyncWorker.PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodicSyncRequest
        )
    }

    open fun triggerOneTimeLeadSync(forceFullSync: Boolean = false) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val oneTimeRequest = OneTimeWorkRequestBuilder<LeadSyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(LeadSyncWorker.KEY_FORCE_FULL_SYNC to forceFullSync))
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(LeadSyncWorker.TAG)
            .build()

        // Phase 12: If forceFullSync, replace to run immediately; otherwise KEEP to avoid redundant bursts
        val policy = if (forceFullSync) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(
            LeadSyncWorker.ONE_TIME_WORK_NAME,
            policy,
            oneTimeRequest
        )
    }

    /**
     * Durable exponential-backoff retry queue for pending calls and auto-created leads
     * when the network is offline or the backend is waking up from cold start.
     */
    open fun scheduleSimCallPostIdleProcessing(idleTransitionMs: Long = System.currentTimeMillis()) {
        val request = OneTimeWorkRequestBuilder<SimCallPostIdleWorker>()
            .setInputData(
                workDataOf(
                    SimCallPostIdleWorker.KEY_IDLE_TRANSITION_MS to idleTransitionMs
                )
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(SimCallPostIdleWorker.TAG)
            .build()

        workManager.enqueueUniqueWork(
            SimCallPostIdleWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    open fun schedulePendingCallSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val retryRequest = OneTimeWorkRequestBuilder<LeadSyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(LeadSyncWorker.KEY_FORCE_FULL_SYNC to false))
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                15,
                TimeUnit.SECONDS
            )
            .addTag(LeadSyncWorker.TAG)
            .addTag("pending_call_sync")
            .build()

        workManager.enqueueUniqueWork(
            LeadSyncWorker.PENDING_CALL_SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            retryRequest
        )
    }

    open fun schedulePeriodicHeartbeat() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val periodicHeartbeatRequest = androidx.work.PeriodicWorkRequestBuilder<DeviceHeartbeatWorker>(
            24, TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(DeviceHeartbeatWorker.TAG)
            .build()

        workManager.enqueueUniquePeriodicWork(
            DeviceHeartbeatWorker.PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodicHeartbeatRequest
        )
    }

    open fun triggerOneTimeHeartbeat() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val oneTimeRequest = OneTimeWorkRequestBuilder<DeviceHeartbeatWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(DeviceHeartbeatWorker.TAG)
            .build()

        workManager.enqueueUniqueWork(
            DeviceHeartbeatWorker.ONE_TIME_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            oneTimeRequest
        )
    }

    open fun schedulePeriodicContactsSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val periodicSyncRequest = androidx.work.PeriodicWorkRequestBuilder<ContactsSyncWorker>(
            6, TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(ContactsSyncWorker.TAG)
            .build()

        workManager.enqueueUniquePeriodicWork(
            ContactsSyncWorker.PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodicSyncRequest
        )
    }

    open fun triggerOneTimeContactsSync(force: Boolean = false) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val oneTimeRequest = OneTimeWorkRequestBuilder<ContactsSyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(ContactsSyncWorker.KEY_FORCE to force))
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .addTag(ContactsSyncWorker.TAG)
            .build()

        val policy = if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(
            ContactsSyncWorker.ONE_TIME_WORK_NAME,
            policy,
            oneTimeRequest
        )
    }

    companion object {
        private const val TAG = "WorkManagerScheduler"
    }
}
