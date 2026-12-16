package com.leads365.apk.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.leads365.apk.calls.CallLogReader
import com.leads365.apk.calls.CallProcessingManager
import com.leads365.apk.calls.CallProcessingResult
import com.leads365.apk.calls.CallStateReceiver
import com.leads365.apk.core.AppResult
import com.leads365.apk.core.CallEvent
import com.leads365.apk.data.repository.CallRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Expedited WorkManager worker replacing long-running CallStateReceiver.goAsync() polling.
 *
 * Performs the post-IDLE CallLog poll (1500ms x up to 3 attempts), serialized call processing,
 * single backend call reporting, and recording upload resumption completely off the BroadcastReceiver
 * 10-second ANR window.
 */
class SimCallPostIdleWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SimCallPostIdleEntryPoint {
        fun callProcessingManager(): CallProcessingManager
        fun callRepository(): CallRepository
        fun workManagerScheduler(): WorkManagerScheduler
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val idleTransitionMs = inputData.getLong(KEY_IDLE_TRANSITION_MS, System.currentTimeMillis())
        Log.i(TAG, "SimCallPostIdleWorker started (idleTransitionMs=$idleTransitionMs)")

        try {
            val reader = CallLogReader(applicationContext)
            var detectedCalls = emptyList<CallEvent>()

            // Wait 1500ms initially, then up to 2 retries at 1500ms intervals until Android finishes
            // writing the newly ended SIM call into CallLog.Calls (never break early on older stale calls).
            val delays = listOf(1500L, 1500L, 1500L)
            for (d in delays) {
                delay(d)
                detectedCalls = reader.findRecentCalls(lookbackMs = 300_000L)
                val hasFreshCallForThisIdle = detectedCalls.any { call ->
                    call.endTimeEpochMs >= (idleTransitionMs - FRESH_CALL_END_WINDOW_MS)
                }
                if (hasFreshCallForThisIdle) break
            }

            // Fallback to findMostRecentCall if findRecentCalls returned empty
            if (detectedCalls.isEmpty()) {
                val singleCall = reader.findMostRecentCall(maxEndRecencyMs = 900_000L)
                if (singleCall != null) {
                    detectedCalls = listOf(singleCall)
                }
            }

            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext,
                SimCallPostIdleEntryPoint::class.java
            )
            val workManagerScheduler = entryPoint.workManagerScheduler()
            var needsDeferredCallSync = false

            if (detectedCalls.isNotEmpty()) {
                Log.i(TAG, "Call(s) detected from CallLog: ${detectedCalls.size} call(s) within lookback window")

                val callProcessingManager = entryPoint.callProcessingManager()
                val callRepo = entryPoint.callRepository()

                for (call in detectedCalls) {
                    // 1. Notify all registered in-process listeners (e.g. UI/Wizard)
                    CallStateReceiver.notifyCallDetected(call)

                    // 2. Serialized pipeline processing (Room DB, Lead check, Recording Discovery, Upload queue)
                    try {
                        Log.d(
                            TAG,
                            "Dispatching call ${call.id} (direction=${call.direction}, duration=${call.durationSeconds}s) to CallProcessingManager"
                        )
                        val processResult = callProcessingManager.processCallEvent(call)

                        val recordedCall = when (processResult) {
                            is CallProcessingResult.Recorded -> processResult.call
                            is CallProcessingResult.UnlinkedIncomingRecorded -> processResult.call
                            else -> null
                        }

                        // CallProcessingManager already performed the single immediate reportCallToBackend call;
                        // only schedule deferred exponential-backoff retry if it did not reach SYNCED.
                        if (recordedCall != null && recordedCall.syncStatus != "SYNCED") {
                            needsDeferredCallSync = true
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to dispatch call ${call.id} to CallProcessingManager: ${e.message}", e)
                    }
                }
            } else {
                Log.w(TAG, "No completed or missed call found in CallLog within recency window")
            }

            // If backend report failed (e.g., Render cold start / offline), schedule durable exponential-backoff retry
            if (needsDeferredCallSync) {
                try {
                    workManagerScheduler.schedulePendingCallSync()
                    Log.i(TAG, "Scheduled durable exponential-backoff pending call sync retry")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed scheduling pending call retry: ${e.message}")
                }
            }

            // Always flush and resume pending uploads on IDLE transition
            try {
                workManagerScheduler.resumePendingUploads()
                Log.i(TAG, "Triggered resumePendingUploads in SimCallPostIdleWorker")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to resume pending uploads in SimCallPostIdleWorker: ${e.message}")
            }

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Error in SimCallPostIdleWorker: ${e.message}", e)
            Result.success()
        }
    }

    companion object {
        const val TAG = "SimCallPostIdleWorker"
        const val UNIQUE_WORK_NAME = "sim_call_post_idle_processing"
        const val KEY_IDLE_TRANSITION_MS = "idle_transition_ms"
        private const val FRESH_CALL_END_WINDOW_MS = 20_000L
    }
}
