package com.leads365.apk.data.repository

import com.leads365.apk.core.AppError
import com.leads365.apk.core.AppResult
import com.leads365.apk.database.dao.UploadTaskDao
import com.leads365.apk.database.entity.UploadTaskEntity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UploadQueueRepositoryImpl @Inject constructor(
    private val uploadTaskDao: UploadTaskDao,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : UploadQueueRepository {

    override fun getAllTasksFlow(): Flow<List<UploadTaskEntity>> = uploadTaskDao.getAllTasksFlow()

    override suspend fun enqueueTask(task: UploadTaskEntity): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            val callId = task.callId?.trim()?.ifEmpty { null }
            if (callId != null) {
                val existing = uploadTaskDao.getByCallId(callId)
                if (existing != null && existing.id != task.id) {
                    val activeOrCompletedStatuses = setOf(
                        UploadTaskEntity.STATUS_PENDING,
                        UploadTaskEntity.STATE_FILE_FOUND,
                        UploadTaskEntity.STATE_UPLOADING,
                        UploadTaskEntity.STATE_RETRY_WAIT,
                        UploadTaskEntity.STATE_UPLOADED,
                        UploadTaskEntity.STATUS_COMPLETED,
                        UploadTaskEntity.STATE_SKIPPED_DNR,
                        UploadTaskEntity.STATE_SKIPPED_NOT_LEAD
                    )
                    if (existing.status in activeOrCompletedStatuses) {
                        return@withContext AppResult.Success(Unit)
                    }
                }
            }
            uploadTaskDao.insert(task)
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to enqueue upload task: ${e.message}", e))
        }
    }

    override suspend fun getPendingTasks(): AppResult<List<UploadTaskEntity>> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getPendingTasks())
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to get pending upload tasks: ${e.message}", e))
        }
    }

    override suspend fun getTasksByStatus(status: String): AppResult<List<UploadTaskEntity>> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getTasksByStatus(status))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to get tasks with status $status: ${e.message}", e))
        }
    }

    override suspend fun getTaskById(id: String): AppResult<UploadTaskEntity?> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getById(id))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to get upload task $id: ${e.message}", e))
        }
    }

    override suspend fun getTaskByCallId(callId: String): AppResult<UploadTaskEntity?> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getByCallId(callId))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to get upload task by callId $callId: ${e.message}", e))
        }
    }

    override suspend fun getTaskByLocalFileUri(uri: String): AppResult<UploadTaskEntity?> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getByLocalFileUri(uri))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to get upload task by localFileUri $uri: ${e.message}", e))
        }
    }

    override suspend fun updateStatus(id: String, status: String, error: String?): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.updateStatus(id, status, System.currentTimeMillis(), error)
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to update task $id status: ${e.message}", e))
        }
    }

    override suspend fun incrementRetry(id: String, error: String): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.incrementRetry(id, error, System.currentTimeMillis())
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to increment retry for task $id: ${e.message}", e))
        }
    }

    override suspend fun scheduleRateLimitCooldown(
        id: String,
        nextRetryAtEpochMs: Long,
        error: String?
    ): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.scheduleRateLimitCooldown(id, nextRetryAtEpochMs, error, System.currentTimeMillis())
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to schedule rate-limit cooldown for task $id: ${e.message}", e))
        }
    }

    override suspend fun resetRetryState(id: String, status: String): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.resetRetryState(id, status, System.currentTimeMillis())
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to reset retry state for task $id: ${e.message}", e))
        }
    }

    override suspend fun updateWorkspaceForCall(targetId: String, workspaceId: String?): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.updateWorkspaceForCall(targetId, workspaceId, System.currentTimeMillis())
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to update workspace for task $targetId: ${e.message}", e))
        }
    }

    override suspend fun updateCallId(oldCallId: String, newCallId: String): AppResult<Int> = withContext(ioDispatcher) {
        try {
            val updated = uploadTaskDao.updateCallId(oldCallId, newCallId, System.currentTimeMillis())
            AppResult.Success(updated)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to remap upload task callId $oldCallId -> $newCallId: ${e.message}", e))
        }
    }

    override suspend fun deleteTaskById(id: String): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.deleteById(id)
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to delete task $id: ${e.message}", e))
        }
    }

    override suspend fun clearCompleted(): AppResult<Unit> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.clearCompleted()
            AppResult.Success(Unit)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to clear completed upload tasks: ${e.message}", e))
        }
    }

    override suspend fun cleanExpiredTerminalTasks(retentionPeriodMs: Long): AppResult<Int> = withContext(ioDispatcher) {
        try {
            val cutoff = System.currentTimeMillis() - retentionPeriodMs
            val deletedCount = uploadTaskDao.deleteExpiredTerminalTasks(cutoff)
            AppResult.Success(deletedCount)
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to clean expired terminal upload tasks: ${e.message}", e))
        }
    }

    override suspend fun getClaimedFileUris(excludeCallId: String): Set<String> = withContext(ioDispatcher) {
        try {
            uploadTaskDao.getClaimedFileUris(excludeCallId).filter { it.isNotBlank() }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    override suspend fun quarantineMismatchedTasks(activeTenantId: String, reason: String): AppResult<Int> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.quarantineMismatchedTasks(activeTenantId, reason))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to quarantine mismatched tasks: ${e.message}", e))
        }
    }

    override suspend fun quarantineAllNonTerminalTasks(reason: String): AppResult<Int> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.quarantineAllNonTerminalTasks(reason))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to quarantine non-terminal tasks: ${e.message}", e))
        }
    }

    override suspend fun restoreQuarantinedTasksForTenant(tenantId: String): AppResult<Int> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.restoreQuarantinedTasksForTenant(tenantId))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to restore quarantined tasks: ${e.message}", e))
        }
    }

    override suspend fun getPendingTasksForTenant(tenantId: String): AppResult<List<UploadTaskEntity>> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getPendingTasksForTenant(tenantId))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to fetch tenant pending tasks: ${e.message}", e))
        }
    }

    override suspend fun getTasksByStatusForTenant(status: String, tenantId: String): AppResult<List<UploadTaskEntity>> = withContext(ioDispatcher) {
        try {
            AppResult.Success(uploadTaskDao.getTasksByStatusForTenant(status, tenantId))
        } catch (e: Exception) {
            AppResult.Failure(AppError.StorageError("Failed to fetch tenant tasks by status: ${e.message}", e))
        }
    }
}
