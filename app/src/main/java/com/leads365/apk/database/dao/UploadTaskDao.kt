package com.leads365.apk.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.leads365.apk.database.entity.UploadTaskEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface UploadTaskDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: UploadTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<UploadTaskEntity>)

    @Update
    suspend fun update(task: UploadTaskEntity)

    @Query("SELECT * FROM upload_tasks WHERE id = :id")
    suspend fun getById(id: String): UploadTaskEntity?

    @Query("SELECT * FROM upload_tasks WHERE callId = :callId LIMIT 1")
    suspend fun getByCallId(callId: String): UploadTaskEntity?

    @Query("SELECT * FROM upload_tasks WHERE localFileUri = :uri LIMIT 1")
    suspend fun getByLocalFileUri(uri: String): UploadTaskEntity?

    @Query("SELECT DISTINCT localFileUri FROM upload_tasks WHERE localFileUri != '' AND (callId IS NULL OR callId != :excludeCallId)")
    suspend fun getClaimedFileUris(excludeCallId: String): List<String>

    @Query("UPDATE upload_tasks SET leadId = :leadId, updatedAtEpochMs = :timestamp WHERE callId = :callId")
    suspend fun updateLeadIdForCall(callId: String, leadId: String, timestamp: Long = System.currentTimeMillis()): Int

    @Query("UPDATE upload_tasks SET workspaceId = :workspaceId, updatedAtEpochMs = :timestamp WHERE id = :targetId OR callId = :targetId")
    suspend fun updateWorkspaceForCall(targetId: String, workspaceId: String?, timestamp: Long = System.currentTimeMillis()): Int

    @Query("UPDATE upload_tasks SET callId = :newCallId, updatedAtEpochMs = :timestamp WHERE callId = :oldCallId")
    suspend fun updateCallId(oldCallId: String, newCallId: String, timestamp: Long = System.currentTimeMillis()): Int

    @Query("SELECT * FROM upload_tasks WHERE status = :status ORDER BY createdAtEpochMs ASC")
    suspend fun getTasksByStatus(status: String): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE status = :status AND tenantId = :tenantId ORDER BY createdAtEpochMs ASC")
    suspend fun getTasksByStatusForTenant(status: String, tenantId: String): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE status IN ('PENDING', 'FILE_FOUND') ORDER BY createdAtEpochMs ASC")
    suspend fun getPendingTasks(): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE status IN ('PENDING', 'FILE_FOUND') AND tenantId = :tenantId ORDER BY createdAtEpochMs ASC")
    suspend fun getPendingTasksForTenant(tenantId: String): List<UploadTaskEntity>

    @Query("SELECT * FROM upload_tasks WHERE tenantId = :tenantId ORDER BY updatedAtEpochMs DESC")
    fun getTasksForTenantFlow(tenantId: String): Flow<List<UploadTaskEntity>>

    @Query("SELECT * FROM upload_tasks ORDER BY updatedAtEpochMs DESC")
    fun getAllTasksFlow(): Flow<List<UploadTaskEntity>>

    @Query("UPDATE upload_tasks SET status = :status, updatedAtEpochMs = :timestamp, lastError = :error WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, timestamp: Long = System.currentTimeMillis(), error: String? = null)

    @Query("""
        UPDATE upload_tasks
        SET status = 'QUARANTINED_TENANT_MISMATCH', lastError = :reason, updatedAtEpochMs = :timestamp
        WHERE (tenantId IS NULL OR tenantId = '' OR tenantId != :activeTenantId)
        AND status NOT IN ('UPLOADED', 'COMPLETED', 'FAILED_PERMANENT', 'SKIPPED_DNR', 'SKIPPED_NOT_LEAD', 'REJECTED_BY_SERVER', 'CANCELLED', 'QUARANTINED_TENANT_MISMATCH')
    """)
    suspend fun quarantineMismatchedTasks(
        activeTenantId: String,
        reason: String,
        timestamp: Long = System.currentTimeMillis()
    ): Int

    @Query("""
        UPDATE upload_tasks
        SET status = 'QUARANTINED_TENANT_MISMATCH', lastError = :reason, updatedAtEpochMs = :timestamp
        WHERE status NOT IN ('UPLOADED', 'COMPLETED', 'FAILED_PERMANENT', 'SKIPPED_DNR', 'SKIPPED_NOT_LEAD', 'REJECTED_BY_SERVER', 'CANCELLED', 'QUARANTINED_TENANT_MISMATCH')
    """)
    suspend fun quarantineAllNonTerminalTasks(
        reason: String,
        timestamp: Long = System.currentTimeMillis()
    ): Int

    @Query("""
        UPDATE upload_tasks
        SET tenantId = :tenantId, updatedAtEpochMs = :timestamp
        WHERE (tenantId IS NULL OR tenantId = '')
        AND callId IN (
            SELECT id FROM calls WHERE tenantId = :tenantId
            UNION
            SELECT clientCallId FROM calls WHERE tenantId = :tenantId
        )
    """)
    suspend fun recoverUnambiguousLegacyTasksForTenant(
        tenantId: String,
        timestamp: Long = System.currentTimeMillis()
    ): Int

    @Query("""
        UPDATE upload_tasks
        SET status = 'PENDING', lastError = NULL, updatedAtEpochMs = :timestamp
        WHERE status = 'QUARANTINED_TENANT_MISMATCH' AND tenantId = :tenantId
    """)
    suspend fun restoreQuarantinedTasksForTenant(
        tenantId: String,
        timestamp: Long = System.currentTimeMillis()
    ): Int

    @Query("UPDATE upload_tasks SET retryCount = retryCount + 1, lastError = :error, updatedAtEpochMs = :timestamp WHERE id = :id")
    suspend fun incrementRetry(id: String, error: String, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE upload_tasks SET status = 'RETRY_WAIT', nextRetryAtEpochMs = :nextRetryAtEpochMs, lastError = :error, updatedAtEpochMs = :timestamp WHERE id = :id")
    suspend fun scheduleRateLimitCooldown(
        id: String,
        nextRetryAtEpochMs: Long,
        error: String?,
        timestamp: Long = System.currentTimeMillis()
    )

    @Query("UPDATE upload_tasks SET status = :status, retryCount = 0, nextRetryAtEpochMs = 0, lastError = NULL, updatedAtEpochMs = :timestamp WHERE id = :id")
    suspend fun resetRetryState(
        id: String,
        status: String = UploadTaskEntity.STATUS_PENDING,
        timestamp: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM upload_tasks WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM upload_tasks WHERE status IN ('COMPLETED', 'UPLOADED')")
    suspend fun clearCompleted()

    @Query("DELETE FROM upload_tasks WHERE status IN ('COMPLETED', 'UPLOADED', 'FAILED_PERMANENT', 'SKIPPED_DNR', 'SKIPPED_NOT_LEAD', 'REJECTED_BY_SERVER', 'CANCELLED') AND updatedAtEpochMs < :cutoffTimestampEpochMs")
    suspend fun deleteExpiredTerminalTasks(cutoffTimestampEpochMs: Long): Int

    @Query("SELECT COUNT(*) FROM upload_tasks WHERE status = :status")
    suspend fun countByStatus(status: String): Int

    @Query("DELETE FROM upload_tasks")
    suspend fun clearAll()
}
