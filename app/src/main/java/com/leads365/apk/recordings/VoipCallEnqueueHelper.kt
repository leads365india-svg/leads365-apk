package com.leads365.apk.recordings

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.leads365.apk.calls.AutoLeadCaptureConfig
import com.leads365.apk.core.PhoneNumberNormalizer
import com.leads365.apk.data.repository.CallRepository
import com.leads365.apk.data.repository.PolicyRepository
import com.leads365.apk.data.repository.UploadQueueRepository
import com.leads365.apk.database.dao.LeadDao
import com.leads365.apk.database.entity.CallEntity
import com.leads365.apk.database.entity.LeadEntity
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.network.auth.TokenProvider
import com.leads365.apk.work.WorkManagerScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 3 — WhatsApp VoIP recording enqueue helper.
 *
 * Validates the recorded audio file, resolves the caller to a lead, enforces
 * Do-Not-Record and policy-pause gates, persists a [CallEntity] + [UploadTaskEntity]
 * via the existing Room/WorkManager pipeline, and schedules the upload worker.
 *
 * This helper is [Singleton] so it can be injected into the foreground
 * [VoipRecordingService] via Hilt.
 */
@Singleton
class VoipCallEnqueueHelper @Inject constructor(
    @ApplicationContext private val context: Context,
    private val callRepository: CallRepository,
    private val uploadQueueRepository: UploadQueueRepository,
    private val leadDao: LeadDao,
    private val policyRepository: PolicyRepository,
    private val tokenProvider: TokenProvider,
    private val workManagerScheduler: WorkManagerScheduler,
    private val phoneNumberNormalizer: PhoneNumberNormalizer,
    private val autoLeadCaptureConfig: AutoLeadCaptureConfig? = null
) {

    constructor(
        context: Context,
        callRepository: CallRepository,
        uploadQueueRepository: UploadQueueRepository,
        leadDao: LeadDao,
        policyRepository: PolicyRepository,
        tokenProvider: TokenProvider,
        workManagerScheduler: WorkManagerScheduler,
        phoneNumberNormalizer: PhoneNumberNormalizer
    ) : this(
        context = context,
        callRepository = callRepository,
        uploadQueueRepository = uploadQueueRepository,
        leadDao = leadDao,
        policyRepository = policyRepository,
        tokenProvider = tokenProvider,
        workManagerScheduler = workManagerScheduler,
        phoneNumberNormalizer = phoneNumberNormalizer,
        autoLeadCaptureConfig = null
    )

    /**
     * Validates and enqueues a WhatsApp VoIP recording for upload.
     *
     * @param callerIdentifier Phone number or display name from the accessibility event.
     * @param sourceApp        Package name of the calling app (com.whatsapp or com.whatsapp.w4b).
     * @param file             The recorded audio file (must be inside filesDir/voip_recordings).
     * @param startTimeMs      Epoch-ms when the VoIP call started.
     * @param durationSec      Call duration in seconds (rounded up to at least 1).
     * @return true if the recording was successfully enqueued; false if it was rejected/deleted.
     */
    suspend fun enqueueVoipRecording(
        callerIdentifier: String,
        sourceApp: String,
        file: File,
        startTimeMs: Long,
        durationSec: Int,
        callType: Int = CallLog.Calls.OUTGOING_TYPE
    ): Boolean = withContext(Dispatchers.IO) {

        // ── 1. File sanity check ─────────────────────────────────────────────
        if (!file.exists() || file.length() <= MIN_FILE_BYTES) {
            runCatching { file.delete() }
            return@withContext false
        }

        // ── 2. Policy-pause gate ─────────────────────────────────────────────
        if (policyRepository.isRecordingSyncPaused()) {
            runCatching { file.delete() }
            return@withContext false
        }

        // ── 3. Caller & lead resolution ──────────────────────────────────────
        val tenantId  = tokenProvider.getAgencyAccountId()?.trim()?.ifEmpty { null }
        val installId = tokenProvider.getDeviceIdOrInstallId()?.trim()?.ifEmpty { null }

        val trimmedCaller = callerIdentifier.trim().ifBlank { "WhatsApp Contact" }
        var resolvedPhone: String? = null
        val tenantLeads = leadDao.getAllLeads().filter { lead ->
            tenantId == null || lead.tenantId == null || lead.tenantId == tenantId
        }
        var matchedLead: LeadEntity? = null

        if (phoneNumberNormalizer.isValid(trimmedCaller)) {
            resolvedPhone = phoneNumberNormalizer.normalizeToE164(trimmedCaller) ?: trimmedCaller
            matchedLead = leadDao.getByNormalizedNumber(resolvedPhone)
                ?.takeIf { tenantId == null || it.tenantId == null || it.tenantId == tenantId }
            if (matchedLead == null) {
                val last10 = phoneNumberNormalizer.extractLast10Digits(resolvedPhone)
                matchedLead = tenantLeads.firstOrNull { lead ->
                    phoneNumberNormalizer.extractLast10Digits(lead.normalizedNumber) == last10
                }
            }
        } else {
            // Name-based lookup first
            matchedLead = tenantLeads
                .firstOrNull { it.name.equals(trimmedCaller, ignoreCase = true) }
            if (matchedLead != null && resolvedPhone == null && matchedLead.normalizedNumber.isNotBlank()) {
                resolvedPhone = matchedLead.normalizedNumber
            }

            // Contacts fallback
            if (matchedLead == null &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                == PackageManager.PERMISSION_GRANTED
            ) {
                val cursor = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
                    arrayOf(trimmedCaller),
                    null
                )
                cursor?.use {
                    if (it.moveToFirst()) {
                        val rawNumber = it.getString(0)
                        val norm = phoneNumberNormalizer.normalizeToE164(rawNumber)
                        if (norm != null) {
                            resolvedPhone = norm
                            matchedLead = leadDao.getByNormalizedNumber(norm)
                                ?.takeIf { lead -> tenantId == null || lead.tenantId == null || lead.tenantId == tenantId }
                        }
                    }
                }
            }
        }

        // ── 4. Do-Not-Record gate ────────────────────────────────────────────
        if (matchedLead?.isDoNotRecord == true) {
            runCatching { file.delete() }
            return@withContext false
        }

        // ── 5. Probe actual audio duration & build canonical IDs ──────────────
        val actualAudioDurationSec = runCatching {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                val ms = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                (ms / 1000L).toInt()
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrNull()?.takeIf { it > 0 }
        val finalDurationSec = actualAudioDurationSec ?: durationSec.coerceAtLeast(1)

        val clientCallId = if (!tenantId.isNullOrBlank() && !installId.isNullOrBlank()) {
            "wa_voip_${tenantId}_${installId}_$startTimeMs"
        } else {
            "local_pending_call_wa_$startTimeMs"
        }

        val syncStatus  = if (clientCallId.startsWith("local_pending_call_")) "DEFERRED_IDENTITY" else "PENDING"
        val workspaceId = matchedLead?.workspaceId?.trim()?.ifEmpty { null }
            ?: tokenProvider.getActiveWorkspaceId()?.trim()?.ifEmpty { null }

        // ── 5b. WhatsApp Outgoing Call Auto-Lead Capture (answered >= minDuration + valid phone) ──
        var autoCreatedOutboundLead = false
        val isOutgoingCall = callType == CallLog.Calls.OUTGOING_TYPE
        val isAutoEnabled = autoLeadCaptureConfig?.isAutoLeadCreationEnabled(tenantId) == true
        val isOutgoingAutoEnabled = autoLeadCaptureConfig?.isOutgoingAutoLeadCreationEnabled(tenantId) == true
        val minDuration = autoLeadCaptureConfig?.getMinDurationSeconds(tenantId)
            ?: AutoLeadCaptureConfig.DEFAULT_MIN_DURATION_SECONDS

        val outboundPhone = resolvedPhone
        if (matchedLead == null &&
            isOutgoingCall &&
            isAutoEnabled &&
            isOutgoingAutoEnabled &&
            finalDurationSec >= minDuration &&
            !outboundPhone.isNullOrBlank()
        ) {
            val resolvedDigits = phoneNumberNormalizer.extractLast10Digits(outboundPhone)
                .ifEmpty { outboundPhone.replace(Regex("[^0-9]"), "") }
            if (resolvedDigits.length >= 7) {
                val phoneDnr = tenantLeads.any {
                    it.isDoNotRecord &&
                        (it.normalizedNumber == outboundPhone ||
                            phoneNumberNormalizer.extractLast10Digits(it.normalizedNumber) == resolvedDigits)
                }
                if (phoneDnr) {
                    runCatching { file.delete() }
                    return@withContext false
                }

                val provisionalLeadId = "lead_auto_${resolvedDigits}_$startTimeMs"
                val provisionalName = if (
                    !trimmedCaller.equals("WhatsApp Contact", ignoreCase = true) &&
                    !phoneNumberNormalizer.isValid(trimmedCaller)
                ) {
                    trimmedCaller
                } else {
                    "Outbound Contact - $outboundPhone"
                }
                val autoLead = LeadEntity(
                    id = provisionalLeadId,
                    name = provisionalName,
                    rawNumber = trimmedCaller,
                    normalizedNumber = outboundPhone,
                    status = "New",
                    isDoNotRecord = false,
                    notes = "Auto-captured from answered outgoing call (${finalDurationSec}s) [Outbound Call • WhatsApp]",
                    createdAtEpochMs = startTimeMs,
                    updatedAtEpochMs = System.currentTimeMillis(),
                    workspaceId = workspaceId,
                    tenantId = tenantId
                )
                leadDao.insert(autoLead)
                matchedLead = autoLead
                autoCreatedOutboundLead = true
            }
        }

        // ── 6. Build human-readable note ─────────────────────────────────────
        val appLabel    = if (sourceApp == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        val fileUriStr  = Uri.fromFile(file).toString()
        val callNotes = if (autoCreatedOutboundLead) {
            "$appLabel Call • $trimmedCaller • Auto-captured from answered outgoing call (${finalDurationSec}s) [Outbound Call]"
        } else {
            "$appLabel Call • $trimmedCaller"
        }

        val callEntity = CallEntity(
            id                    = clientCallId,
            clientCallId          = clientCallId,
            normalizedNumber      = resolvedPhone ?: trimmedCaller,
            rawNumber             = trimmedCaller,
            callType              = callType,
            startTimeEpochMs      = startTimeMs,
            durationSeconds       = finalDurationSec.toLong(),
            isLeadCall            = matchedLead != null,
            leadId                = matchedLead?.id,
            syncStatus            = syncStatus,
            hasRecording          = true,
            recordingUri          = fileUriStr,
            recordingFileName     = file.name,
            recordingFileSizeBytes= file.length(),
            recordingOrigin       = "whatsapp_voip",
            localFilePath         = file.absolutePath,
            workspaceId           = workspaceId,
            tenantId              = tenantId,
            notes                 = callNotes
        )
        callRepository.recordCall(callEntity)

        // ── 8. Persist UploadTaskEntity ──────────────────────────────────────
        val task = UploadTaskEntity(
            id            = UUID.randomUUID().toString(),
            callId        = clientCallId,
            leadId        = matchedLead?.id ?: "unlinked",
            localFileUri  = fileUriStr,
            fileName      = file.name,
            fileSizeBytes = file.length(),
            status        = UploadTaskEntity.STATE_FILE_FOUND,
            tenantId      = tenantId,
            workspaceId   = workspaceId
        )
        uploadQueueRepository.enqueueTask(task)

        // ── 9. Schedule upload worker ────────────────────────────────────────
        workManagerScheduler.scheduleUploadTask(task.id, fileUriStr, clientCallId)

        true
    }

    private companion object {
        /** Reject files ≤ 2 KB — almost certainly silence / corrupt. */
        const val MIN_FILE_BYTES = 2048L
    }
}
