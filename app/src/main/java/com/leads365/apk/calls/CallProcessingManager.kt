package com.leads365.apk.calls

import android.provider.CallLog
import android.util.Log
import com.leads365.apk.BuildConfig
import com.leads365.apk.core.AppResult
import com.leads365.apk.core.CallDirection
import com.leads365.apk.core.CallEvent
import com.leads365.apk.core.PhoneNumberNormalizer
import com.leads365.apk.core.PrivacyRedactor
import com.leads365.apk.data.repository.CallRepository
import com.leads365.apk.data.repository.LeadRepository
import com.leads365.apk.database.entity.CallEntity
import com.leads365.apk.database.entity.LeadEntity
import com.leads365.apk.recordings.DiscoveryResult
import com.leads365.apk.recordings.RecordingDiscoveryCoordinator
import com.leads365.apk.network.auth.TokenProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed class CallProcessingResult {
    data class Recorded(
        val call: CallEntity,
        val lead: LeadEntity,
        val discoveryResult: DiscoveryResult? = null
    ) : CallProcessingResult()
    data class UnlinkedIncomingRecorded(
        val call: CallEntity,
        val discoveryResult: DiscoveryResult? = null
    ) : CallProcessingResult()
    data class DuplicateIgnored(val existingCall: CallEntity) : CallProcessingResult()
    data class RejectedNotALead(val redactedNumber: String) : CallProcessingResult()
    data class RejectedDoNotRecord(val lead: LeadEntity) : CallProcessingResult()
    data class Error(val message: String) : CallProcessingResult()
}

@Singleton
class CallProcessingManager(
    private val leadRepository: LeadRepository,
    private val callRepository: CallRepository,
    private val pendingCallManager: PendingCallManager,
    private val normalizer: PhoneNumberNormalizer,
    private val recordingDiscoveryCoordinator: RecordingDiscoveryCoordinator?,
    private val tokenProvider: TokenProvider? = null,
    private val autoLeadCaptureConfig: AutoLeadCaptureConfig? = null,
    @Suppress("UNUSED_PARAMETER") dummy: Unit = Unit
) {

    @Inject
    constructor(
        leadRepository: LeadRepository,
        callRepository: CallRepository,
        pendingCallManager: PendingCallManager,
        normalizer: PhoneNumberNormalizer,
        recordingDiscoveryCoordinator: RecordingDiscoveryCoordinator,
        tokenProvider: TokenProvider,
        autoLeadCaptureConfig: AutoLeadCaptureConfig
    ) : this(
        leadRepository = leadRepository,
        callRepository = callRepository,
        pendingCallManager = pendingCallManager,
        normalizer = normalizer,
        recordingDiscoveryCoordinator = recordingDiscoveryCoordinator,
        tokenProvider = tokenProvider,
        autoLeadCaptureConfig = autoLeadCaptureConfig,
        dummy = Unit
    )

    constructor(
        leadRepository: LeadRepository,
        callRepository: CallRepository,
        pendingCallManager: PendingCallManager,
        normalizer: PhoneNumberNormalizer,
        recordingDiscoveryCoordinator: RecordingDiscoveryCoordinator,
        tokenProvider: TokenProvider
    ) : this(
        leadRepository = leadRepository,
        callRepository = callRepository,
        pendingCallManager = pendingCallManager,
        normalizer = normalizer,
        recordingDiscoveryCoordinator = recordingDiscoveryCoordinator,
        tokenProvider = tokenProvider,
        autoLeadCaptureConfig = null,
        dummy = Unit
    )

    constructor(
        leadRepository: LeadRepository,
        callRepository: CallRepository,
        pendingCallManager: PendingCallManager,
        normalizer: PhoneNumberNormalizer,
        recordingDiscoveryCoordinator: RecordingDiscoveryCoordinator
    ) : this(
        leadRepository = leadRepository,
        callRepository = callRepository,
        pendingCallManager = pendingCallManager,
        normalizer = normalizer,
        recordingDiscoveryCoordinator = recordingDiscoveryCoordinator,
        tokenProvider = null,
        autoLeadCaptureConfig = null,
        dummy = Unit
    )

    constructor(
        leadRepository: LeadRepository,
        callRepository: CallRepository,
        pendingCallManager: PendingCallManager,
        normalizer: PhoneNumberNormalizer
    ) : this(
        leadRepository = leadRepository,
        callRepository = callRepository,
        pendingCallManager = pendingCallManager,
        normalizer = normalizer,
        recordingDiscoveryCoordinator = null,
        tokenProvider = null,
        autoLeadCaptureConfig = null,
        dummy = Unit
    )

    private val processedSignatures = ConcurrentHashMap<String, Long>()
    private val processingMutex = Mutex()

    private val _completedLeadCalls = MutableSharedFlow<Pair<CallEntity, LeadEntity>>(extraBufferCapacity = 10)
    val completedLeadCalls: SharedFlow<Pair<CallEntity, LeadEntity>> = _completedLeadCalls.asSharedFlow()

    /**
     * Non-negotiable call processing pipeline:
     * 1. Deduplication (in-memory signature and Room database query).
     * 2. Number normalization.
     * 3. Lead lookup against Room database (and pending call context).
     * 4. Assigned-lead gate: non-leads halted immediately.
     * 5. DNR gate: Do-Not-Record leads halted immediately.
     * 6. Eligible call persisted to Room with unique clientCallId UUID.
     */
    suspend fun processCallEvent(callEvent: CallEvent): CallProcessingResult = processingMutex.withLock {
        val now = System.currentTimeMillis()
        val normalizedNumber = normalizer.normalizeToE164(callEvent.normalizedNumber)
            ?: normalizer.normalizeToE164(callEvent.rawNumber)
            ?: callEvent.normalizedNumber

        val redactedNumber = PrivacyRedactor.redactPhoneNumber(normalizedNumber)

        // 1. In-memory deduplication check (strictly scoped to SIM calls by callLogId or phone + startTime ± 3s)
        val rawNativeIdEarly = callEvent.id.trim()
        val memorySignature = if (rawNativeIdEarly.isNotBlank() && !rawNativeIdEarly.startsWith("call_")) {
            "sim_id_${rawNativeIdEarly}"
        } else {
            "sim_${normalizedNumber}_${callEvent.startTimeEpochMs / 3_000L}"
        }
        val lastSeenMemory = processedSignatures[memorySignature]
        if (lastSeenMemory != null && (now - lastSeenMemory) < DEDUPLICATION_WINDOW_MS) {
            Log.d(TAG, "Duplicate SIM call ignored (memory): signature=$memorySignature")
            val existing = (callRepository.findCallBySignature(normalizedNumber, callEvent.startTimeEpochMs, SIM_DEDUP_TOLERANCE_MS) as? AppResult.Success)?.data
                ?.takeIf { it.recordingOrigin != "whatsapp_voip" }
            return@withLock CallProcessingResult.DuplicateIgnored(existing ?: createStubEntity(callEvent, normalizedNumber))
        }

        // 2. Database deduplication check for native SIM calls:
        //    Deduplicate strictly by callLogId or (normalizedNumber + callStartTimestamp ± 3s) against SIM calls.
        //    A WhatsApp VoIP session must NEVER block, lock, or drop a native SIM TelephonyManager / CallLog event.
        val installIdForDedup = tokenProvider?.getDeviceIdOrInstallId()?.trim()?.ifEmpty { null }
        val tenantIdForDedup = tokenProvider?.getAgencyAccountId()?.trim()?.ifEmpty { null }
        val candidateClientIdForDedup = if (!tenantIdForDedup.isNullOrBlank() && !installIdForDedup.isNullOrBlank() &&
            rawNativeIdEarly.isNotBlank() && !rawNativeIdEarly.startsWith("call_")
        ) {
            "call_${tenantIdForDedup}_${installIdForDedup}_$rawNativeIdEarly"
        } else {
            null
        }

        var existingDbCall: CallEntity? = candidateClientIdForDedup?.let { cid ->
            (callRepository.getByClientCallId(cid) as? AppResult.Success)?.data
        }
        if (existingDbCall == null) {
            existingDbCall = when (val res = callRepository.findCallBySignature(normalizedNumber, callEvent.startTimeEpochMs, SIM_DEDUP_TOLERANCE_MS)) {
                is AppResult.Success -> res.data?.takeIf { it.recordingOrigin != "whatsapp_voip" }
                else -> null
            }
        }
        // Only suppress an Android CallLog entry if the OS explicitly tagged it as a WhatsApp VoIP PhoneAccount
        // AND an overlapping whatsapp_voip call is already recorded. Native SIM calls are never suppressed by WhatsApp.
        if (existingDbCall == null && isWhatsAppCallLogAccount(callEvent.simId)) {
            val incomingDigits = normalizer.extractLast10Digits(normalizedNumber).ifEmpty {
                normalizer.extractLast10Digits(callEvent.rawNumber)
            }
            if (incomingDigits.length >= 7) {
                val recentCalls = (callRepository.getRecentCalls(30) as? AppResult.Success)?.data.orEmpty()
                val evStart = callEvent.startTimeEpochMs
                val evEnd = evStart + (callEvent.durationSeconds.coerceAtLeast(1L) * 1000L)
                existingDbCall = recentCalls.firstOrNull { candidate ->
                    if (candidate.recordingOrigin != "whatsapp_voip") return@firstOrNull false
                    val candDigits = normalizer.extractLast10Digits(candidate.normalizedNumber).ifEmpty {
                        normalizer.extractLast10Digits(candidate.rawNumber)
                    }
                    if (candDigits != incomingDigits) return@firstOrNull false
                    val candStart = candidate.startTimeEpochMs
                    val candEnd = candStart + (candidate.durationSeconds.coerceAtLeast(1L) * 1000L)
                    val overlaps = candStart <= (evEnd + 15_000L) && candEnd >= (evStart - 15_000L)
                    val closeStart = kotlin.math.abs(candStart - evStart) <= 60_000L
                    overlaps || closeStart
                }
            }
        }
        if (existingDbCall != null) {
            Log.d(TAG, "Duplicate call ignored (database): callId=${existingDbCall.clientCallId}")
            processedSignatures[memorySignature] = now
            return@withLock CallProcessingResult.DuplicateIgnored(existingDbCall)
        }

        // 3. Resolve Assigned Lead
        var matchingLead: LeadEntity? = when (val leadRes = leadRepository.getLeadByNormalizedNumber(normalizedNumber)) {
            is AppResult.Success -> leadRes.data
            else -> null
        }

        // Fallback: check last 10 digits across normalized and raw number fields
        if (matchingLead == null) {
            val incomingLast10 = normalizer.extractLast10Digits(normalizedNumber).ifEmpty {
                normalizer.extractLast10Digits(callEvent.rawNumber)
            }
            if (incomingLast10.isNotEmpty()) {
                val allLeads = (leadRepository.getAllLeads() as? AppResult.Success)?.data.orEmpty()
                matchingLead = allLeads.firstOrNull { lead ->
                    val norm10 = normalizer.extractLast10Digits(lead.normalizedNumber)
                    val raw10 = normalizer.extractLast10Digits(lead.rawNumber)
                    (norm10.isNotEmpty() && norm10 == incomingLast10) ||
                    (raw10.isNotEmpty() && raw10 == incomingLast10)
                }
            }
        }

        // If outgoing call, also verify against pending call context
        val pendingContext = pendingCallManager.consumePendingCallForNumber(normalizedNumber)
        if (matchingLead == null && pendingContext != null) {
            matchingLead = (leadRepository.getLeadById(pendingContext.leadId) as? AppResult.Success)?.data
        }

        // Fallback: Check wizard test leads and persist to local Room cache (DEBUG/QA builds only)
        if (matchingLead == null && BuildConfig.DEBUG) {
            val testLead = pendingCallManager.findTestLead(normalizedNumber)
            if (testLead != null) {
                val redactedLeadName = com.leads365.apk.core.PrivacyRedactor.redactPhoneNumber(testLead.name)
                Log.i(TAG, "Resolved call to wizard test lead (DEBUG only): id=${testLead.id}, name=$redactedLeadName. Syncing to Room database.")
                leadRepository.saveLead(testLead)
                matchingLead = testLead
            }
        }

        // Fallback: Automatic Lead Capture for Answered Incoming, Missed/Rejected, and Answered Outgoing Calls
        val currentTenantId = tokenProvider?.getAgencyAccountId()?.trim()?.ifEmpty { null }
        val currentWorkspaceId = tokenProvider?.getActiveWorkspaceId()?.trim()?.ifEmpty { null }
        val phoneDigits = normalizer.extractLast10Digits(normalizedNumber).ifEmpty {
            normalizedNumber.replace("[^0-9]".toRegex(), "")
        }
        val isAutoEnabled = autoLeadCaptureConfig?.isAutoLeadCreationEnabled() == true
        val isOutgoingAutoEnabled = autoLeadCaptureConfig?.isOutgoingAutoLeadCreationEnabled() == true
        val minDuration = autoLeadCaptureConfig?.getMinDurationSeconds() ?: AutoLeadCaptureConfig.DEFAULT_MIN_DURATION_SECONDS
        val isValidCallerNumber = phoneDigits.length >= 7 &&
            !normalizedNumber.contains("unknown", ignoreCase = true) &&
            !normalizedNumber.contains("private", ignoreCase = true)

        val isMissed = callEvent.direction == CallDirection.MISSED ||
            callEvent.direction == CallDirection.REJECTED ||
            callEvent.callType == CallLog.Calls.MISSED_TYPE ||
            callEvent.callType == CallLog.Calls.REJECTED_TYPE ||
            callEvent.callType == CallLog.Calls.BLOCKED_TYPE
        val isOutgoing = (callEvent.direction == CallDirection.OUTGOING ||
            callEvent.callType == CallLog.Calls.OUTGOING_TYPE) && !isMissed
        val isIncoming = (callEvent.direction == CallDirection.INCOMING ||
            callEvent.callType == CallLog.Calls.INCOMING_TYPE) && !isMissed && !isOutgoing

        val isEligibleForAutoLead = matchingLead == null &&
            isAutoEnabled &&
            isValidCallerNumber && (
                (isIncoming && callEvent.durationSeconds >= minDuration) ||
                isMissed ||
                (isOutgoing && isOutgoingAutoEnabled && !isMissed && callEvent.durationSeconds >= minDuration)
            )

        if (isEligibleForAutoLead) {
            // Check Do-Not-Record (DNR) policy before auto-creating lead
            val isDnr = try {
                val allLeads = (leadRepository.getAllLeads() as? AppResult.Success)?.data.orEmpty()
                allLeads.any { it.isDoNotRecord && (it.normalizedNumber == normalizedNumber || normalizer.extractLast10Digits(it.normalizedNumber) == phoneDigits) }
            } catch (e: Exception) {
                false
            }

            if (!isDnr) {
                val autoLeadId = "lead_auto_${phoneDigits}_${callEvent.startTimeEpochMs}"
                val provisionalName = if (isOutgoing) {
                    "Outbound Contact - $normalizedNumber"
                } else {
                    "Unknown Caller - $normalizedNumber"
                }
                val leadNotes = when {
                    isMissed -> "Auto-captured from missed incoming call"
                    isOutgoing -> "Auto-captured from answered outgoing call (${callEvent.durationSeconds}s) [Outbound Call]"
                    else -> "Auto-captured from answered incoming call (${callEvent.durationSeconds}s)"
                }
                val autoLead = LeadEntity(
                    id = autoLeadId,
                    name = provisionalName,
                    rawNumber = callEvent.rawNumber,
                    normalizedNumber = normalizedNumber,
                    status = "New",
                    isDoNotRecord = false,
                    notes = leadNotes,
                    createdAtEpochMs = callEvent.startTimeEpochMs,
                    updatedAtEpochMs = now,
                    workspaceId = currentWorkspaceId,
                    tenantId = currentTenantId
                )
                val saveRes = leadRepository.saveLead(autoLead)
                if (saveRes is AppResult.Success) {
                    matchingLead = autoLead
                    val dirLabel = when {
                        isMissed -> "missed"
                        isOutgoing -> "outgoing"
                        else -> "incoming"
                    }
                    Log.i(TAG, "Auto-created provisional Lead for $dirLabel call: id=$autoLeadId, phone=$redactedNumber, duration=${callEvent.durationSeconds}s")
                } else {
                    Log.w(TAG, "Failed to persist auto-created Lead: $saveRes")
                }
            } else {
                Log.i(TAG, "Skipping auto-lead creation: number $redactedNumber matches Do-Not-Record (DNR) policy.")
            }
        }

        // 4. Assigned-Lead Gate & Unlinked Incoming Customer Detection
        val isUnlinkedInbound = matchingLead == null && (callEvent.direction == CallDirection.INCOMING || isMissed)

        if (matchingLead == null && !isUnlinkedInbound) {
            Log.i(TAG, "GATE REJECT: Number $redactedNumber is not an assigned lead. Halting call recording pipeline (without poisoning dedup cache).")
            cleanupOldSignatures(now)
            return@withLock CallProcessingResult.RejectedNotALead(redactedNumber)
        }

        // 5. Do-Not-Record (DNR) Gate
        if (matchingLead != null && matchingLead.isDoNotRecord) {
            Log.i(TAG, "GATE REJECT: Lead id=${matchingLead.id} ($redactedNumber) is marked Do-Not-Record. Halting before recording lookup.")
            processedSignatures[memorySignature] = now
            cleanupOldSignatures(now)
            return@withLock CallProcessingResult.RejectedDoNotRecord(matchingLead)
        }

        // 6. Persist Eligible Call to Room with canonical deterministic clientCallId
        val rawNativeId = callEvent.id.trim()
        val installId = tokenProvider?.getDeviceIdOrInstallId()?.trim()?.ifEmpty { null }
        val tenantId = tokenProvider?.getAgencyAccountId()?.trim()?.ifEmpty { null }

        val hasRequiredIdentity = !tenantId.isNullOrBlank() && !installId.isNullOrBlank()

        val clientCallId = if (hasRequiredIdentity) {
            if (rawNativeId.isNotBlank() && !rawNativeId.startsWith("call_")) {
                "call_${tenantId}_${installId}_$rawNativeId"
            } else {
                "call_${tenantId}_${installId}_${phoneDigits}_${callEvent.startTimeEpochMs}"
            }
        } else {
            // Unsafe identity placeholders like "dev" or "default" are NEVER used.
            // Safely defer call sync until identity is available while preserving the call locally.
            val localKey = if (rawNativeId.isNotBlank() && !rawNativeId.startsWith("call_")) {
                rawNativeId
            } else {
                "${phoneDigits}_${callEvent.startTimeEpochMs}"
            }
            "local_pending_call_$localKey"
        }

        val syncStatus = if (hasRequiredIdentity) "PENDING" else "DEFERRED_IDENTITY"

        val callType = callEvent.callType ?: when (callEvent.direction) {
            CallDirection.INCOMING -> CallLog.Calls.INCOMING_TYPE
            CallDirection.OUTGOING -> CallLog.Calls.OUTGOING_TYPE
            CallDirection.MISSED -> CallLog.Calls.MISSED_TYPE
            CallDirection.REJECTED -> CallLog.Calls.REJECTED_TYPE
            CallDirection.UNKNOWN -> if (isUnlinkedInbound) CallLog.Calls.INCOMING_TYPE else CallLog.Calls.OUTGOING_TYPE
        }

        val initialOutcome = if (isMissed) "Missed" else null

        val callEntity = CallEntity(
            id = clientCallId,
            clientCallId = clientCallId,
            normalizedNumber = normalizedNumber,
            rawNumber = callEvent.rawNumber,
            callType = callType,
            startTimeEpochMs = callEvent.startTimeEpochMs,
            durationSeconds = callEvent.durationSeconds,
            isLeadCall = matchingLead != null,
            leadId = matchingLead?.id,
            notes = if (matchingLead?.id?.startsWith("lead_auto_") == true) {
                matchingLead.notes
            } else if (isUnlinkedInbound) {
                if (isMissed) "Missed call (Unlinked caller)"
                else "Unlinked incoming call (Website Call attribution unverified)"
            } else if (isMissed) {
                "Missed call"
            } else {
                null
            },
            simId = callEvent.simId,
            callOutcome = initialOutcome,
            syncStatus = syncStatus,
            hasRecording = false,
            workspaceId = currentWorkspaceId,
            tenantId = tenantId
        )

        val saveResult = callRepository.recordCall(callEntity)
        if (saveResult is AppResult.Failure) {
            Log.e(TAG, "Failed to persist call record to Room: ${saveResult.error.message}")
            return@withLock CallProcessingResult.Error("Database error persisting call: ${saveResult.error.message}")
        }

        processedSignatures[memorySignature] = now
        cleanupOldSignatures(now)

        Log.i(TAG, "Eligible call persisted: clientCallId=$clientCallId, isUnlinked=$isUnlinkedInbound, leadId=${matchingLead?.id}, direction=${callEvent.direction}, duration=${callEvent.durationSeconds}s")

        // Phase 7: Trigger targeted recording discovery only for answered calls (skip for missed/rejected calls)
        val discoveryResult = if (!isMissed) {
            recordingDiscoveryCoordinator?.discoverAndMatchRecording(
                callEvent = callEvent,
                lead = matchingLead,
                callId = clientCallId
            )
        } else {
            null
        }

        val finalCallEntity = if (discoveryResult is DiscoveryResult.Matched) {
            val updated = callEntity.copy(
                hasRecording = true,
                recordingUri = discoveryResult.candidate.uriString,
                recordingFileName = discoveryResult.candidate.displayName,
                recordingFileSizeBytes = discoveryResult.candidate.sizeBytes
            )
            callRepository.updateRecordingMatch(
                callId = clientCallId,
                hasRecording = true,
                recordingUri = discoveryResult.candidate.uriString,
                recordingFileName = discoveryResult.candidate.displayName,
                recordingFileSizeBytes = discoveryResult.candidate.sizeBytes
            )
            updated
        } else {
            callEntity
        }

        // Emit for Post-Call outcome prompt (if not missed and lead exists)
        if (!isMissed && matchingLead != null) {
            _completedLeadCalls.tryEmit(Pair(finalCallEntity, matchingLead))
        }

        // Single authoritative immediate backend report per newly recorded call (callers inspect syncStatus
        // instead of re-invoking reportCallToBackend, preventing 2-4x duplicate HTTP requests).
        var reportedCallEntity = finalCallEntity
        if (finalCallEntity.syncStatus == "PENDING") {
            try {
                val reportRes = callRepository.reportCallToBackend(finalCallEntity.clientCallId)
                if (reportRes is AppResult.Success) {
                    reportedCallEntity = finalCallEntity.copy(syncStatus = "SYNCED")
                }
            } catch (syncErr: Exception) {
                Log.w(TAG, "Immediate backend report for ${finalCallEntity.clientCallId} deferred: ${syncErr.message}")
            }
        }

        if (matchingLead != null) {
            CallProcessingResult.Recorded(reportedCallEntity, matchingLead, discoveryResult)
        } else {
            CallProcessingResult.UnlinkedIncomingRecorded(reportedCallEntity, discoveryResult)
        }
    }

    private fun cleanupOldSignatures(now: Long) {
        processedSignatures.entries.removeIf { (now - it.value) > DEDUPLICATION_WINDOW_MS }
    }

    private fun createStubEntity(callEvent: CallEvent, normalizedNumber: String): CallEntity {
        return CallEntity(
            id = "stub_${callEvent.startTimeEpochMs}",
            clientCallId = "stub_${callEvent.startTimeEpochMs}",
            normalizedNumber = normalizedNumber,
            rawNumber = callEvent.rawNumber,
            callType = CallLog.Calls.OUTGOING_TYPE,
            startTimeEpochMs = callEvent.startTimeEpochMs,
            durationSeconds = callEvent.durationSeconds
        )
    }

    companion object {
        private const val TAG = "CallProcessingManager"
        private const val DEDUPLICATION_WINDOW_MS = 900_000L // 15 minutes
        private const val SIM_DEDUP_TOLERANCE_MS = 3_000L

        internal fun isWhatsAppCallLogAccount(simId: String?): Boolean {
            if (simId.isNullOrBlank()) return false
            val lower = simId.lowercase()
            return lower.contains("com.whatsapp") || lower.contains("whatsapp")
        }
    }
}
