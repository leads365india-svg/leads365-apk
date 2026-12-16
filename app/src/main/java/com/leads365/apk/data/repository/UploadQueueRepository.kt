package com.leads365.apk.data.repository

import com.leads365.apk.core.AppResult
import com.leads365.apk.database.entity.UploadTaskEntity
import kotlinx.coroutines.flow.Flow

interface UploadQueueRepository {
    fun getAllTasksFlow(): Flow<List<UploadTaskEntity>>
    suspend fun enqueueTask(task: UploadTaskEntity): AppResult<Unit>
    suspend fun getPendingTasks(): AppResult<List<UploadTaskEntity>>
    suspend fun getTasksByStatus(status: String): AppResult<List<UploadTaskEntity>>
    suspend fun getTaskById(id: String): AppResult<UploadTaskEntity?>
    suspend fun getTaskByCallId(callId: String): AppResult<UploadTaskEntity?>
    suspend fun getTaskByLocalFileUri(uri: String): AppResult<UploadTaskEntity?> = AppResult.Success(null)
    suspend fun updateStatus(id: String, status: String, error: String? = null): AppResult<Unit>
    suspend fun incrementRetry(id: String, error: String): AppResult<Unit>
    suspend fun scheduleRateLimitCooldown(id: String, nextRetryAtEpochMs: Long, error: String?): AppResult<Unit> = AppResult.Success(Unit)
    suspend fun resetRetryState(id: String, status: String = UploadTaskEntity.STATUS_PENDING): AppResult<Unit> = updateStatus(id, status, null)
    suspend fun updateWorkspaceForCall(targetId: String, workspaceId: String?): AppResult<Unit> = AppResult.Success(Unit)
    suspend fun updateCallId(oldCallId: String, newCallId: String): AppResult<Int> = AppResult.Success(0)
    suspend fun deleteTaskById(id: String): AppResult<Unit>
    suspend fun clearCompleted(): AppResult<Unit>
    suspend fun cleanExpiredTerminalTasks(retentionPeriodMs: Long = 7 * 24 * 60 * 60 * 1000L): AppResult<Int> = AppResult.Success(0)
    suspend fun getClaimedFileUris(excludeCallId: String): Set<String> = emptySet()
    suspend fun quarantineMismatchedTasks(activeTenantId: String, reason: String): AppResult<Int> = AppResult.Success(0)
    suspend fun quarantineAllNonTerminalTasks(reason: String): AppResult<Int> = AppResult.Success(0)
    suspend fun restoreQuarantinedTasksForTenant(tenantId: String): AppResult<Int> = AppResult.Success(0)
    suspend fun getPendingTasksForTenant(tenantId: String): AppResult<List<UploadTaskEntity>> {
        val all = (getPendingTasks() as? AppResult.Success)?.data.orEmpty()
        return AppResult.Success(all.filter { it.tenantId == tenantId })
    }
    suspend fun getTasksByStatusForTenant(status: String, tenantId: String): AppResult<List<UploadTaskEntity>> {
        val all = (getTasksByStatus(status) as? AppResult.Success)?.data.orEmpty()
        return AppResult.Success(all.filter { it.tenantId == tenantId })
    }
}
