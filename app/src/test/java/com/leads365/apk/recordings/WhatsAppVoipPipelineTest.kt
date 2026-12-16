package com.leads365.apk.recordings

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.leads365.apk.calls.CallLogDiagnosticResult
import com.leads365.apk.calls.WhatsAppCallAccessibilityService
import com.leads365.apk.core.AppResult
import com.leads365.apk.core.PermissionStatus
import com.leads365.apk.core.PhoneNumberNormalizer
import com.leads365.apk.data.repository.CachedPolicy
import com.leads365.apk.data.repository.CallRepositoryImpl
import com.leads365.apk.data.repository.PolicyRepository
import com.leads365.apk.data.repository.UploadQueueRepositoryImpl
import com.leads365.apk.database.Leads365Database
import com.leads365.apk.database.entity.LeadEntity
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.diagnostics.DiagnosticsManager
import com.leads365.apk.network.api.CallApiService
import com.leads365.apk.network.auth.InMemoryTokenProvider
import com.leads365.apk.network.models.AutoLeadPolicyData
import com.leads365.apk.network.models.CallReportRequest
import com.leads365.apk.network.models.CallReportResponse
import com.leads365.apk.network.models.PolicyData
import com.leads365.apk.ui.MainUiState
import com.leads365.apk.work.RecordingUploadWorker
import com.leads365.apk.work.WorkManagerScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class WhatsAppVoipPipelineTest {

    private lateinit var context: Context
    private lateinit var database: Leads365Database
    private lateinit var callRepository: CallRepositoryImpl
    private lateinit var uploadQueueRepository: UploadQueueRepositoryImpl
    private lateinit var tokenProvider: InMemoryTokenProvider
    private lateinit var policyRepository: FakePolicyRepository
    private lateinit var scheduler: RecordingWorkManagerScheduler
    private lateinit var enqueueHelper: VoipCallEnqueueHelper
    private lateinit var voipDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        database = Room.inMemoryDatabaseBuilder(context, Leads365Database::class.java)
            .allowMainThreadQueries()
            .build()

        tokenProvider = InMemoryTokenProvider(
            accessToken = "test_access_token",
            deviceIdOrInstallId = "install_wa_01",
            agencyAccountId = "tenant_wa_01",
            activeWorkspaceId = "ws_wa_01"
        )

        val mockCallApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                return CallReportResponse(success = true)
            }
        }

        callRepository = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = mockCallApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao(),
            recordingDiscoveryCoordinator = null,
            context = context
        )

        uploadQueueRepository = UploadQueueRepositoryImpl(
            uploadTaskDao = database.uploadTaskDao(),
            ioDispatcher = Dispatchers.Unconfined
        )

        policyRepository = FakePolicyRepository()
        scheduler = RecordingWorkManagerScheduler(context, WorkManager.getInstance(context))

        enqueueHelper = VoipCallEnqueueHelper(
            context = context,
            callRepository = callRepository,
            uploadQueueRepository = uploadQueueRepository,
            leadDao = database.leadDao(),
            policyRepository = policyRepository,
            tokenProvider = tokenProvider,
            workManagerScheduler = scheduler,
            phoneNumberNormalizer = PhoneNumberNormalizer("IN")
        )

        voipDir = File(context.filesDir, "voip_recordings").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        voipDir.listFiles()?.forEach { it.delete() }
        database.close()
    }

    @Test
    fun `RecordingUploadManager openStream and inspectStream read file URI with exact bytes and SHA256`() {
        val payload = ByteArray(4096) { idx -> (idx % 127).toByte() }
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val tempFile = File(voipDir, "WA_stream_test.m4a").apply { writeBytes(payload) }
        val fileUri = Uri.fromFile(tempFile).toString()

        val manager = RecordingUploadManager(
            context = context,
            okHttpClient = OkHttpClient(),
            tokenProvider = tokenProvider,
            baseUrl = "https://example.invalid/api"
        )

        manager.openStream(fileUri).use { stream ->
            assertNotNull("openStream must open file:// URI", stream)
            assertArrayEquals(payload, stream!!.readBytes())
        }

        val inspection = manager.inspectStream(fileUri)
        assertNotNull("inspectStream must succeed for file:// URI", inspection)
        assertTrue("SHA-256 must be non-empty", inspection!!.sha256Hex.isNotEmpty())
        assertEquals(expectedSha, inspection.sha256Hex)
        assertEquals(payload.size.toLong(), inspection.bytesRead)
    }

    @Test
    fun `VoipCallEnqueueHelper persists whatsapp_voip CallEntity, enqueues FILE_FOUND UploadTask, and schedules worker`() = runBlocking {
        database.leadDao().insert(
            LeadEntity(
                id = "lead_wa_1",
                name = "Rohan Sharma",
                rawNumber = "+91 98765 43210",
                normalizedNumber = "+919876543210",
                isDoNotRecord = false,
                workspaceId = "ws_wa_lead",
                tenantId = "tenant_wa_01"
            )
        )

        val audioFile = File(voipDir, "WA_Rohan_1732500000000.m4a").apply {
            writeBytes(ByteArray(4096) { 0x42 })
        }

        val result = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "Rohan Sharma",
            sourceApp = "com.whatsapp",
            file = audioFile,
            startTimeMs = 1732500000000L,
            durationSec = 45
        )

        assertTrue("enqueueVoipRecording should return true", result)

        val expectedCallId = "wa_voip_tenant_wa_01_install_wa_01_1732500000000"
        val savedCall = database.callDao().getByClientCallId(expectedCallId)
        assertNotNull("CallEntity must be persisted", savedCall)
        assertEquals("whatsapp_voip", savedCall!!.recordingOrigin)
        assertEquals("tenant_wa_01", savedCall.tenantId)
        assertEquals("ws_wa_lead", savedCall.workspaceId)
        assertEquals("lead_wa_1", savedCall.leadId)
        assertEquals("+919876543210", savedCall.normalizedNumber)
        assertEquals("Rohan Sharma", savedCall.rawNumber)
        assertTrue(savedCall.hasRecording)

        val savedTask = database.uploadTaskDao().getByCallId(expectedCallId)
        assertNotNull("UploadTaskEntity must be enqueued", savedTask)
        assertEquals(UploadTaskEntity.STATE_FILE_FOUND, savedTask!!.status)
        assertTrue("localFileUri must be a file:// URI", savedTask.localFileUri.startsWith("file://"))
        assertEquals("tenant_wa_01", savedTask.tenantId)
        assertEquals("ws_wa_lead", savedTask.workspaceId)

        assertEquals(1, scheduler.scheduledUploads.size)
        val scheduled = scheduler.scheduledUploads.single()
        assertEquals(savedTask.id, scheduled.taskId)
        assertEquals(savedTask.localFileUri, scheduled.fileUri)
        assertEquals(expectedCallId, scheduled.callId)
    }

    @Test
    fun `VoipCallEnqueueHelper deletes temp file and returns false when recording sync is paused`() = runBlocking {
        policyRepository.paused = true
        val audioFile = File(voipDir, "WA_paused.m4a").apply {
            writeBytes(ByteArray(4096) { 0x11 })
        }
        assertTrue(audioFile.exists())

        val result = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+919876543210",
            sourceApp = "com.whatsapp",
            file = audioFile,
            startTimeMs = 1732500001000L,
            durationSec = 20
        )

        assertFalse("Must return false when recording sync is paused", result)
        assertFalse("Temp .m4a file must be deleted when paused", audioFile.exists())
        assertTrue("No call should be persisted when paused", database.callDao().getPendingSyncCalls().isEmpty())
        assertTrue("No upload should be scheduled when paused", scheduler.scheduledUploads.isEmpty())
    }

    @Test
    fun `VoipCallEnqueueHelper deletes temp file and returns false for Do-Not-Record lead`() = runBlocking {
        database.leadDao().insert(
            LeadEntity(
                id = "lead_dnr_1",
                name = "VIP DNR Contact",
                rawNumber = "+91 98111 22333",
                normalizedNumber = "+919811122333",
                isDoNotRecord = true,
                tenantId = "tenant_wa_01"
            )
        )

        val audioFile = File(voipDir, "WA_dnr.m4a").apply {
            writeBytes(ByteArray(4096) { 0x22 })
        }
        assertTrue(audioFile.exists())

        val result = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+919811122333",
            sourceApp = "com.whatsapp.w4b",
            file = audioFile,
            startTimeMs = 1732500002000L,
            durationSec = 30
        )

        assertFalse("Must return false for DNR lead", result)
        assertFalse("Temp .m4a file must be deleted for DNR lead", audioFile.exists())
        assertTrue("No call should be persisted for DNR lead", database.callDao().getPendingSyncCalls().isEmpty())
        assertTrue("No upload should be scheduled for DNR lead", scheduler.scheduledUploads.isEmpty())
    }

    @Test
    fun `DiagnosticsManager exposes optional WhatsApp permissions without blocking canContinueToStep2`() {
        val diag = DiagnosticsManager(
            context = context,
            isSafConfigured = { false },
            isSafValid = { false },
            isMediaStoreAccessible = { false },
            diagnoseCallLog = { CallLogDiagnosticResult.PERMISSION_GRANTED_QUERY_SUCCESS }
        )

        val permissions = diag.checkPermissions()
        val recordAudioItem = permissions.find { it.id == "perm_record_audio" }
        val whatsappA11yItem = permissions.find { it.id == "perm_whatsapp_a11y" }

        assertNotNull("perm_record_audio must be present", recordAudioItem)
        assertNotNull("perm_whatsapp_a11y must be present", whatsappA11yItem)
        assertFalse("perm_record_audio must be optional (isMandatory = false)", recordAudioItem!!.isMandatory)
        assertFalse("perm_whatsapp_a11y must be optional (isMandatory = false)", whatsappA11yItem!!.isMandatory)

        // Simulate mandatory permissions granted while both WhatsApp permissions are NOT_GRANTED
        val simulatedPermissions = permissions.map { item ->
            when {
                item.isMandatory -> item.copy(status = PermissionStatus.GRANTED)
                item.id == "perm_record_audio" || item.id == "perm_whatsapp_a11y" ->
                    item.copy(status = PermissionStatus.NOT_GRANTED)
                else -> item
            }
        }
        val state = MainUiState(permissions = simulatedPermissions)
        assertTrue(
            "canContinueToStep2 must stay true when mandatory cellular permissions are granted and WhatsApp permissions are NOT_GRANTED",
            state.canContinueToStep2
        )
    }

    @Test
    fun `VoipRecordingService watchdog auto-stops only after sawCommunicationMode and enforces 44_1kHz 64kbps config`() {
        assertEquals(44_100, VoipRecordingService.AUDIO_SAMPLING_RATE)
        assertEquals(64_000, VoipRecordingService.AUDIO_ENCODING_BITRATE)
        assertEquals(195L * 1024L * 1024L, VoipRecordingService.MAX_FILE_SIZE_BYTES)
        assertEquals(120 * 60, VoipRecordingService.MAX_RECORDING_DURATION_SEC)
        assertEquals(1_500L, VoipRecordingService.SILENCE_CHECK_DELAY_MS)
        assertEquals(
            listOf(
                android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                android.media.MediaRecorder.AudioSource.MIC,
                android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
            ),
            VoipRecordingService.AUDIO_SOURCE_PRIORITY
        )
        assertEquals(1, VoipRecordingService.nextFallbackSourceIndex(currentIndex = 0, maxAmplitude = 0))
        assertEquals(2, VoipRecordingService.nextFallbackSourceIndex(currentIndex = 1, maxAmplitude = 0))
        assertNull(VoipRecordingService.nextFallbackSourceIndex(currentIndex = 2, maxAmplitude = 0))
        assertNull(VoipRecordingService.nextFallbackSourceIndex(currentIndex = 0, maxAmplitude = 512))

        // Ghost session where MODE_IN_COMMUNICATION is never entered:
        // 1st MODE_NORMAL check increments nonCommChecks to 1 (no stop yet); 2nd check (>3s) auto-stops immediately
        val ghost1 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = false,
            nonCommChecks = 0,
            elapsedSec = 2
        )
        assertFalse("First MODE_NORMAL check (1.5s) waits before stopping", ghost1.shouldStop)
        assertEquals(1, ghost1.nonCommChecks)
        val ghost2 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = ghost1.sawCommunicationMode,
            nonCommChecks = ghost1.nonCommChecks,
            elapsedSec = 4
        )
        assertTrue("Second consecutive MODE_NORMAL check (>3s) must stop even if sawCommunicationMode == false", ghost2.shouldStop)

        // Native SIM cellular call (MODE_IN_CALL) must immediately stop any WhatsApp recording
        val simTakeover = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_CALL,
            sawCommunicationMode = true,
            nonCommChecks = 0,
            elapsedSec = 10
        )
        assertTrue("MODE_IN_CALL (native SIM call) must stop WhatsApp recording immediately", simTakeover.shouldStop)

        // Disappeared ongoing WhatsApp call notification must stop within >3s even if audioMode reports IN_COMMUNICATION
        val notifGone1 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
            sawCommunicationMode = true,
            nonCommChecks = 0,
            elapsedSec = 10,
            hasActiveCallNotification = false
        )
        val notifGone2 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
            sawCommunicationMode = notifGone1.sawCommunicationMode,
            nonCommChecks = notifGone1.nonCommChecks,
            elapsedSec = 12,
            hasActiveCallNotification = false
        )
        assertFalse(notifGone1.shouldStop)
        assertTrue("Missing ongoing call notification for >3s must stop capture", notifGone2.shouldStop)

        // Active WhatsApp call sets MODE_IN_COMMUNICATION -> sawCommunicationMode = true
        val activeComm = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
            sawCommunicationMode = false,
            nonCommChecks = 0,
            elapsedSec = 4
        )
        assertTrue(activeComm.sawCommunicationMode)
        assertEquals(0, activeComm.nonCommChecks)
        assertFalse(activeComm.shouldStop)

        // Transient 1-poll drop (2s) must not stop immediately
        val firstDrop = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = activeComm.sawCommunicationMode,
            nonCommChecks = activeComm.nonCommChecks,
            elapsedSec = 16
        )
        assertEquals(1, firstDrop.nonCommChecks)
        assertFalse(firstDrop.shouldStop)

        // Audio bouncing back to MODE_IN_COMMUNICATION resets nonCommChecks to 0
        val recovered = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
            sawCommunicationMode = firstDrop.sawCommunicationMode,
            nonCommChecks = firstDrop.nonCommChecks,
            elapsedSec = 18
        )
        assertEquals(0, recovered.nonCommChecks)
        assertFalse(recovered.shouldStop)

        // Two consecutive MODE_NORMAL polls (4s) after sawCommunicationMode == true must auto-stop
        val stopCheck1 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = recovered.sawCommunicationMode,
            nonCommChecks = recovered.nonCommChecks,
            elapsedSec = 20
        )
        val stopCheck2 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = stopCheck1.sawCommunicationMode,
            nonCommChecks = stopCheck1.nonCommChecks,
            elapsedSec = 22
        )
        assertFalse(stopCheck1.shouldStop)
        assertTrue("Second consecutive MODE_NORMAL check must auto-stop capture", stopCheck2.shouldStop)

        // Hard 45-minute safety duration ceiling stops capture even if sawCommunicationMode == false
        val maxDurationStop = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = false,
            nonCommChecks = 0,
            elapsedSec = VoipRecordingService.MAX_RECORDING_DURATION_SEC
        )
        assertTrue("120-minute hard safety ceiling must auto-stop capture", maxDurationStop.shouldStop)
    }

    @Test
    fun `RecordingUploadWorker treats 413 200MB limit as permanent failure and cleans up managed VoIP file`() {
        // Must NEVER match "50"/"200" inside size-limit error strings as transient HTTP 5xx
        assertFalse(
            "413 200MB limit must never be retried as transient",
            RecordingUploadWorker.isTransientFailure(
                statusCode = 413,
                reason = "File size (210763776 bytes) exceeds maximum permitted 200MB limit"
            )
        )
        assertFalse(
            "413 must always be permanent regardless of message text",
            RecordingUploadWorker.isTransientFailure(statusCode = 413, reason = "HTTP 500 text")
        )
        assertFalse(
            "200MB string without status code must never trigger retry",
            RecordingUploadWorker.isTransientFailure(statusCode = null, reason = "File exceeds 200MB limit")
        )

        // Explicit 5xx / network errors remain transient
        assertTrue(RecordingUploadWorker.isTransientFailure(500, "Internal Server Error"))
        assertTrue(RecordingUploadWorker.isTransientFailure(502, "Bad Gateway"))
        assertTrue(RecordingUploadWorker.isTransientFailure(503, "Service Unavailable"))
        assertTrue(RecordingUploadWorker.isTransientFailure(504, "Gateway Timeout"))
        assertTrue(RecordingUploadWorker.isTransientFailure(null, "Read timeout"))

        // Managed oversized file inside filesDir/voip_recordings is deleted; external files are untouched
        val managedOversized = File(voipDir, "WA_oversized.m4a").apply { writeBytes(ByteArray(32)) }
        val externalFile = File(context.cacheDir, "external_keep.m4a").apply { writeBytes(ByteArray(32)) }
        try {
            RecordingUploadWorker.deleteLocalVoipFileIfManaged(context, Uri.fromFile(managedOversized).toString())
            RecordingUploadWorker.deleteLocalVoipFileIfManaged(context, Uri.fromFile(externalFile).toString())

            assertFalse("Managed VoIP file must be deleted on 413 cleanup", managedOversized.exists())
            assertTrue("External file outside voip_recordings must never be deleted", externalFile.exists())
        } finally {
            externalFile.delete()
        }
    }

    @Test
    fun `WhatsAppCallAccessibilityService detects w4b variant end-call and in-call controls while rejecting chat rows`() {
        // Variant viewIds and clickable-parent exact "End" labels match
        assertTrue(
            WhatsAppCallAccessibilityService.matchesEndCallNode(
                viewId = "com.whatsapp.w4b:id/voip_hangup_action",
                text = null,
                contentDesc = null,
                isNodeOrParentClickable = false
            )
        )
        assertTrue(
            WhatsAppCallAccessibilityService.matchesEndCallNode(
                viewId = null,
                text = "End",
                contentDesc = null,
                isNodeOrParentClickable = true
            )
        )
        assertFalse(
            "Exact 'End' inside non-clickable node must not match",
            WhatsAppCallAccessibilityService.matchesEndCallNode(
                viewId = null,
                text = "End",
                contentDesc = null,
                isNodeOrParentClickable = false
            )
        )

        // In-call controls (mute, speaker, bluetooth, audio_route, call_controls, voip_call) match
        assertTrue(
            WhatsAppCallAccessibilityService.matchesInCallControlMarker(
                viewId = "com.whatsapp.w4b:id/footer_speaker_toggle",
                contentDesc = "Speaker",
                isNodeOrParentClickable = true
            )
        )
        assertTrue(
            WhatsAppCallAccessibilityService.matchesInCallControlMarker(
                viewId = "com.whatsapp.w4b:id/call_controls_container",
                contentDesc = null,
                isNodeOrParentClickable = false
            )
        )
        assertFalse(
            "Chat list muted indicator must not trigger in-call detection",
            WhatsAppCallAccessibilityService.matchesInCallControlMarker(
                viewId = "com.whatsapp.w4b:id/conversations_row_mute_indicator",
                contentDesc = "Muted",
                isNodeOrParentClickable = false
            )
        )

        // AccessibilityNodeInfo tree check with Speaker button even without standard end_call_btn ID
        val callControlNode = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "com.whatsapp.w4b:id/audio_route_button"
            contentDescription = "Bluetooth"
            isClickable = true
        }
        val chatTimestampNode = AccessibilityNodeInfo.obtain().apply {
            text = "17:21"
            isClickable = false
        }
        try {
            assertTrue(WhatsAppCallAccessibilityService.hasInCallControlsInTree(callControlNode))
            assertNull(WhatsAppCallAccessibilityService.findEndCallButtonInTree(chatTimestampNode))
            assertFalse(WhatsAppCallAccessibilityService.hasInCallControlsInTree(chatTimestampNode))
        } finally {
            callControlNode.recycle()
            chatTimestampNode.recycle()
        }
    }

    @Test
    fun `VoipCallEnqueueHelper persists INCOMING_TYPE and WhatsAppCallAccessibilityService classifies incoming vs outgoing cues`() = runBlocking {
        // 1. Accessibility direction cue classification
        assertEquals(
            android.provider.CallLog.Calls.INCOMING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Incoming voice call", null)
        )
        assertEquals(
            android.provider.CallLog.Calls.INCOMING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Incoming video call", null)
        )
        assertNull(
            "Generic WhatsApp Business voice call label must NOT force INCOMING_TYPE",
            WhatsAppCallAccessibilityService.classifyCallDirectionText(null, "WhatsApp Business voice call")
        )
        assertNull(
            "Generic WhatsApp voice call label must NOT force INCOMING_TYPE",
            WhatsAppCallAccessibilityService.classifyCallDirectionText("WhatsApp voice call", null)
        )
        assertEquals(
            android.provider.CallLog.Calls.INCOMING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Swipe up to accept", null)
        )
        assertEquals(
            android.provider.CallLog.Calls.INCOMING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Answer", "Decline")
        )
        assertEquals(
            android.provider.CallLog.Calls.OUTGOING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Calling…", null)
        )
        assertEquals(
            android.provider.CallLog.Calls.OUTGOING_TYPE,
            WhatsAppCallAccessibilityService.classifyCallDirectionText("Ringing", null)
        )

        val outgoingBusinessCallingNode = AccessibilityNodeInfo.obtain().apply {
            text = "WhatsApp Business voice call"
            contentDescription = "Calling…"
        }
        val outgoingBusinessRingingNode = AccessibilityNodeInfo.obtain().apply {
            text = "WhatsApp Business voice call"
            contentDescription = "Ringing"
        }
        val incomingExplicitNode = AccessibilityNodeInfo.obtain().apply {
            text = "Incoming voice call"
            contentDescription = "Swipe up to accept"
        }
        val incomingActionNode = AccessibilityNodeInfo.obtain().apply {
            text = "WhatsApp Business voice call"
            contentDescription = "Answer"
        }
        try {
            assertEquals(
                "Outgoing WhatsApp Business call showing Calling must classify as OUTGOING_TYPE",
                android.provider.CallLog.Calls.OUTGOING_TYPE,
                WhatsAppCallAccessibilityService.detectCallDirectionInTree(outgoingBusinessCallingNode)
            )
            assertEquals(
                "Outgoing WhatsApp Business call showing Ringing alongside generic banner must classify as OUTGOING_TYPE",
                android.provider.CallLog.Calls.OUTGOING_TYPE,
                WhatsAppCallAccessibilityService.detectCallDirectionInTree(outgoingBusinessRingingNode)
            )
            assertEquals(
                "Explicit incoming cues must classify as INCOMING_TYPE",
                android.provider.CallLog.Calls.INCOMING_TYPE,
                WhatsAppCallAccessibilityService.detectCallDirectionInTree(incomingExplicitNode)
            )
            assertEquals(
                "Answer/Decline action with generic W4B banner must classify as INCOMING_TYPE",
                android.provider.CallLog.Calls.INCOMING_TYPE,
                WhatsAppCallAccessibilityService.detectCallDirectionInTree(incomingActionNode)
            )
        } finally {
            outgoingBusinessCallingNode.recycle()
            outgoingBusinessRingingNode.recycle()
            incomingExplicitNode.recycle()
            incomingActionNode.recycle()
        }

        // Generic W4B banner must still be filtered out from caller name extraction
        assertTrue(
            "Generic W4B label must not be extracted as caller name",
            WhatsAppCallAccessibilityService.isRejectedCallerText("WhatsApp Business voice call")
        )

        // 2. VoipCallEnqueueHelper persists INCOMING_TYPE when detected
        val audioFile = File(voipDir, "WA_incoming_1732600000000.m4a").apply {
            writeBytes(ByteArray(4096) { 0x55 })
        }
        val enqueued = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+919876500111",
            sourceApp = "com.whatsapp.w4b",
            file = audioFile,
            startTimeMs = 1732600000000L,
            durationSec = 32,
            callType = android.provider.CallLog.Calls.INCOMING_TYPE
        )
        assertTrue("Incoming WhatsApp call must enqueue cleanly", enqueued)

        val expectedCallId = "wa_voip_tenant_wa_01_install_wa_01_1732600000000"
        val savedIncoming = database.callDao().getByClientCallId(expectedCallId)
        assertNotNull(savedIncoming)
        assertEquals(android.provider.CallLog.Calls.INCOMING_TYPE, savedIncoming!!.callType)
        assertEquals("whatsapp_voip", savedIncoming.recordingOrigin)
    }

    @Test
    fun `WhatsAppAccessibilityHelper retains last 12 timestamped diagnostic events`() {
        context.getSharedPreferences("com.leads365.apk.preferences", Context.MODE_PRIVATE)
            .edit()
            .remove("pref_whatsapp_diag_log")
            .commit()

        for (i in 1..15) {
            com.leads365.apk.calls.WhatsAppAccessibilityHelper.appendDiagEvent(context, "Event #$i")
        }

        val events = com.leads365.apk.calls.WhatsAppAccessibilityHelper.getDiagEvents(context)
        assertEquals("Only last 12 diagnostic events must be retained", 12, events.size)
        assertTrue(events.first().endsWith("Event #4"))
        assertTrue(events.last().endsWith("Event #15"))
        assertTrue(
            "Diagnostic entries must begin with HH:mm:ss timestamp",
            Regex("""^\d{2}:\d{2}:\d{2} Event #\d+$""").matches(events.last())
        )
    }

    @Test
    fun `WhatsAppCallAccessibilityService hardens caller extraction against overlay noise and prefers header or phone`() {
        // 1. Known resource ID tokens rank cleanly across com.whatsapp / w4b / generic :id/<token>
        assertEquals(0, WhatsAppCallAccessibilityService.callerIdHintRank("com.whatsapp:id/call_screen_title"))
        assertEquals(0, WhatsAppCallAccessibilityService.callerIdHintRank("com.whatsapp.w4b:id/call_screen_title"))
        assertEquals(1, WhatsAppCallAccessibilityService.callerIdHintRank("com.whatsapp.w4b:id/name"))
        assertEquals(2, WhatsAppCallAccessibilityService.callerIdHintRank("com.clone.whatsapp:id/contact_name"))
        assertEquals(3, WhatsAppCallAccessibilityService.callerIdHintRank("com.whatsapp:id/subtitle"))
        assertEquals(-1, WhatsAppCallAccessibilityService.callerIdHintRank("com.android.systemui:id/battery_percent"))

        // 2. Non-caller UI noise rejection vs real names and phone patterns
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Battery 85%"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Performance mode"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Today 10:30 AM"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Yesterday 245 MB"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Last seen 2h ago"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("Charging rapidly"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("12 KB/s"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("@support_handle"))
        assertTrue(WhatsAppCallAccessibilityService.isRejectedCallerText("A".repeat(46)))

        assertFalse(WhatsAppCallAccessibilityService.isRejectedCallerText("Dr. Gambhir Clinic"))
        assertFalse(WhatsAppCallAccessibilityService.isRejectedCallerText("Ambani Traders"))
        assertTrue(WhatsAppCallAccessibilityService.isValidPhoneCandidate("+91 96936 87418"))
        assertFalse(WhatsAppCallAccessibilityService.isRejectedCallerText("+91 96936 87418"))

        // 3. Fallback skips noise, skips status/timer, prefers upper 45% header TextView
        val noiseCandidates = listOf(
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Battery 85%", -1, false, true, 0, 0),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Today 120 MB", -1, false, true, 0, 1),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("0:42", -1, false, true, 0, 2),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Speaker", -1, false, true, 2, 3),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Ananya Clinic", -1, false, true, 0, 4)
        )
        assertEquals("Ananya Clinic", WhatsAppCallAccessibilityService.selectBestCallerCandidate(noiseCandidates))

        // 4. Phone number candidate beats unrelated non-hinted header TextView
        val phoneOverGenericText = listOf(
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Connected", -1, false, true, 0, 0),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("+91 96936 87418", -1, true, true, 0, 1)
        )
        assertEquals("+91 96936 87418", WhatsAppCallAccessibilityService.selectBestCallerCandidate(phoneOverGenericText))

        // 5. Hinted call_screen_title wins even if subtitle shows status; subtitle with status is skipped
        val hintedCandidates = listOf(
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("End-to-end encrypted", 3, false, true, 0, 0),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Calling", 0, false, true, 0, 1),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Rohan Verma", 2, false, true, 0, 2)
        )
        assertEquals("Rohan Verma", WhatsAppCallAccessibilityService.selectBestCallerCandidate(hintedCandidates))

        // 6. AccessibilityNodeInfo tree smoke check
        val callerNode = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "com.whatsapp.w4b:id/contact_name"
            className = "android.widget.TextView"
            text = "Sharma Hospital"
        }
        try {
            assertEquals(
                "Sharma Hospital",
                WhatsAppCallAccessibilityService.extractCallerIdentifierInTree(callerNode, screenHeightPx = 2400)
            )
        } finally {
            callerNode.recycle()
        }
    }

    @Test
    fun `CallRepositoryImpl clears stale deleted-lead 404 link and retries unlinked with autoCreateLead`() = runBlocking {
        val staleCallId = "wa_voip_tenant_wa_01_install_wa_01_1732611111000"
        val callEntity = com.leads365.apk.database.entity.CallEntity(
            id = staleCallId,
            clientCallId = staleCallId,
            normalizedNumber = "+919876543999",
            rawNumber = "+919876543999",
            callType = android.provider.CallLog.Calls.INCOMING_TYPE,
            startTimeEpochMs = 1732611111000L,
            durationSeconds = 22,
            isLeadCall = true,
            leadId = "stale_deleted_lead_id",
            syncStatus = "PENDING",
            recordingOrigin = "whatsapp_voip",
            tenantId = "tenant_wa_01",
            workspaceId = "ws_wa_01"
        )
        database.callDao().insert(callEntity)

        val capturedRequests = mutableListOf<CallReportRequest>()
        val mockApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                capturedRequests.add(request)
                if (capturedRequests.size == 1) {
                    val body = okhttp3.ResponseBody.create(null, """{"message":"Lead not found"}""")
                    throw retrofit2.HttpException(retrofit2.Response.error<CallReportResponse>(404, body))
                }
                return CallReportResponse(
                    success = true,
                    callId = "srv_call_healed_1",
                    leadId = "srv_lead_recreated_1"
                )
            }
        }

        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = mockApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao(),
            recordingDiscoveryCoordinator = null,
            context = context
        )

        val result = repo.reportCallToBackend(staleCallId)
        assertTrue("404 stale lead should self-heal cleanly", result is AppResult.Success)
        assertEquals("Should retry once after 404", 2, capturedRequests.size)
        assertEquals("stale_deleted_lead_id", capturedRequests[0].leadId)
        assertEquals("", capturedRequests[1].leadId)
        assertEquals(true, capturedRequests[1].autoCreateLead)

        val updatedCall = database.callDao().getByClientCallId(staleCallId)
        assertNotNull(updatedCall)
        assertEquals("SYNCED", updatedCall!!.syncStatus)
        assertEquals("srv_lead_recreated_1", updatedCall.leadId)
    }

    @Test
    fun `outgoing WhatsApp Business VoIP call is never classified, queued, or reported as INCOMING`() = runBlocking {
        // Long chat conversation text must not falsely flip pre-call state to INCOMING
        assertNull(
            "Long chat text mentioning accept/answer must be ignored",
            WhatsAppCallAccessibilityService.classifyCallDirectionText(
                "Please accept this quotation and answer when free",
                null
            )
        )

        // Enqueue unlinked outgoing WhatsApp Business Call (no matching CRM lead)
        val outgoingAudioFile = File(voipDir, "WA_outgoing_w4b_1732622222000.m4a").apply {
            writeBytes(ByteArray(4096) { 0x33 })
        }
        val enqueued = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+917062626212",
            sourceApp = "com.whatsapp.w4b",
            file = outgoingAudioFile,
            startTimeMs = 1732622222000L,
            durationSec = 41,
            callType = android.provider.CallLog.Calls.OUTGOING_TYPE
        )
        assertTrue(enqueued)

        val expectedCallId = "wa_voip_tenant_wa_01_install_wa_01_1732622222000"
        val savedOutgoing = database.callDao().getByClientCallId(expectedCallId)
        assertNotNull(savedOutgoing)
        assertEquals(android.provider.CallLog.Calls.OUTGOING_TYPE, savedOutgoing!!.callType)
        assertEquals("WhatsApp Business Call • +917062626212", savedOutgoing.notes)

        // UI ViewModel must NOT mark unlinked outgoing WhatsApp calls as Unlinked Inbound
        val uiModels = com.leads365.apk.ui.calls.CallsViewModel.mapCallRecords(listOf(savedOutgoing), emptyList())
        assertEquals(1, uiModels.size)
        assertFalse(
            "Unlinked outgoing call must not be labeled Unlinked Inbound",
            uiModels.first().isUnlinkedInbound
        )

        // Backend report must send OUTGOING, call_type=2, and autoCreateLead=null
        val capturedRequests = mutableListOf<CallReportRequest>()
        val mockApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                capturedRequests.add(request)
                return CallReportResponse(
                    success = true,
                    callId = "srv_w4b_out_1",
                    leadId = null,
                    autoLeadCreated = false
                )
            }
        }
        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = mockApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao(),
            recordingDiscoveryCoordinator = null,
            context = context
        )
        val reportResult = repo.reportCallToBackend(expectedCallId)
        assertTrue(reportResult is AppResult.Success)
        assertEquals(1, capturedRequests.size)
        val req = capturedRequests.first()
        assertEquals("OUTGOING", req.callDirection)
        assertEquals(android.provider.CallLog.Calls.OUTGOING_TYPE, req.callType)
        assertNull("Outgoing call must never request auto_create_lead", req.autoCreateLead)
        assertEquals("whatsapp_voip", req.source)
        assertEquals("com.whatsapp.w4b", req.sourceApp)
    }

    @Test
    fun `outgoing WhatsApp VoIP answered call with AutoLeadCaptureConfig creates provisional Outbound Call lead and requests autoCreateLead`() = runBlocking {
        val autoConfig = com.leads365.apk.calls.AutoLeadCaptureConfig(context).apply {
            setAutoLeadCreationEnabled(true, "tenant_wa_01")
            setOutgoingAutoLeadCreationEnabled(true, "tenant_wa_01")
            setMinDurationSeconds(10, "tenant_wa_01")
        }
        val autoEnqueueHelper = VoipCallEnqueueHelper(
            context = context,
            callRepository = callRepository,
            uploadQueueRepository = uploadQueueRepository,
            leadDao = database.leadDao(),
            policyRepository = policyRepository,
            tokenProvider = tokenProvider,
            workManagerScheduler = scheduler,
            phoneNumberNormalizer = PhoneNumberNormalizer("IN"),
            autoLeadCaptureConfig = autoConfig
        )

        val outgoingAudioFile = File(voipDir, "WA_auto_out_1732633333000.m4a").apply {
            writeBytes(ByteArray(4096) { 0x55 })
        }
        val enqueued = autoEnqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+91 98765 55443",
            sourceApp = "com.whatsapp",
            file = outgoingAudioFile,
            startTimeMs = 1732633333000L,
            durationSec = 28,
            callType = android.provider.CallLog.Calls.OUTGOING_TYPE
        )
        assertTrue(enqueued)

        val expectedCallId = "wa_voip_tenant_wa_01_install_wa_01_1732633333000"
        val savedCall = database.callDao().getByClientCallId(expectedCallId)
        assertNotNull(savedCall)
        assertTrue("Expected provisional lead_auto_ ID", savedCall!!.leadId?.startsWith("lead_auto_") == true)
        assertTrue("Call must be linked to provisional lead", savedCall.isLeadCall)

        val savedLead = database.leadDao().getById(savedCall.leadId!!)
        assertNotNull("Provisional Outbound Call lead must be saved locally", savedLead)
        assertEquals("+919876555443", savedLead!!.normalizedNumber)
        assertTrue(savedLead.notes.contains("Outbound Call"))

        val savedTask = database.uploadTaskDao().getByCallId(expectedCallId)
        assertEquals(savedLead.id, savedTask?.leadId)

        val capturedRequests = mutableListOf<CallReportRequest>()
        val mockApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                capturedRequests.add(request)
                return CallReportResponse(
                    success = true,
                    callId = "srv_wa_out_auto_1",
                    leadId = "srv_lead_wa_out_1",
                    autoLeadCreated = true
                )
            }
        }
        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = mockApi,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao(),
            recordingDiscoveryCoordinatorProvider = null,
            context = context,
            directCoordinator = null,
            leadDao = database.leadDao()
        )
        val reportResult = repo.reportCallToBackend(expectedCallId)
        assertTrue(reportResult is AppResult.Success)
        assertEquals(1, capturedRequests.size)
        val req = capturedRequests.first()
        assertEquals(true, req.autoCreateLead)
        assertEquals("whatsapp_voip", req.source)
        assertEquals("OUTGOING", req.callDirection)

        val upgradedTask = database.uploadTaskDao().getByCallId(expectedCallId)
        assertEquals("srv_lead_wa_out_1", upgradedTask?.leadId)
    }

    @Test
    fun `overlapping WhatsApp Business outgoing captures deduplicate to one CallEntity, one UploadTaskEntity, one LeadEntity, and one reportCall`() = runBlocking {
        val autoConfig = com.leads365.apk.calls.AutoLeadCaptureConfig(context).apply {
            setAutoLeadCreationEnabled(true, "tenant_wa_01")
            setOutgoingAutoLeadCreationEnabled(true, "tenant_wa_01")
            setMinDurationSeconds(5, "tenant_wa_01")
        }
        val autoEnqueueHelper = VoipCallEnqueueHelper(
            context = context,
            callRepository = callRepository,
            uploadQueueRepository = uploadQueueRepository,
            leadDao = database.leadDao(),
            policyRepository = policyRepository,
            tokenProvider = tokenProvider,
            workManagerScheduler = scheduler,
            phoneNumberNormalizer = PhoneNumberNormalizer("IN"),
            autoLeadCaptureConfig = autoConfig
        )

        val baseStart = 1732640000000L
        val file1 = File(voipDir, "WA_9509009873_$baseStart.m4a").apply {
            writeBytes(ByteArray(16384) { 0x31 })
        }
        val file2 = File(voipDir, "WA_9509009873_${baseStart + 4000L}.m4a").apply {
            writeBytes(ByteArray(4096) { 0x32 })
        }

        // First capture creates the call, provisional Outbound Call lead, and upload task
        val firstEnqueued = autoEnqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+91 95090 09873",
            sourceApp = "com.whatsapp.w4b",
            file = file1,
            startTimeMs = baseStart,
            durationSec = 29,
            callType = android.provider.CallLog.Calls.OUTGOING_TYPE
        )
        assertTrue("First capture must enqueue cleanly", firstEnqueued)

        // Second overlapping capture for the exact same WhatsApp Business call must be merged & suppressed
        val secondEnqueued = autoEnqueueHelper.enqueueVoipRecording(
            callerIdentifier = "+91 95090 09873",
            sourceApp = "com.whatsapp.w4b",
            file = file2,
            startTimeMs = baseStart + 4000L,
            durationSec = 29,
            callType = android.provider.CallLog.Calls.OUTGOING_TYPE
        )
        assertFalse("Second overlapping capture must merge without creating a duplicate", secondEnqueued)
        assertTrue("Primary larger audio file must be preserved", file1.exists())
        assertFalse("Redundant duplicate audio file must be deleted", file2.exists())

        val allCalls = database.callDao().getRecentCalls(20)
        assertEquals("Exactly ONE CallEntity must exist", 1, allCalls.size)
        val singleCall = allCalls.single()
        assertTrue("Single call must retain Auto-captured Outbound Call note", singleCall.notes?.contains("Auto-captured from answered outgoing call (29s) [Outbound Call]") == true)
        assertTrue("Single call must be linked to provisional lead", singleCall.leadId?.startsWith("lead_auto_") == true)
        assertEquals(file1.name, singleCall.recordingFileName)

        val allLeads = database.leadDao().getAllLeads()
        assertEquals("Exactly ONE provisional LeadEntity must exist", 1, allLeads.size)

        val allTasks = database.uploadTaskDao().getTasksByStatus(UploadTaskEntity.STATE_FILE_FOUND)
        assertEquals("Exactly ONE UploadTaskEntity must exist", 1, allTasks.size)
        assertEquals(singleCall.clientCallId, allTasks.single().callId)
        assertEquals(singleCall.leadId, allTasks.single().leadId)
        assertEquals("WorkManager must only be scheduled once", 1, scheduler.scheduledUploads.size)

        // Sync pending calls to backend: strictly ONE reportCallToBackend request with auto_create_lead = true
        val capturedRequests = mutableListOf<CallReportRequest>()
        val mockApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                capturedRequests.add(request)
                return CallReportResponse(
                    success = true,
                    callId = "srv_wa_dedup_1",
                    leadId = "srv_lead_dedup_1",
                    autoLeadCreated = true
                )
            }
        }
        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = mockApi,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao(),
            recordingDiscoveryCoordinatorProvider = null,
            context = context,
            directCoordinator = null,
            leadDao = database.leadDao()
        )
        val syncResult = repo.syncPendingCallsToBackend()
        assertTrue(syncResult is AppResult.Success)
        assertEquals("Exactly ONE reportCallToBackend request must be sent", 1, capturedRequests.size)
        assertEquals(true, capturedRequests.single().autoCreateLead)
        assertEquals("whatsapp_voip", capturedRequests.single().source)
        assertEquals("com.whatsapp.w4b", capturedRequests.single().sourceApp)
    }

    @Test
    fun `overlapping WhatsApp capture upgrades an earlier unlinked short capture to auto-lead and larger recording without duplicating`() = runBlocking {
        val autoConfig = com.leads365.apk.calls.AutoLeadCaptureConfig(context).apply {
            setAutoLeadCreationEnabled(true, "tenant_wa_01")
            setOutgoingAutoLeadCreationEnabled(true, "tenant_wa_01")
            setMinDurationSeconds(5, "tenant_wa_01")
        }
        val autoEnqueueHelper = VoipCallEnqueueHelper(
            context = context,
            callRepository = callRepository,
            uploadQueueRepository = uploadQueueRepository,
            leadDao = database.leadDao(),
            policyRepository = policyRepository,
            tokenProvider = tokenProvider,
            workManagerScheduler = scheduler,
            phoneNumberNormalizer = PhoneNumberNormalizer("IN"),
            autoLeadCaptureConfig = autoConfig
        )

        val baseStart = 1732650000000L
        val shortFile = File(voipDir, "WA_short_$baseStart.m4a").apply {
            writeBytes(ByteArray(4096) { 0x41 })
        }
        val fullFile = File(voipDir, "WA_full_${baseStart + 3000L}.m4a").apply {
            writeBytes(ByteArray(24576) { 0x42 })
        }

        // First capture stopped at 3s (< minDuration 5s): creates unlinked CallEntity without auto-lead
        assertTrue(
            autoEnqueueHelper.enqueueVoipRecording(
                callerIdentifier = "+91 95090 09873",
                sourceApp = "com.whatsapp.w4b",
                file = shortFile,
                startTimeMs = baseStart,
                durationSec = 3,
                callType = android.provider.CallLog.Calls.OUTGOING_TYPE
            )
        )
        val initialCall = database.callDao().getRecentCalls(10).single()
        assertNull("Short 3s call must initially be unlinked", initialCall.leadId)

        // Second overlapping capture has full 29s and larger audio file -> upgrades single CallEntity & Task
        assertFalse(
            autoEnqueueHelper.enqueueVoipRecording(
                callerIdentifier = "+91 95090 09873",
                sourceApp = "com.whatsapp.w4b",
                file = fullFile,
                startTimeMs = baseStart + 3000L,
                durationSec = 29,
                callType = android.provider.CallLog.Calls.OUTGOING_TYPE
            )
        )

        val allCalls = database.callDao().getRecentCalls(10)
        assertEquals("Still strictly ONE CallEntity after upgrade merge", 1, allCalls.size)
        val merged = allCalls.single()
        assertEquals(29L, merged.durationSeconds)
        assertTrue("Merged call must now be linked to auto-created Outbound Call lead", merged.leadId?.startsWith("lead_auto_") == true)
        assertTrue(merged.notes?.contains("Auto-captured from answered outgoing call (29s) [Outbound Call]") == true)
        assertEquals(fullFile.name, merged.recordingFileName)
        assertFalse("Superseded smaller file must be deleted", shortFile.exists())
        assertTrue("Upgraded larger file must be retained", fullFile.exists())

        val allTasks = database.uploadTaskDao().getTasksByStatus(UploadTaskEntity.STATE_FILE_FOUND)
        assertEquals("Still strictly ONE UploadTaskEntity", 1, allTasks.size)
        assertEquals(merged.clientCallId, allTasks.single().callId)
        assertEquals(merged.leadId, allTasks.single().leadId)
        assertEquals(fullFile.name, allTasks.single().fileName)
    }

    @Test
    fun `WhatsAppCallAccessibilityService and VoipRecordingService suppress rapid duplicate restarts within cooldown`() {
        val stopAt = 1_732_660_000_000L

        assertTrue(
            "Accessibility service must suppress rapid restart for same caller within 6s cooldown",
            WhatsAppCallAccessibilityService.shouldSuppressRestartAfterStop(
                nowMs = stopAt + 1_500L,
                lastStoppedAtMs = stopAt,
                lastStoppedCaller = "+91 95090 09873",
                lastStoppedPackage = "com.whatsapp.w4b",
                candidateCaller = "9509009873",
                candidatePackage = "com.whatsapp.w4b"
            )
        )
        assertFalse(
            "Accessibility service must allow new call after cooldown expires",
            WhatsAppCallAccessibilityService.shouldSuppressRestartAfterStop(
                nowMs = stopAt + 7_000L,
                lastStoppedAtMs = stopAt,
                lastStoppedCaller = "+91 95090 09873",
                lastStoppedPackage = "com.whatsapp.w4b",
                candidateCaller = "+91 95090 09873",
                candidatePackage = "com.whatsapp.w4b"
            )
        )
        assertFalse(
            "Accessibility service must allow immediate call to a different number",
            WhatsAppCallAccessibilityService.shouldSuppressRestartAfterStop(
                nowMs = stopAt + 1_500L,
                lastStoppedAtMs = stopAt,
                lastStoppedCaller = "+91 95090 09873",
                lastStoppedPackage = "com.whatsapp.w4b",
                candidateCaller = "+91 98111 22333",
                candidatePackage = "com.whatsapp.w4b"
            )
        )

        assertTrue(
            "VoipRecordingService must reject duplicate restart within 5s after completion",
            VoipRecordingService.isDuplicateRestartWithinCooldown(
                nowMs = stopAt + 2_000L,
                incomingStartTimeMs = stopAt + 1_800L,
                incomingCaller = "+91 95090 09873",
                incomingSourceApp = "com.whatsapp.w4b",
                lastCompletedStartTimeMs = stopAt - 29_000L,
                lastCompletedEndTimeMs = stopAt,
                lastCompletedCaller = "+91 95090 09873",
                lastCompletedSourceApp = "com.whatsapp.w4b"
            )
        )
        assertFalse(
            "VoipRecordingService must allow genuinely new call after cooldown",
            VoipRecordingService.isDuplicateRestartWithinCooldown(
                nowMs = stopAt + 10_000L,
                incomingStartTimeMs = stopAt + 10_000L,
                incomingCaller = "+91 95090 09873",
                incomingSourceApp = "com.whatsapp.w4b",
                lastCompletedStartTimeMs = stopAt - 29_000L,
                lastCompletedEndTimeMs = stopAt,
                lastCompletedCaller = "+91 95090 09873",
                lastCompletedSourceApp = "com.whatsapp.w4b"
            )
        )
    }

    @Test
    fun `ghost WhatsApp Status UI labels and missing call notification are strictly blocked`() = runBlocking {
        // 1. Strict 2-factor VoIP start gate requires BOTH ongoing call notification AND (MODE_IN_COMMUNICATION or verified in-call UI)
        assertFalse(
            "Must NEVER start without an active ongoing call notification",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = false,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                hasVerifiedInCallUi = true
            )
        )
        assertFalse(
            "Must NEVER start during native SIM call (MODE_IN_CALL)",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = true,
                audioMode = AudioManager.MODE_IN_CALL,
                hasVerifiedInCallUi = true
            )
        )
        assertFalse(
            "Must NEVER start when MODE_NORMAL and no verified in-call screen UI",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = true,
                audioMode = AudioManager.MODE_NORMAL,
                hasVerifiedInCallUi = false
            )
        )
        assertTrue(
            "Must allow genuine call with active notification + MODE_IN_COMMUNICATION",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = true,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                hasVerifiedInCallUi = false
            )
        )
        assertTrue(
            "Must allow genuine call with active notification + verified end_call + timer/chronometer UI",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = true,
                audioMode = AudioManager.MODE_NORMAL,
                hasVerifiedInCallUi = true
            )
        )

        // 2. Strict UI label blacklist rejects all static WhatsApp UI elements
        val blacklisted = listOf(
            "Add status", "My status", "Updates", "Chats", "Calls",
            "Communities", "Search", "Type a message", "Status", "Channels"
        )
        for (label in blacklisted) {
            assertTrue("Expected '$label' to be blacklisted", WhatsAppCallAccessibilityService.isBlacklistedUiLabel(label))
            assertTrue("Expected '$label' to be rejected as caller text", WhatsAppCallAccessibilityService.isRejectedCallerText(label))
        }

        // Even a hinted candidate with blacklisted text must be skipped in favor of a real contact
        val ghostStatusCandidates = listOf(
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Add status", 0, false, true, 0, 0),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("My status", 1, false, true, 0, 1),
            WhatsAppCallAccessibilityService.Companion.CallerTextCandidate("Updates", -1, false, true, 0, 2)
        )
        assertNull("Blacklisted status UI labels must never be chosen as caller", WhatsAppCallAccessibilityService.selectBestCallerCandidate(ghostStatusCandidates))

        // 3. VoipCallEnqueueHelper discards ghost recording if caller is blacklisted
        val ghostFile = File(voipDir, "WA_Add_status_1790000000000.m4a").apply {
            writeBytes(ByteArray(4096) { 0x11 })
        }
        val enqueued = enqueueHelper.enqueueVoipRecording(
            callerIdentifier = "Add status",
            sourceApp = "com.whatsapp.w4b",
            file = ghostFile,
            startTimeMs = 1790000000000L,
            durationSec = 6
        )
        assertFalse("Ghost 'Add status' recording must be rejected", enqueued)
        assertFalse("Ghost temp audio file must be deleted", ghostFile.exists())
    }

    @Test
    fun `native SIM outgoing call is never blocked by overlapping WhatsApp session and resolves remote CRM playback URL`() = runBlocking {
        // Seed an overlapping WhatsApp VoIP call for the same number
        val baseStart = 1791000000000L
        val waFile = File(voipDir, "WA_sim_decouple_$baseStart.m4a").apply {
            writeBytes(ByteArray(4096) { 0x22 })
        }
        assertTrue(
            enqueueHelper.enqueueVoipRecording(
                callerIdentifier = "+919812345678",
                sourceApp = "com.whatsapp.w4b",
                file = waFile,
                startTimeMs = baseStart,
                durationSec = 60,
                callType = android.provider.CallLog.Calls.OUTGOING_TYPE
            )
        )

        // Now process a real native SIM outgoing call during the same window
        val autoConfig = com.leads365.apk.calls.AutoLeadCaptureConfig(context).apply {
            setAutoLeadCreationEnabled(true, "tenant_wa_01")
            setOutgoingAutoLeadCreationEnabled(true, "tenant_wa_01")
            setMinDurationSeconds(5, "tenant_wa_01")
        }
        val normalizerIn = PhoneNumberNormalizer("IN")
        val leadRepo = com.leads365.apk.data.repository.LeadRepositoryImpl(
            leadDao = database.leadDao(),
            leadApiService = object : com.leads365.apk.network.api.LeadApiService {
                override suspend fun syncLeads(sinceTimestampEpochMs: Long?, limit: Int): com.leads365.apk.network.models.LeadSyncResponse =
                    com.leads365.apk.network.models.LeadSyncResponse(success = true)
            },
            context = context,
            normalizer = normalizerIn,
            tokenProvider = tokenProvider
        )
        val simManager = com.leads365.apk.calls.CallProcessingManager(
            leadRepository = leadRepo,
            callRepository = callRepository,
            pendingCallManager = com.leads365.apk.calls.PendingCallManager(context, normalizerIn),
            normalizer = normalizerIn,
            recordingDiscoveryCoordinator = null,
            tokenProvider = tokenProvider,
            autoLeadCaptureConfig = autoConfig
        )

        val simEvent = com.leads365.apk.core.CallEvent(
            id = "900123",
            rawNumber = "+91 98123 45678",
            normalizedNumber = "+919812345678",
            startTimeEpochMs = baseStart + 10_000L,
            endTimeEpochMs = baseStart + 35_000L,
            durationSeconds = 25L,
            direction = com.leads365.apk.core.CallDirection.OUTGOING,
            simId = "sim_slot_1",
            callType = android.provider.CallLog.Calls.OUTGOING_TYPE
        )
        val simResult = simManager.processCallEvent(simEvent)
        assertTrue(
            "Native SIM outgoing call must NEVER be dropped as duplicate of WhatsApp session (got $simResult)",
            simResult is com.leads365.apk.calls.CallProcessingResult.Recorded
        )
        val recordedSim = (simResult as com.leads365.apk.calls.CallProcessingResult.Recorded)
        assertEquals("sim_call", recordedSim.call.recordingOrigin)
        assertTrue("SIM outgoing call must auto-create provisional Outbound Call lead", recordedSim.lead.id.startsWith("lead_auto_"))

        // Verify remote CRM recording URL fallback works when local VoIP file is deleted post-upload
        val uploadedTask = UploadTaskEntity(
            id = "task_remote_1",
            callId = "wa_voip_tenant_wa_01_install_wa_01_$baseStart",
            leadId = recordedSim.lead.id,
            localFileUri = "file:///nonexistent/deleted_voip.m4a",
            fileName = "WA_test.m4a",
            fileSizeBytes = 444416L,
            status = UploadTaskEntity.STATE_UPLOADED,
            tenantId = "tenant_wa_01"
        )
        val uiModel = com.leads365.apk.ui.calls.CallRecordUiModel(
            id = uploadedTask.callId!!,
            call = database.callDao().getByClientCallId(uploadedTask.callId!!),
            uploadTask = uploadedTask,
            hasRecording = true,
            recordingUri = uploadedTask.localFileUri,
            remoteRecordingUrl = null
        )
        val resolvedRemote = com.leads365.apk.ui.calls.CallsViewModel.resolveRemoteRecordingUrl(
            item = uiModel,
            baseUrl = "https://leadmanagementsystem-ji6g.onrender.com/api"
        )
        assertEquals(
            "https://leadmanagementsystem-ji6g.onrender.com/api/calls/wa_voip_tenant_wa_01_install_wa_01_$baseStart/recording",
            resolvedRemote
        )
    }

    private data class ScheduledUpload(
        val taskId: String,
        val fileUri: String,
        val callId: String?
    )

    private class RecordingWorkManagerScheduler(
        context: Context,
        workManager: WorkManager
    ) : WorkManagerScheduler(context, workManager) {
        val scheduledUploads = mutableListOf<ScheduledUpload>()

        override fun scheduleUploadTask(
            taskId: String,
            fileUri: String,
            callId: String?,
            policy: ExistingWorkPolicy
        ) {
            scheduledUploads.add(ScheduledUpload(taskId, fileUri, callId))
        }
    }

    private class FakePolicyRepository : PolicyRepository {
        var paused: Boolean = false
        private val _policyState = MutableStateFlow(CachedPolicy())
        override val policyState: StateFlow<CachedPolicy> = _policyState
        private val _consentAcknowledged = MutableStateFlow(true)
        override val consentAcknowledged: StateFlow<Boolean> = _consentAcknowledged

        override suspend fun syncPolicy(): AppResult<PolicyData> =
            AppResult.Success(PolicyData())

        override suspend fun setPauseSyncState(paused: Boolean): AppResult<Boolean> {
            this.paused = paused
            return AppResult.Success(paused)
        }

        override suspend fun setAutoLeadPolicy(
            enabled: Boolean?,
            minDurationSeconds: Int?,
            tenantId: String?,
            outgoingEnabled: Boolean?
        ): AppResult<AutoLeadPolicyData> = AppResult.Success(AutoLeadPolicyData())

        override fun acknowledgeConsent() {
            _consentAcknowledged.value = true
        }

        override fun isConsentAcknowledged(): Boolean = true
        override fun isRecordingSyncPaused(): Boolean = paused
        override fun isStrictDnrEnforced(): Boolean = true
    }
}
