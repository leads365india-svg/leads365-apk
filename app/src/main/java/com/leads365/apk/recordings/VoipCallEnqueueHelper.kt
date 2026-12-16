package com.leads365.apk.recordings

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.util.Log
import com.leads365.apk.calls.AutoLeadCaptureConfig
import com.leads365.apk.calls.WhatsAppCallAccessibilityService
import com.leads365.apk.core.AppResult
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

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

    private val enqueueMutex = Mutex()

    /**
     * Validates and enqueues a WhatsApp VoIP recording for upload.
     *
     * Deduplicates concurrent or back-to-back overlapping captures of the same WhatsApp call
     * (matching normalized phone/caller + overlapping time window) so only ONE [CallEntity],
     * ONE [UploadTaskEntity], and ONE backend call report are created per call.
     *
     * @param callerIdentifier Phone number or display name from the accessibility event.
     * @param sourceApp        Package name of the calling app (com.whatsapp or com.whatsapp.w4b).
     * @param file             The recorded audio file (must be inside filesDir/voip_recordings).
     * @param startTimeMs      Epoch-ms when the VoIP call started.
     * @param durationSec      Call duration in seconds (rounded up to at least 1).
     * @return true if a new recording call/task was enqueued; false if rejected/deleted or merged into an existing overlapping call.
     */
    suspend fun enqueueVoipRecording(
        callerIdentifier: String,
        sourceApp: String,
        file: File,
        startTimeMs: Long,
        durationSec: Int,
        callType: Int = CallLog.Calls.OUTGOING_TYPE
    ): Boolean = withContext(Dispatchers.IO) {
        enqueueMutex.withLock {
            enqueueVoipRecordingLocked(
                callerIdentifier = callerIdentifier,
                sourceApp = sourceApp,
                file = file,
                startTimeMs = startTimeMs,
                durationSec = durationSec,
                callType = callType
            )
        }
    }

    private suspend fun enqueueVoipRecordingLocked(
        callerIdentifier: String,
        sourceApp: String,
        file: File,
        startTimeMs: Long,
        durationSec: Int,
        callType: Int
    ): Boolean {

        // ── 1. File sanity check ─────────────────────────────────────────────
        if (!file.exists() || file.length() <= MIN_FILE_BYTES) {
            runCatching { file.delete() }
            return false
        }

        // ── 1b. Reject blacklisted static WhatsApp UI labels (defense against ghost calls) ──
        if (WhatsAppCallAccessibilityService.isBlacklistedUiLabel(callerIdentifier)) {
            Log.w(TAG, "Discarding ghost VoIP recording with blacklisted UI caller label: '$callerIdentifier'")
            runCatching { file.delete() }
            return false
        }

        // ── 2. Policy-pause gate ─────────────────────────────────────────────
        if (policyRepository.isRecordingSyncPaused()) {
            runCatching { file.delete() }
            return false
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
            return false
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

        val appLabel    = if (sourceApp == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        val fileUriStr  = Uri.fromFile(file).toString()
        val workspaceId = matchedLead?.workspaceId?.trim()?.ifEmpty { null }
            ?: tokenProvider.getActiveWorkspaceId()?.trim()?.ifEmpty { null }

        // ── 5a. Deduplicate overlapping WhatsApp VoIP capture before creating any CallEntity/LeadEntity ──
        val overlappingCall = findOverlappingWhatsAppCall(
            tenantId = tenantId,
            resolvedPhone = resolvedPhone,
            trimmedCaller = trimmedCaller,
            startTimeMs = startTimeMs,
            durationSec = finalDurationSec,
            callType = callType
        )
        if (overlappingCall != null) {
            Log.i(
                TAG,
                "Merging duplicate WhatsApp VoIP capture into existing call=${overlappingCall.clientCallId} " +
                    "(existingStart=${overlappingCall.startTimeEpochMs}, newStart=$startTimeMs)"
            )
            mergeIntoExistingWhatsAppCall(
                existingCall = overlappingCall,
                matchedLeadInitial = matchedLead,
                tenantLeads = tenantLeads,
                resolvedPhone = resolvedPhone,
                trimmedCaller = trimmedCaller,
                appLabel = appLabel,
                file = file,
                fileUriStr = fileUriStr,
                finalDurationSec = finalDurationSec,
                callType = callType,
                tenantId = tenantId,
                workspaceId = workspaceId
            )
            return false
        }

        val clientCallId = if (!tenantId.isNullOrBlank() && !installId.isNullOrBlank()) {
            "wa_voip_${tenantId}_${installId}_$startTimeMs"
        } else {
            "local_pending_call_wa_$startTimeMs"
        }

        val syncStatus  = if (clientCallId.startsWith("local_pending_call_")) "DEFERRED_IDENTITY" else "PENDING"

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
                    return false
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

        return true
    }

    private suspend fun findOverlappingWhatsAppCall(
        tenantId: String?,
        resolvedPhone: String?,
        trimmedCaller: String,
        startTimeMs: Long,
        durationSec: Int,
        callType: Int
    ): CallEntity? {
        val recentCalls = (callRepository.getRecentCalls(40) as? AppResult.Success)?.data.orEmpty()
        if (recentCalls.isEmpty()) return null

        val newStart = startTimeMs
        val newEnd = startTimeMs + (durationSec.toLong().coerceAtLeast(1L) * 1000L)
        val incomingDigits = resolvedPhone?.let { phoneNumberNormalizer.extractLast10Digits(it) }
            ?.takeIf { it.length >= 7 }
            ?: phoneNumberNormalizer.extractLast10Digits(trimmedCaller).takeIf { it.length >= 7 }

        return recentCalls.firstOrNull { existing ->
            if (existing.recordingOrigin != "whatsapp_voip") return@firstOrNull false
            if (tenantId != null && existing.tenantId != null && existing.tenantId != tenantId) return@firstOrNull false
            if (existing.callType != callType) return@firstOrNull false

            val sameParty = run {
                val existingDigits = phoneNumberNormalizer.extractLast10Digits(existing.normalizedNumber)
                    .takeIf { it.length >= 7 }
                    ?: phoneNumberNormalizer.extractLast10Digits(existing.rawNumber).takeIf { it.length >= 7 }
                when {
                    resolvedPhone != null && existing.normalizedNumber == resolvedPhone -> true
                    incomingDigits != null && existingDigits != null && incomingDigits == existingDigits -> true
                    existing.rawNumber.equals(trimmedCaller, ignoreCase = true) -> true
                    else -> false
                }
            }
            if (!sameParty) return@firstOrNull false

            val existingStart = existing.startTimeEpochMs
            val existingEnd = existingStart + (existing.durationSeconds.coerceAtLeast(1L) * 1000L)
            val intervalsOverlap =
                existingStart <= (newEnd + OVERLAP_TOLERANCE_MS) &&
                    existingEnd >= (newStart - OVERLAP_TOLERANCE_MS)
            val startTimesClose = abs(existingStart - newStart) <= SAME_CALL_START_WINDOW_MS
            intervalsOverlap || startTimesClose
        }
    }

    private suspend fun mergeIntoExistingWhatsAppCall(
        existingCall: CallEntity,
        matchedLeadInitial: LeadEntity?,
        tenantLeads: List<LeadEntity>,
        resolvedPhone: String?,
        trimmedCaller: String,
        appLabel: String,
        file: File,
        fileUriStr: String,
        finalDurationSec: Int,
        callType: Int,
        tenantId: String?,
        workspaceId: String?
    ) {
        val mergedDurationSec = maxOf(existingCall.durationSeconds, finalDurationSec.toLong())
        var resolvedLead = matchedLeadInitial
        var newlyCreatedAutoLead = false

        val isOutgoingCall = callType == CallLog.Calls.OUTGOING_TYPE
        val isAutoEnabled = autoLeadCaptureConfig?.isAutoLeadCreationEnabled(tenantId) == true
        val isOutgoingAutoEnabled = autoLeadCaptureConfig?.isOutgoingAutoLeadCreationEnabled(tenantId) == true
        val minDuration = autoLeadCaptureConfig?.getMinDurationSeconds(tenantId)
            ?: AutoLeadCaptureConfig.DEFAULT_MIN_DURATION_SECONDS

        val existingLeadId = existingCall.leadId?.trim()?.ifEmpty { null }
        val outboundPhone = resolvedPhone ?: existingCall.normalizedNumber.takeIf { phoneNumberNormalizer.isValid(it) }

        if (existingLeadId == null &&
            resolvedLead == null &&
            isOutgoingCall &&
            isAutoEnabled &&
            isOutgoingAutoEnabled &&
            mergedDurationSec >= minDuration &&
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
                if (!phoneDnr) {
                    val provisionalLeadId = "lead_auto_${resolvedDigits}_${existingCall.startTimeEpochMs}"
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
                        notes = "Auto-captured from answered outgoing call (${mergedDurationSec}s) [Outbound Call • WhatsApp]",
                        createdAtEpochMs = existingCall.startTimeEpochMs,
                        updatedAtEpochMs = System.currentTimeMillis(),
                        workspaceId = existingCall.workspaceId ?: workspaceId,
                        tenantId = existingCall.tenantId ?: tenantId
                    )
                    leadDao.insert(autoLead)
                    resolvedLead = autoLead
                    newlyCreatedAutoLead = true
                }
            }
        }

        val finalLeadId = existingLeadId ?: resolvedLead?.id
        val existingTask = (uploadQueueRepository.getTaskByCallId(existingCall.clientCallId) as? AppResult.Success)?.data
            ?: if (existingCall.id != existingCall.clientCallId) {
                (uploadQueueRepository.getTaskByCallId(existingCall.id) as? AppResult.Success)?.data
            } else null

        val taskAlreadyUploaded = existingTask?.status in setOf(
            UploadTaskEntity.STATE_UPLOADED,
            UploadTaskEntity.STATUS_COMPLETED
        )

        val existingFile = existingCall.localFilePath?.takeIf { it.isNotBlank() }?.let { File(it) }
        val existingFileSize = existingFile?.takeIf { it.exists() }?.length()
            ?: existingCall.recordingFileSizeBytes
            ?: 0L
        val shouldReplaceFile = !taskAlreadyUploaded && (
            !existingCall.hasRecording ||
                existingCall.recordingUri.isNullOrBlank() ||
                (existingFile != null && !existingFile.exists()) ||
                file.length() > existingFileSize
            )

        if (shouldReplaceFile) {
            if (existingFile != null && existingFile.absolutePath != file.absolutePath && isManagedVoipFile(existingFile)) {
                runCatching { existingFile.delete() }
            }
        } else {
            if (existingFile?.absolutePath != file.absolutePath) {
                runCatching { file.delete() }
            }
        }

        val hasAutoCapturedTag = newlyCreatedAutoLead ||
            existingCall.notes?.contains("Auto-captured from answered outgoing call") == true ||
            finalLeadId?.startsWith("lead_auto_") == true

        val mergedNotes = when {
            newlyCreatedAutoLead ->
                "$appLabel Call • $trimmedCaller • Auto-captured from answered outgoing call (${mergedDurationSec}s) [Outbound Call]"
            hasAutoCapturedTag && !existingCall.notes.isNullOrBlank() -> existingCall.notes
            !existingCall.notes.isNullOrBlank() -> existingCall.notes
            else -> "$appLabel Call • $trimmedCaller"
        }

        val leadUpgraded = finalLeadId != null && finalLeadId != existingLeadId
        val durationUpgraded = mergedDurationSec > existingCall.durationSeconds
        val notesUpgraded = mergedNotes != existingCall.notes
        val updatedSyncStatus = if (
            existingCall.syncStatus == "SYNCED" && (leadUpgraded || durationUpgraded || notesUpgraded)
        ) {
            "PENDING"
        } else {
            existingCall.syncStatus
        }

        val updatedCall = existingCall.copy(
            durationSeconds = mergedDurationSec,
            isLeadCall = existingCall.isLeadCall || finalLeadId != null,
            leadId = finalLeadId,
            syncStatus = updatedSyncStatus,
            hasRecording = true,
            recordingUri = if (shouldReplaceFile) fileUriStr else existingCall.recordingUri,
            recordingFileName = if (shouldReplaceFile) file.name else existingCall.recordingFileName,
            recordingFileSizeBytes = if (shouldReplaceFile) file.length() else existingCall.recordingFileSizeBytes,
            localFilePath = if (shouldReplaceFile) file.absolutePath else existingCall.localFilePath,
            workspaceId = existingCall.workspaceId ?: workspaceId,
            tenantId = existingCall.tenantId ?: tenantId,
            notes = mergedNotes
        )
        callRepository.updateCall(updatedCall)

        if (!taskAlreadyUploaded) {
            val targetUri = if (shouldReplaceFile) fileUriStr else (existingTask?.localFileUri ?: existingCall.recordingUri ?: fileUriStr)
            val targetName = if (shouldReplaceFile) file.name else (existingTask?.fileName ?: existingCall.recordingFileName ?: file.name)
            val targetSize = if (shouldReplaceFile) file.length() else (existingTask?.fileSizeBytes ?: existingCall.recordingFileSizeBytes ?: file.length())
            val taskToSave = if (existingTask != null) {
                existingTask.copy(
                    leadId = finalLeadId ?: existingTask.leadId,
                    localFileUri = targetUri,
                    fileName = targetName,
                    fileSizeBytes = targetSize,
                    status = if (shouldReplaceFile || leadUpgraded) UploadTaskEntity.STATE_FILE_FOUND else existingTask.status,
                    workspaceId = existingTask.workspaceId ?: workspaceId,
                    tenantId = existingTask.tenantId ?: tenantId,
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            } else {
                UploadTaskEntity(
                    id = UUID.randomUUID().toString(),
                    callId = existingCall.clientCallId,
                    leadId = finalLeadId ?: "unlinked",
                    localFileUri = targetUri,
                    fileName = targetName,
                    fileSizeBytes = targetSize,
                    status = UploadTaskEntity.STATE_FILE_FOUND,
                    tenantId = existingCall.tenantId ?: tenantId,
                    workspaceId = existingCall.workspaceId ?: workspaceId
                )
            }
            uploadQueueRepository.enqueueTask(taskToSave)
            if (existingTask == null || shouldReplaceFile || leadUpgraded) {
                workManagerScheduler.scheduleUploadTask(taskToSave.id, taskToSave.localFileUri, existingCall.clientCallId)
            }
        }
    }

    private fun isManagedVoipFile(file: File): Boolean {
        return runCatching {
            val voipRoot = File(context.filesDir, "voip_recordings").canonicalPath
            file.canonicalPath.startsWith(voipRoot)
        }.getOrDefault(false)
    }

    private companion object {
        private const val TAG = "VoipCallEnqueueHelper"

        /** Reject files ≤ 2 KB — almost certainly silence / corrupt. */
        const val MIN_FILE_BYTES = 2048L

        /** Tolerance around call [start, end] when coalescing duplicate WhatsApp captures. */
        const val OVERLAP_TOLERANCE_MS = 15_000L

        /** Max start-time delta treated as the same WhatsApp call when intervals are close. */
        const val SAME_CALL_START_WINDOW_MS = 60_000L
    }
}
