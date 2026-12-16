package com.leads365.apk.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.leads365.apk.R
import com.leads365.apk.core.AppResult
import com.leads365.apk.data.repository.AuthRepository
import com.leads365.apk.data.repository.CallRepository
import com.leads365.apk.data.repository.PolicyRepository
import com.leads365.apk.data.repository.UploadQueueRepository
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.recordings.RecordingUploadManager
import com.leads365.apk.recordings.UploadExecutionResult
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class RecordingUploadWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface RecordingUploadWorkerEntryPoint {
        fun uploadQueueRepository(): UploadQueueRepository
        fun callRepository(): CallRepository
        fun recordingUploadManager(): RecordingUploadManager
        fun policyRepository(): PolicyRepository
        fun authRepository(): AuthRepository
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val taskId = inputData.getString(KEY_TASK_ID)
        val callId = inputData.getString(KEY_CALL_ID)

        Log.i(TAG, "Executing RecordingUploadWorker for taskId=$taskId, callId=$callId, attempt=$runAttemptCount")

        val entryPoint = try {
            EntryPointAccessors.fromApplication(
                applicationContext,
                RecordingUploadWorkerEntryPoint::class.java
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve worker dependencies via EntryPoint", e)
            return@withContext Result.failure()
        }

        val authRepository = entryPoint.authRepository()
        if (!authRepository.isLoggedIn()) {
            Log.w(TAG, "Device session is revoked or unauthenticated. Halting upload task $taskId.")
            return@withContext Result.failure()
        }

        val uploadQueueRepository = entryPoint.uploadQueueRepository()
        val callRepository = entryPoint.callRepository()
        val uploadManager = entryPoint.recordingUploadManager()

        // 1. Resolve Target Upload Task
        val task = when {
            !taskId.isNullOrBlank() -> (uploadQueueRepository.getTaskById(taskId) as? AppResult.Success)?.data
            !callId.isNullOrBlank() -> (uploadQueueRepository.getTaskByCallId(callId) as? AppResult.Success)?.data
            else -> null
        }

        if (task == null) {
            Log.w(TAG, "No upload task found for taskId=$taskId, callId=$callId")
            return@withContext Result.failure()
        }

        // 2. Enforce strict tenant isolation before touching policy, network, or call pre-upload sync
        val sessionTenantId = authRepository.getTenantId()?.trim()?.ifEmpty { null }
        val taskTenantId = task.tenantId?.trim()?.ifEmpty { null }
        val targetCallId = task.callId
        val localCall = if (!targetCallId.isNullOrBlank()) {
            (callRepository.getCallById(targetCallId) as? AppResult.Success)?.data
                ?: (callRepository.getByClientCallId(targetCallId) as? AppResult.Success)?.data
        } else null
        val callTenantId = localCall?.tenantId?.trim()?.ifEmpty { null }

        if (sessionTenantId.isNullOrBlank() ||
            taskTenantId.isNullOrBlank() ||
            taskTenantId != sessionTenantId ||
            (callTenantId != null && callTenantId != sessionTenantId)
        ) {
            val quarantineReason = "Tenant isolation quarantine: sessionTenant=$sessionTenantId, taskTenant=$taskTenantId, callTenant=$callTenantId"
            Log.w(TAG, "$quarantineReason. Preserving audio metadata for task ${task.id}.")
            uploadQueueRepository.updateStatus(
                task.id,
                UploadTaskEntity.STATE_TENANT_MISMATCH,
                quarantineReason
            )
            return@withContext Result.failure()
        }

        // 2b. Phase 9: Check if recording sync is paused by agency policy
        val policyRepository = entryPoint.policyRepository()
        if (policyRepository.isRecordingSyncPaused()) {
            Log.i(TAG, "Recording sync is paused by agency policy. Deferring task ${task.id}.")
            uploadQueueRepository.updateStatus(
                task.id,
                UploadTaskEntity.STATE_RETRY_WAIT,
                "Recording sync paused by agency policy"
            )
            return@withContext Result.retry()
        }

        // 3. Check terminal status and rate-limit cooldown gate BEFORE touching network or call reporting
        if (task.status == UploadTaskEntity.STATE_UPLOADED || task.status == UploadTaskEntity.STATUS_COMPLETED) {
            Log.i(TAG, "Task ${task.id} is already in UPLOADED status. Skipping duplicate upload.")
            return@withContext Result.success()
        }
        if (task.status in TERMINAL_NON_RETRYABLE_STATUSES) {
            Log.i(TAG, "Task ${task.id} is in terminal status ${task.status}. Skipping upload.")
            return@withContext Result.failure()
        }

        val nowEpochMs = System.currentTimeMillis()
        if (task.nextRetryAtEpochMs > nowEpochMs) {
            val remainingSec = ((task.nextRetryAtEpochMs - nowEpochMs + 999L) / 1000L).coerceAtLeast(1L)
            Log.i(
                TAG,
                "Rate-limit cooldown active for task ${task.id} (${remainingSec}s remaining). Deferring without incrementing attempts."
            )
            if (task.status != UploadTaskEntity.STATE_RETRY_WAIT) {
                uploadQueueRepository.scheduleRateLimitCooldown(
                    task.id,
                    task.nextRetryAtEpochMs,
                    task.lastError ?: "Rate limit cooldown active (${remainingSec}s remaining)"
                )
            }
            return@withContext Result.retry()
        }

        // 3b. Wi-Fi Only Preference Check
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean(PREF_UPLOAD_WIFI_ONLY, false)
        if (wifiOnly && !isWifiConnected(applicationContext)) {
            Log.i(TAG, "Upload preference is Wi-Fi only, but network is not Wi-Fi. Transitioning task ${task.id} to RETRY_WAIT.")
            uploadQueueRepository.updateStatus(
                task.id,
                UploadTaskEntity.STATE_RETRY_WAIT,
                "Waiting for Wi-Fi connection"
            )
            return@withContext Result.retry()
        }

        // 4. Ensure Call Record is Persisted to Backend (Required before file streaming)
        if (!targetCallId.isNullOrBlank()) {
            if (localCall != null && localCall.syncStatus != "SYNCED") {
                Log.i(TAG, "Call record $targetCallId has syncStatus=${localCall.syncStatus}. Synchronizing to backend before file upload.")
                var reportResult = callRepository.reportCallToBackend(targetCallId)
                if (reportResult is AppResult.Failure) {
                    val firstError = reportResult.error.message ?: ""
                    val isWsMismatchReport = isWorkspaceMismatchError(
                        (reportResult.error as? com.leads365.apk.core.AppError.NetworkError)?.httpCode,
                        firstError
                    )
                    if (isWsMismatchReport) {
                        Log.w(TAG, "Detected workspace mismatch on reportCallToBackend for $targetCallId; refreshing policy & repairing Room workspaceId.")
                        refreshAndRepairWorkspaceContext(
                            authRepository = authRepository,
                            policyRepository = policyRepository,
                            callRepository = callRepository,
                            uploadQueueRepository = uploadQueueRepository,
                            taskId = task.id,
                            callId = targetCallId
                        )
                        reportResult = callRepository.reportCallToBackend(targetCallId)
                    }
                }
                if (reportResult is AppResult.Failure) {
                    val errorMsg = reportResult.error.message ?: "Failed to report call to backend before recording upload"
                    Log.w(TAG, "Call pre-upload report failed for $targetCallId: $errorMsg")
                    if (reportResult.error is com.leads365.apk.core.AppError.RateLimitError) {
                        return@withContext handleTransientUploadFailure(
                            uploadQueueRepository = uploadQueueRepository,
                            task = task,
                            reason = errorMsg,
                            retryAfterSeconds = reportResult.error.retryAfterSeconds
                                ?: RecordingUploadManager.DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS
                        )
                    }
                    val isWsMismatchFinal = isWorkspaceMismatchError(
                        (reportResult.error as? com.leads365.apk.core.AppError.NetworkError)?.httpCode,
                        errorMsg
                    )
                    val isTransient = isWsMismatchFinal ||
                            reportResult.error is com.leads365.apk.core.AppError.NetworkError ||
                            reportResult.error is com.leads365.apk.core.AppError.AuthError ||
                            (reportResult.error is com.leads365.apk.core.AppError.NetworkError && (reportResult.error.httpCode ?: 0) >= 500) ||
                            reportResult.error.cause is java.io.IOException ||
                            errorMsg.contains("500", ignoreCase = true) ||
                            errorMsg.contains("502", ignoreCase = true) ||
                            errorMsg.contains("503", ignoreCase = true) ||
                            errorMsg.contains("504", ignoreCase = true) ||
                            errorMsg.contains("timeout", ignoreCase = true) ||
                            errorMsg.contains("connect", ignoreCase = true) ||
                            errorMsg.contains("reset", ignoreCase = true)

                    if (isTransient) {
                        uploadQueueRepository.updateStatus(task.id, UploadTaskEntity.STATE_RETRY_WAIT, errorMsg)
                        return@withContext Result.retry()
                    } else {
                        uploadQueueRepository.updateStatus(task.id, UploadTaskEntity.STATE_REJECTED_BY_SERVER, errorMsg)
                        showNotification(applicationContext, task.fileName, "Upload rejected: $errorMsg")
                        return@withContext Result.failure()
                    }
                }
            }
        }

        // 5. Promote long upload to DATA_SYNC foreground service to bypass WorkManager's 10-minute cap
        try {
            setForeground(getForegroundInfo())
        } catch (e: Throwable) {
            Log.w(TAG, "Proceeding without foreground promotion for upload task ${task.id}: ${e.message}")
        }

        // Update status to UPLOADING and resolve latest task metadata & canonical clientCallId (handles DEFERRED_IDENTITY upgrades)
        val reloadedTask = (uploadQueueRepository.getTaskById(task.id) as? AppResult.Success)?.data ?: task
        val latestCallLookupId = reloadedTask.callId ?: targetCallId
        val latestLocalCall = if (!latestCallLookupId.isNullOrBlank()) {
            (callRepository.getCallById(latestCallLookupId) as? AppResult.Success)?.data
                ?: (callRepository.getByClientCallId(latestCallLookupId) as? AppResult.Success)?.data
        } else localCall
        val canonicalCallId = latestLocalCall?.clientCallId?.takeIf { it.isNotBlank() } ?: reloadedTask.callId
        val currentTask = if (!canonicalCallId.isNullOrBlank() && canonicalCallId != reloadedTask.callId) {
            reloadedTask.callId?.let { oldId ->
                uploadQueueRepository.updateCallId(oldId, canonicalCallId)
            }
            reloadedTask.copy(callId = canonicalCallId)
        } else {
            reloadedTask
        }

        uploadQueueRepository.updateStatus(task.id, UploadTaskEntity.STATE_UPLOADING)
        showNotification(applicationContext, task.fileName, "Uploading call recording...")

        // 6. Execute Streaming Upload (with inline recovery once if server reports 404 WORKSPACE_NOT_FOUND)
        var result = uploadManager.uploadRecording(currentTask)
        var effectiveTask = currentTask
        if (result is UploadExecutionResult.RetryableFailure &&
            (result.isWorkspaceMismatch || isWorkspaceMismatchError(result.statusCode, result.reason))
        ) {
            Log.w(TAG, "Workspace mismatch on upload for task ${task.id}. Refreshing activeWorkspaceId and repairing Room records before inline retry.")
            val repairedWs = refreshAndRepairWorkspaceContext(
                authRepository = authRepository,
                policyRepository = policyRepository,
                callRepository = callRepository,
                uploadQueueRepository = uploadQueueRepository,
                taskId = task.id,
                callId = targetCallId
            )
            effectiveTask = currentTask.copy(workspaceId = repairedWs)
            result = uploadManager.uploadRecording(effectiveTask)
        }

        return@withContext when (result) {
            is UploadExecutionResult.Success -> {
                Log.i(TAG, "Upload succeeded for task ${task.id}, call ${task.callId}. AlreadyUploaded=${result.isAlreadyUploaded}")
                uploadQueueRepository.updateStatus(task.id, UploadTaskEntity.STATE_UPLOADED)
                var remotePersisted = false
                task.callId?.let { cid ->
                    callRepository.updateRecordingMatch(
                        callId = cid,
                        hasRecording = true,
                        recordingUri = task.localFileUri,
                        recordingFileName = task.fileName,
                        recordingFileSizeBytes = task.fileSizeBytes
                    )
                    val remoteUrl = result.recordingUrl?.takeIf { it.isNotBlank() }
                        ?: "/api/calls/$cid/recording"
                    val urlRes = callRepository.updateRemoteRecordingUrl(cid, remoteUrl)
                    remotePersisted = urlRes is AppResult.Success
                }
                if (remotePersisted) {
                    deleteLocalVoipFileIfManaged(applicationContext, effectiveTask.localFileUri)
                }
                showNotification(applicationContext, task.fileName, "Upload complete", isComplete = true)
                Result.success()
            }
            is UploadExecutionResult.RetryableFailure -> {
                Log.w(TAG, "Upload retryable failure for task ${task.id}: ${result.reason} (attempt=$runAttemptCount)")
                val rateLimitRetryAfter = if (result.statusCode == 429) {
                    result.retryAfterSeconds ?: RecordingUploadManager.DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS
                } else {
                    null
                }
                handleTransientUploadFailure(
                    uploadQueueRepository = uploadQueueRepository,
                    task = effectiveTask,
                    reason = result.reason,
                    retryAfterSeconds = rateLimitRetryAfter
                )
            }
            is UploadExecutionResult.RejectedByServer -> {
                Log.e(TAG, "Upload rejected by server for task ${task.id}: HTTP ${result.statusCode} - ${result.reason}")
                val is5xx = result.statusCode in 500..599
                if (is5xx) {
                    Log.w(TAG, "Server error (${result.statusCode}) treated as transient retryable failure")
                    handleTransientUploadFailure(
                        uploadQueueRepository = uploadQueueRepository,
                        task = currentTask,
                        reason = result.reason,
                        retryAfterSeconds = null
                    )
                } else {
                    val targetState = if (result.reason.contains("DNR", ignoreCase = true)) {
                        UploadTaskEntity.STATE_SKIPPED_DNR
                    } else {
                        UploadTaskEntity.STATE_REJECTED_BY_SERVER
                    }
                    uploadQueueRepository.updateStatus(task.id, targetState, result.reason)
                    showNotification(applicationContext, task.fileName, "Upload rejected by server")
                    Result.failure()
                }
            }
            is UploadExecutionResult.PermanentFailure -> {
                Log.e(TAG, "Upload permanent failure for task ${task.id}: ${result.reason}")
                val isTransient = isTransientFailure(result.statusCode, result.reason)

                if (isTransient) {
                    Log.w(TAG, "Permanent failure with transient reason (${result.reason}) treated as retryable")
                    handleTransientUploadFailure(
                        uploadQueueRepository = uploadQueueRepository,
                        task = currentTask,
                        reason = result.reason,
                        retryAfterSeconds = null
                    )
                } else {
                    uploadQueueRepository.updateStatus(
                        task.id,
                        UploadTaskEntity.STATE_FAILED_PERMANENT,
                        result.reason
                    )
                    if (result.statusCode == 413) {
                        deleteLocalVoipFileIfManaged(applicationContext, currentTask.localFileUri)
                    }
                    showNotification(applicationContext, task.fileName, "Upload failed permanently")
                    Result.failure()
                }
            }
            is UploadExecutionResult.QuarantinedTenantMismatch -> {
                Log.w(TAG, "Task ${task.id} quarantined on tenant mismatch: ${result.reason}")
                uploadQueueRepository.updateStatus(
                    task.id,
                    UploadTaskEntity.STATE_TENANT_MISMATCH,
                    result.reason
                )
                Result.failure()
            }
        }
    }

    private suspend fun handleTransientUploadFailure(
        uploadQueueRepository: UploadQueueRepository,
        task: UploadTaskEntity,
        reason: String,
        retryAfterSeconds: Long?
    ): Result {
        if (retryAfterSeconds != null) {
            val cooldownSec = retryAfterSeconds.coerceIn(
                RecordingUploadManager.MIN_RATE_LIMIT_COOLDOWN_SECONDS,
                RecordingUploadManager.MAX_RATE_LIMIT_COOLDOWN_SECONDS
            )
            val nextRetryAt = System.currentTimeMillis() + cooldownSec * 1000L
            uploadQueueRepository.scheduleRateLimitCooldown(task.id, nextRetryAt, reason)
            showNotification(applicationContext, task.fileName, "Rate limit cooldown (${cooldownSec}s): upload paused")
            return Result.retry()
        }

        uploadQueueRepository.incrementRetry(task.id, reason)
        val nextAttemptCount = task.retryCount + 1
        return if (nextAttemptCount >= task.maxRetries) {
            uploadQueueRepository.updateStatus(
                task.id,
                UploadTaskEntity.STATE_FAILED_PERMANENT,
                "Max retry attempts reached (${task.maxRetries}): $reason"
            )
            showNotification(applicationContext, task.fileName, "Upload paused after max retries")
            Result.failure()
        } else {
            uploadQueueRepository.updateStatus(task.id, UploadTaskEntity.STATE_RETRY_WAIT, reason)
            showNotification(applicationContext, task.fileName, "Upload paused: $reason")
            Result.retry()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel(applicationContext)
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Recording Upload")
            .setContentText("Uploading call recording in background...")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun showNotification(context: Context, fileName: String, message: String, isComplete: Boolean = false) {
        try {
            ensureNotificationChannel(context)
            val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(if (isComplete) "Recording Uploaded" else "Recording Upload")
                .setContentText("$fileName: $message")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(!isComplete)
                .setAutoCancel(isComplete)
                .build()

            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Notification permission might be denied on Android 13+
        } catch (e: Exception) {
            // Non-fatal notification error
        }
    }

    private suspend fun refreshAndRepairWorkspaceContext(
        authRepository: AuthRepository,
        policyRepository: PolicyRepository,
        callRepository: CallRepository,
        uploadQueueRepository: UploadQueueRepository,
        taskId: String,
        callId: String?
    ): String? {
        return try {
            val policyRes = policyRepository.syncPolicy()
            val refreshedWs = if (policyRes is AppResult.Success &&
                (policyRes.data.workspaces != null || !policyRes.data.activeWorkspaceId.isNullOrBlank())
            ) {
                val resolved = policyRes.data.activeWorkspaceId?.trim()?.ifEmpty { null }
                    ?: policyRes.data.workspaces?.firstOrNull { it.isDefault }?.id
                    ?: policyRes.data.workspaces?.firstOrNull()?.id
                authRepository.updateWorkspaceContext(resolved, policyRes.data.workspaces)
                resolved
            } else {
                authRepository.getActiveWorkspaceId()?.trim()?.ifEmpty { null }
            }

            uploadQueueRepository.updateWorkspaceForCall(taskId, refreshedWs)
            if (!callId.isNullOrBlank()) {
                uploadQueueRepository.updateWorkspaceForCall(callId, refreshedWs)
                callRepository.updateWorkspaceForCall(callId, refreshedWs)
            }
            refreshedWs
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh/repair workspace context: ${e.message}")
            authRepository.getActiveWorkspaceId()?.trim()?.ifEmpty { null }
        }
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Call Recording Uploads"
            val description = "Progress and status updates for call recording uploads"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, name, importance).apply {
                this.description = description
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val TAG = "RecordingUploadWorker"
        const val KEY_TASK_ID = "key_task_id"
        const val KEY_CALL_ID = "key_call_id"
        const val KEY_FILE_URI = "key_file_uri"
        const val WORK_NAME_PREFIX = "upload_recording_work_"
        const val PREFS_NAME = "com.leads365.apk.preferences"
        const val PREF_UPLOAD_WIFI_ONLY = "pref_upload_wifi_only"
        const val NOTIFICATION_CHANNEL_ID = "channel_recording_uploads"
        const val NOTIFICATION_ID = 2001
        private const val BACKOFF_INITIAL_SECONDS = 30L
        private val TERMINAL_NON_RETRYABLE_STATUSES = setOf(
            UploadTaskEntity.STATE_FAILED_PERMANENT,
            UploadTaskEntity.STATE_REJECTED_BY_SERVER,
            UploadTaskEntity.STATE_SKIPPED_DNR,
            UploadTaskEntity.STATE_SKIPPED_NOT_LEAD,
            UploadTaskEntity.STATUS_CANCELLED,
            UploadTaskEntity.STATE_TENANT_MISMATCH
        )

        internal fun isWorkspaceMismatchError(statusCode: Int?, reason: String?): Boolean {
            val msg = reason ?: ""
            if (msg.contains("WORKSPACE_NOT_FOUND", ignoreCase = true) ||
                msg.contains("Workspace not found", ignoreCase = true) ||
                msg.contains("does not belong to this organization", ignoreCase = true) ||
                msg.contains("WORKSPACE_MISMATCH", ignoreCase = true)
            ) {
                return true
            }
            return statusCode == 404 && msg.contains("workspace", ignoreCase = true)
        }

        internal fun isTransientFailure(statusCode: Int?, reason: String): Boolean {
            if (statusCode == 413) return false
            if (statusCode != null && statusCode in 500..599) return true
            return reason.contains("timeout", ignoreCase = true) ||
                    reason.contains("connect", ignoreCase = true) ||
                    reason.contains("reset", ignoreCase = true) ||
                    reason.contains("500", ignoreCase = true) ||
                    reason.contains("502", ignoreCase = true) ||
                    reason.contains("503", ignoreCase = true) ||
                    reason.contains("504", ignoreCase = true)
        }

        internal fun deleteLocalVoipFileIfManaged(context: Context, localFileUri: String) {
            try {
                val parsedUri = android.net.Uri.parse(localFileUri)
                val rawPath = when {
                    parsedUri.scheme.equals("file", ignoreCase = true) ->
                        parsedUri.path?.takeIf { it.isNotBlank() }
                            ?: parsedUri.schemeSpecificPart?.removePrefix("//")
                    parsedUri.scheme.isNullOrBlank() && localFileUri.startsWith("/") -> localFileUri
                    else -> null
                }
                val candidatePath = rawPath?.replaceFirst(Regex("^/([A-Za-z]:)"), "$1")
                if (!candidatePath.isNullOrBlank()) {
                    val voipDir = java.io.File(context.filesDir, "voip_recordings").canonicalFile
                    val targetFile = java.io.File(candidatePath).canonicalFile
                    if (targetFile.path.startsWith(voipDir.path + java.io.File.separator) && targetFile.exists()) {
                        targetFile.delete()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Non-fatal cleanup error for VoIP recording: ${e.message}")
            }
        }

        fun isWifiConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        fun isWifiConnectedAndUnmetered(context: Context): Boolean {
            return isWifiConnected(context)
        }

        fun enqueueUniqueUpload(
            context: Context,
            taskId: String,
            callId: String?,
            wifiOnly: Boolean? = null,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
            initialDelaySeconds: Long = 0L
        ) {
            val resolvedCallId = if (!callId.isNullOrBlank()) callId else taskId
            // WorkManager uses CONNECTED so metered Wi-Fi / hotspots are never blocked by the OS scheduler.
            // Wi-Fi requirement is enforced directly in doWork().
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val builder = OneTimeWorkRequestBuilder<RecordingUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SECONDS, TimeUnit.SECONDS)
                .addTag("recording_upload")
                .addTag("task_$taskId")
                .setInputData(
                    workDataOf(
                        KEY_TASK_ID to taskId,
                        KEY_CALL_ID to resolvedCallId
                    )
                )

            // WorkManager forbids combining setExpedited with setInitialDelay.
            if (initialDelaySeconds > 0L) {
                builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            } else {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_PREFIX + resolvedCallId,
                policy,
                builder.build()
            )
        }
    }
}
