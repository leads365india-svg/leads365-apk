package com.leads365.apk.calls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.leads365.apk.core.CallEvent
import com.leads365.apk.data.repository.CallRepository
import com.leads365.apk.work.SimCallPostIdleWorker
import com.leads365.apk.work.WorkManagerScheduler
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.CopyOnWriteArrayList

class CallStateReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface CallStateReceiverEntryPoint {
        fun callProcessingManager(): CallProcessingManager
        fun callRepository(): CallRepository
        fun workManagerScheduler(): WorkManagerScheduler
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
        val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        Log.d(TAG, "CallStateReceiver received state: $stateStr")

        // Phase 10: Notify real-time call state transition for caller identification pop-up
        if (stateStr != null) {
            onCallStateChangedListener?.invoke(stateStr, incomingNumber)
        }

        if (stateStr == TelephonyManager.EXTRA_STATE_IDLE) {
            val idleTransitionMs = System.currentTimeMillis()
            // Offload all CallLog polling, recording discovery, and network sync to an expedited
            // WorkManager job immediately so onReceive completes in <100ms with zero broadcast ANR risk.
            val enqueued = try {
                val entryPoint = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    CallStateReceiverEntryPoint::class.java
                )
                entryPoint.workManagerScheduler().scheduleSimCallPostIdleProcessing(idleTransitionMs)
                true
            } catch (e: Exception) {
                Log.w(TAG, "EntryPoint WorkManagerScheduler unavailable; falling back to WorkManager directly: ${e.message}")
                false
            }

            if (!enqueued) {
                try {
                    val fallbackRequest = OneTimeWorkRequestBuilder<SimCallPostIdleWorker>()
                        .setInputData(workDataOf(SimCallPostIdleWorker.KEY_IDLE_TRANSITION_MS to idleTransitionMs))
                        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        .addTag(SimCallPostIdleWorker.TAG)
                        .build()
                    WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                        SimCallPostIdleWorker.UNIQUE_WORK_NAME,
                        ExistingWorkPolicy.REPLACE,
                        fallbackRequest
                    )
                } catch (wmErr: Exception) {
                    Log.e(TAG, "Failed to enqueue SimCallPostIdleWorker fallback: ${wmErr.message}", wmErr)
                }
            }
        }
    }

    companion object {
        private const val TAG = "CallStateReceiver"
        private val listeners = CopyOnWriteArrayList<(CallEvent) -> Unit>()

        @JvmStatic
        var onCallDetectedListener: ((CallEvent) -> Unit)?
            get() = listeners.firstOrNull()
            set(value) {
                listeners.clear()
                if (value != null) {
                    listeners.add(value)
                }
            }

        @JvmStatic
        fun addCallDetectedListener(listener: (CallEvent) -> Unit) {
            if (!listeners.contains(listener)) {
                listeners.add(listener)
            }
        }

        @JvmStatic
        fun removeCallDetectedListener(listener: (CallEvent) -> Unit) {
            listeners.remove(listener)
        }

        @JvmStatic
        fun notifyCallDetected(call: CallEvent) {
            for (listener in listeners) {
                try {
                    listener.invoke(call)
                } catch (e: Exception) {
                    Log.e(TAG, "Error notifying call listener: ${e.message}", e)
                }
            }
        }

        var onCallStateChangedListener: ((String, String?) -> Unit)? = null
    }
}
