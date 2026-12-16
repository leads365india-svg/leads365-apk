package com.leads365.apk

import android.app.Notification
import android.content.Context
import android.media.AudioManager
import android.provider.CallLog
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.leads365.apk.calls.AutoLeadCaptureConfig
import com.leads365.apk.calls.CallProcessingManager
import com.leads365.apk.calls.CallProcessingResult
import com.leads365.apk.calls.PendingCallManager
import com.leads365.apk.calls.WhatsAppCallAccessibilityService
import com.leads365.apk.calls.WhatsAppCallNotificationListener
import com.leads365.apk.core.AppResult
import com.leads365.apk.core.CallDirection
import com.leads365.apk.core.CallEvent
import com.leads365.apk.core.PhoneNumberNormalizer
import com.leads365.apk.core.PrivacyRedactor
import com.leads365.apk.data.repository.CallRepositoryImpl
import com.leads365.apk.data.repository.LeadRepositoryImpl
import com.leads365.apk.data.repository.UploadQueueRepositoryImpl
import com.leads365.apk.database.Leads365Database
import com.leads365.apk.database.entity.CallEntity
import com.leads365.apk.database.entity.FollowUpEntity
import com.leads365.apk.database.entity.LeadEntity
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.network.api.CallApiService
import com.leads365.apk.network.api.LeadApiService
import com.leads365.apk.network.auth.AccessTokenInterceptor
import com.leads365.apk.network.auth.InMemoryTokenProvider
import com.leads365.apk.network.auth.TokenAuthenticator
import com.leads365.apk.network.models.CallDto
import com.leads365.apk.network.models.CallListResponse
import com.leads365.apk.network.models.CallReportRequest
import com.leads365.apk.network.models.CallReportResponse
import com.leads365.apk.network.models.LeadSyncResponse
import com.leads365.apk.recordings.VoipRecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class Phase2HardeningVerificationTest {

    private lateinit var context: Context
    private lateinit var database: Leads365Database
    private lateinit var tokenProvider: InMemoryTokenProvider

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, Leads365Database::class.java)
            .allowMainThreadQueries()
            .build()
        tokenProvider = InMemoryTokenProvider(
            accessToken = "tok_access",
            refreshToken = "tok_refresh",
            deviceIdOrInstallId = "install_p2",
            agencyAccountId = "tenant_p2",
            activeWorkspaceId = "ws_p2"
        )
        WhatsAppCallNotificationListener.resetForTesting()
    }

    @After
    fun tearDown() {
        WhatsAppCallNotificationListener.resetForTesting()
        database.close()
    }

    // ── Group A: C-08 Mutex & Upload Deduplication, H-08 Withheld Numbers, H-09 No Rejection Poisoning ──

    @Test
    fun `C-08 CallProcessingManager Mutex serializes concurrent SIM call events cleanly`() = runBlocking {
        val lead = LeadEntity(
            id = "lead_mutex_1",
            name = "Concurrent Lead",
            rawNumber = "+919876500001",
            normalizedNumber = "+919876500001",
            tenantId = "tenant_p2",
            workspaceId = "ws_p2"
        )
        database.leadDao().insert(lead)

        val fakeApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse = CallReportResponse(success = true)
        }
        val callRepo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = fakeApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao()
        )
        val fakeLeadApi = object : LeadApiService {
            override suspend fun syncLeads(sinceTimestampEpochMs: Long?, limit: Int): LeadSyncResponse =
                LeadSyncResponse(success = true)
        }
        val leadRepo = LeadRepositoryImpl(
            leadDao = database.leadDao(),
            leadApiService = fakeLeadApi,
            context = context,
            normalizer = PhoneNumberNormalizer("IN"),
            tokenProvider = tokenProvider
        )
        val manager = CallProcessingManager(
            leadRepository = leadRepo,
            callRepository = callRepo,
            pendingCallManager = PendingCallManager(context, PhoneNumberNormalizer("IN")),
            normalizer = PhoneNumberNormalizer("IN"),
            recordingDiscoveryCoordinator = null,
            tokenProvider = tokenProvider
        )

        val ev = CallEvent(
            id = "9001",
            rawNumber = "+919876500001",
            normalizedNumber = "+919876500001",
            startTimeEpochMs = 1_740_000_000_000L,
            endTimeEpochMs = 1_740_000_030_000L,
            durationSeconds = 30L,
            direction = CallDirection.OUTGOING,
            callType = CallLog.Calls.OUTGOING_TYPE
        )

        val results = listOf(
            async(Dispatchers.Default) { manager.processCallEvent(ev) },
            async(Dispatchers.Default) { manager.processCallEvent(ev) }
        ).awaitAll()

        assertEquals(1, results.count { it is CallProcessingResult.Recorded })
        assertEquals(1, results.count { it is CallProcessingResult.DuplicateIgnored })
        assertEquals(1, database.callDao().count())
    }

    @Test
    fun `C-08 UploadQueueRepositoryImpl prevents duplicate UploadTaskEntity per callId`() = runBlocking {
        val repo = UploadQueueRepositoryImpl(database.uploadTaskDao(), Dispatchers.Unconfined)
        val task1 = UploadTaskEntity(
            id = "task_dup_1",
            callId = "call_same_01",
            leadId = "lead_1",
            localFileUri = "file:///tmp/a.m4a",
            fileName = "a.m4a",
            fileSizeBytes = 1024,
            status = UploadTaskEntity.STATE_FILE_FOUND,
            tenantId = "tenant_p2"
        )
        val task2 = task1.copy(id = "task_dup_2")

        repo.enqueueTask(task1)
        repo.enqueueTask(task2)

        val all = database.uploadTaskDao().getAllTasksFlow().first()
        assertEquals("Only one active upload task must exist per callId", 1, all.size)
        assertEquals("task_dup_1", all.single().id)
    }

    @Test
    fun `H-08 PhoneNumberNormalizer rejects withheld and short numbers cleanly`() {
        val normalizer = PhoneNumberNormalizer("IN")
        assertNull("-1 must not normalize to +1", normalizer.normalizeToE164("-1"))
        assertNull("-2 must not normalize to +2", normalizer.normalizeToE164("-2"))
        assertNull("-3 must not normalize to +3", normalizer.normalizeToE164("-3"))
        assertNull("Short <5-digit string must return null", normalizer.normalizeToE164("1234"))
        assertEquals("+919876543210", normalizer.normalizeToE164("9876543210"))
    }

    @Test
    fun `H-09 RejectedNotALead does not poison deduplication cache for newly assigned leads`() = runBlocking {
        val fakeApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse = CallReportResponse(success = true)
        }
        val callRepo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = fakeApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao()
        )
        val fakeLeadApi = object : LeadApiService {
            override suspend fun syncLeads(sinceTimestampEpochMs: Long?, limit: Int): LeadSyncResponse =
                LeadSyncResponse(success = true)
        }
        val leadRepo = LeadRepositoryImpl(
            leadDao = database.leadDao(),
            leadApiService = fakeLeadApi,
            context = context,
            normalizer = PhoneNumberNormalizer("IN"),
            tokenProvider = tokenProvider
        )
        val autoCfg = AutoLeadCaptureConfig(context, tokenProvider).apply {
            setAutoLeadCreationEnabled(false, "tenant_p2")
        }
        val manager = CallProcessingManager(
            leadRepository = leadRepo,
            callRepository = callRepo,
            pendingCallManager = PendingCallManager(context, PhoneNumberNormalizer("IN")),
            normalizer = PhoneNumberNormalizer("IN"),
            recordingDiscoveryCoordinator = null,
            tokenProvider = tokenProvider,
            autoLeadCaptureConfig = autoCfg
        )

        val ev = CallEvent(
            id = "9055",
            rawNumber = "+919811199999",
            normalizedNumber = "+919811199999",
            startTimeEpochMs = 1_740_000_100_000L,
            endTimeEpochMs = 1_740_000_120_000L,
            durationSeconds = 20L,
            direction = CallDirection.OUTGOING,
            callType = CallLog.Calls.OUTGOING_TYPE
        )

        // First attempt before lead sync -> RejectedNotALead
        val first = manager.processCallEvent(ev)
        assertTrue(first is CallProcessingResult.RejectedNotALead)

        // Newly assigned lead arrives in Room
        database.leadDao().insert(
            LeadEntity(
                id = "lead_new_9055",
                name = "Newly Assigned",
                rawNumber = "+919811199999",
                normalizedNumber = "+919811199999",
                tenantId = "tenant_p2"
            )
        )

        // Second attempt must SUCCEED (not DuplicateIgnored from poisoned cache)
        val second = manager.processCallEvent(ev)
        assertTrue("Call must be recorded once lead is synced, got $second", second is CallProcessingResult.Recorded)
    }

    // ── Group B: C-10, C-11, C-12, H-11, H-12 WhatsApp VoIP ──

    @Test
    fun `C-10 C-11 ghost Status Add status rejected while OEM MODE_NORMAL with active notif or UI survives past 3s`() {
        // Ghost Status screen must remain strictly blocked
        assertTrue(WhatsAppCallAccessibilityService.isBlacklistedUiLabel("Add status"))
        assertFalse(
            "Static screen without notif or MODE_IN_COMMUNICATION must never start",
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = false,
                audioMode = AudioManager.MODE_NORMAL,
                hasVerifiedInCallUi = true,
                isNotificationListenerConnected = false
            )
        )
        // Fallback 2-factor start when Notification Access not granted: verified UI + MODE_IN_COMMUNICATION
        assertTrue(
            WhatsAppCallAccessibilityService.shouldStartVoipCall(
                hasActiveCallNotification = false,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                hasVerifiedInCallUi = true,
                isNotificationListenerConnected = false
            )
        )

        // OEM device keeps MODE_NORMAL throughout a real call while authoritative notification is active
        val t1 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = false,
            nonCommChecks = 0,
            elapsedSec = 2,
            hasActiveCallNotification = true,
            hasVerifiedInCallUi = false,
            isNotificationListenerAuthoritative = true
        )
        val t2 = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_NORMAL,
            sawCommunicationMode = t1.sawCommunicationMode,
            nonCommChecks = t1.nonCommChecks,
            elapsedSec = 4,
            hasActiveCallNotification = true,
            hasVerifiedInCallUi = false,
            isNotificationListenerAuthoritative = true
        )
        assertFalse("OEM MODE_NORMAL with active call notification must NOT be killed at 3s", t2.shouldStop)

        // Native SIM takeover (MODE_IN_CALL) must still stop immediately
        val simTakeover = VoipRecordingService.evaluateWatchdogSample(
            audioMode = AudioManager.MODE_IN_CALL,
            sawCommunicationMode = false,
            nonCommChecks = 0,
            elapsedSec = 5,
            hasActiveCallNotification = true,
            hasVerifiedInCallUi = true,
            isNotificationListenerAuthoritative = true
        )
        assertTrue("MODE_IN_CALL must immediately stop VoIP recording", simTakeover.shouldStop)

        // Accessibility fallback notification (>2 min) remains active when activeCallVerified = true
        val notif = NotificationCompat.Builder(context, "test")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentTitle("Rahul Sharma")
            .setContentText("Ongoing voice call")
            .build()
        val t0 = 1_740_000_000_000L
        assertTrue(WhatsAppCallNotificationListener.recordAccessibilityCallNotification("com.whatsapp", notif, nowMs = t0))
        assertTrue(
            "Fallback notification must not hard-expire at >2min while verified call is active",
            WhatsAppCallNotificationListener.hasActiveCallNotification(
                pkg = "com.whatsapp",
                nowMs = t0 + 180_000L,
                activeCallVerified = true
            )
        )
    }

    @Test
    fun `C-12 H-11 H-12 WhatsApp contact names preserved, mid-call chat switch ignored, incoming heads-up detected`() {
        // C-12: Contact names never masked to ****
        assertEquals("Rahul Sharma", PrivacyRedactor.redactPhoneNumber("Rahul Sharma"))
        assertEquals("Asha", PrivacyRedactor.redactPhoneNumber("Asha"))
        assertTrue(PrivacyRedactor.redactPhoneNumber("+919876543210").contains("****"))

        // H-11: Mid-call chat switch does not overwrite resolved caller
        assertEquals(
            "Rahul Sharma",
            WhatsAppCallAccessibilityService.resolveMidCallCallerUpdate(
                currentCaller = "Rahul Sharma",
                notifCaller = "Rahul Sharma",
                rawUiCaller = "Other Chat Contact",
                hasVerifiedCallUi = false
            )
        )
        // Placeholder caller IS refined from notification title
        assertEquals(
            "Rahul Sharma",
            WhatsAppCallAccessibilityService.resolveMidCallCallerUpdate(
                currentCaller = "WhatsApp Contact",
                notifCaller = "Rahul Sharma",
                rawUiCaller = "Add status",
                hasVerifiedCallUi = false
            )
        )

        // H-12: Incoming heads-up notification detected as INCOMING_TYPE
        val incomingNotif = NotificationCompat.Builder(context, "test")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentTitle("Priya Verma")
            .setContentText("Incoming voice call")
            .addAction(0, "Answer", null)
            .addAction(0, "Decline", null)
            .build()
        assertEquals(
            CallLog.Calls.INCOMING_TYPE,
            WhatsAppCallNotificationListener.extractCallDirectionFromNotification(incomingNotif)
        )
    }

    // ── Group C: C-16, C-17, H-13, H-14 Sync Integrity, DEFERRED_IDENTITY, Timeout Auth & Room ──

    @Test
    fun `C-16 syncCallsFromBackend preserves local PENDING edits instead of overwriting with server defaults`() = runBlocking {
        val localCall = CallEntity(
            id = "call_tenant_p2_install_p2_100",
            clientCallId = "call_tenant_p2_install_p2_100",
            normalizedNumber = "+919876543210",
            rawNumber = "+919876543210",
            callType = CallLog.Calls.OUTGOING_TYPE,
            startTimeEpochMs = 1_740_000_500_000L,
            durationSeconds = 42L,
            callOutcome = "Interested",
            notes = "Offline note: send quote tomorrow",
            nextFollowUpEpochMs = 1_740_086_400_000L,
            syncStatus = "PENDING",
            localFilePath = "/data/local/rec.m4a",
            tenantId = "tenant_p2",
            workspaceId = "ws_p2"
        )
        database.callDao().insert(localCall)

        val serverApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse = CallReportResponse(success = true)
            override suspend fun getCalls(): CallListResponse {
                return CallListResponse(
                    success = true,
                    data = listOf(
                        CallDto(
                            id = "mongo_100",
                            clientCallId = "call_tenant_p2_install_p2_100",
                            phoneNumber = "+919876543210",
                            callDirection = "OUTGOING",
                            startTimeMs = 1_740_000_500_000L,
                            durationSeconds = 42L,
                            callOutcome = "Connected",
                            notes = "",
                            tenantId = "tenant_p2",
                            workspaceId = "ws_p2"
                        )
                    )
                )
            }
        }
        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = serverApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao()
        )

        val syncRes = repo.syncCallsFromBackend()
        assertTrue(syncRes is AppResult.Success)

        val after = database.callDao().getByClientCallId("call_tenant_p2_install_p2_100")!!
        assertEquals("PENDING", after.syncStatus)
        assertEquals("Interested", after.callOutcome)
        assertEquals("Offline note: send quote tomorrow", after.notes)
        assertEquals(1_740_086_400_000L, after.nextFollowUpEpochMs)
        assertEquals("/data/local/rec.m4a", after.localFilePath)
    }

    @Test
    fun `C-17 DEFERRED_IDENTITY upgrade remaps upload_tasks callId and H-13 keeps 503 PENDING while 400 becomes FAILED_PERMANENT`() = runBlocking {
        val deferredCall = CallEntity(
            id = "local_pending_call_555",
            clientCallId = "local_pending_call_555",
            normalizedNumber = "+919876543210",
            rawNumber = "+919876543210",
            callType = CallLog.Calls.OUTGOING_TYPE,
            startTimeEpochMs = 1_740_000_600_000L,
            durationSeconds = 25L,
            syncStatus = "DEFERRED_IDENTITY",
            tenantId = "tenant_p2",
            workspaceId = "ws_p2"
        )
        database.callDao().insert(deferredCall)
        database.uploadTaskDao().insert(
            UploadTaskEntity(
                id = "task_def_555",
                callId = "local_pending_call_555",
                leadId = "lead_1",
                localFileUri = "file:///tmp/def.m4a",
                fileName = "def.m4a",
                fileSizeBytes = 2048,
                status = UploadTaskEntity.STATE_FILE_FOUND,
                tenantId = "tenant_p2"
            )
        )

        var nextHttpCode = 503
        val flakyApi = object : CallApiService {
            override suspend fun reportCall(request: CallReportRequest): CallReportResponse {
                throw HttpException(
                    Response.error<CallReportResponse>(
                        nextHttpCode,
                        """{"error":"err"}""".toResponseBody("application/json".toMediaType())
                    )
                )
            }
        }
        val repo = CallRepositoryImpl(
            callDao = database.callDao(),
            callApiService = flakyApi,
            dispatcher = Dispatchers.Unconfined,
            tokenProvider = tokenProvider,
            uploadTaskDao = database.uploadTaskDao()
        )

        // 503 Service Unavailable -> upgrades DEFERRED_IDENTITY callId + remaps upload_tasks.callId + stays PENDING
        val res503 = repo.reportCallToBackend("local_pending_call_555")
        assertTrue(res503 is AppResult.Failure)

        val expectedCanonical = "call_tenant_p2_install_p2_555"
        val updatedCall = database.callDao().getById("local_pending_call_555")!!
        assertEquals(expectedCanonical, updatedCall.clientCallId)
        assertEquals("503 cold-start must keep syncStatus=PENDING", "PENDING", updatedCall.syncStatus)

        val remappedTask = database.uploadTaskDao().getById("task_def_555")!!
        assertEquals("upload_tasks.callId must be remapped to canonical clientCallId", expectedCanonical, remappedTask.callId)

        // 400 Bad Request -> permanent validation error -> FAILED_PERMANENT
        nextHttpCode = 400
        val res400 = repo.reportCallToBackend(expectedCanonical)
        assertTrue(res400 is AppResult.Failure)
        val after400 = database.callDao().getById("local_pending_call_555")!!
        assertEquals("FAILED_PERMANENT", after400.syncStatus)
    }

    @Test
    fun `H-13 TokenAuthenticator does NOT clear tokens on SocketTimeoutException`() {
        val mockServer = MockWebServer()
        mockServer.start()
        try {
            val provider = InMemoryTokenProvider(
                accessToken = "stale_access",
                refreshToken = "valid_refresh"
            )
            val authFailedCalled = AtomicBoolean(false)

            val authenticator = TokenAuthenticator(
                tokenProvider = provider,
                tokenRefresher = {
                    throw SocketTimeoutException("Render cold start timeout")
                },
                onAuthFailed = { authFailedCalled.set(true) }
            )

            val client = OkHttpClient.Builder()
                .addInterceptor(AccessTokenInterceptor(provider))
                .authenticator(authenticator)
                .build()

            mockServer.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"expired"}"""))
            val resp = client.newCall(Request.Builder().url(mockServer.url("/api/leads")).build()).execute()
            assertEquals(401, resp.code)

            assertFalse("onAuthFailed must NOT fire on SocketTimeoutException", authFailedCalled.get())
            assertEquals("Access token must be preserved on timeout", "stale_access", provider.getAccessToken())
            assertEquals("Refresh token must be preserved on timeout", "valid_refresh", provider.getRefreshToken())
        } finally {
            mockServer.shutdown()
        }
    }

    @Test
    fun `H-14 clearCompleted deletes both COMPLETED and UPLOADED tasks and FollowUpEntity scopes by tenantId`() = runBlocking {
        database.uploadTaskDao().insert(
            UploadTaskEntity("t_comp", "c1", null, "file:///1.m4a", "1.m4a", 100, status = UploadTaskEntity.STATUS_COMPLETED, tenantId = "tenant_p2")
        )
        database.uploadTaskDao().insert(
            UploadTaskEntity("t_upl", "c2", null, "file:///2.m4a", "2.m4a", 100, status = UploadTaskEntity.STATE_UPLOADED, tenantId = "tenant_p2")
        )
        database.uploadTaskDao().insert(
            UploadTaskEntity("t_pend", "c3", null, "file:///3.m4a", "3.m4a", 100, status = UploadTaskEntity.STATUS_PENDING, tenantId = "tenant_p2")
        )

        database.uploadTaskDao().clearCompleted()
        val remaining = database.uploadTaskDao().getAllTasksFlow().first()
        assertEquals(1, remaining.size)
        assertEquals("t_pend", remaining.single().id)

        // FollowUpEntity.tenantId scoping
        database.followUpDao().insert(
            FollowUpEntity(id = "fu_a", title = "Tenant A", scheduledAtEpochMs = 1000L, tenantId = "tenant_a")
        )
        database.followUpDao().insert(
            FollowUpEntity(id = "fu_b", title = "Tenant B", scheduledAtEpochMs = 2000L, tenantId = "tenant_b")
        )
        val tenantAFollowUps = database.followUpDao().getAllFollowUpsForTenantFlow("tenant_a").first()
        assertEquals(1, tenantAFollowUps.size)
        assertEquals("fu_a", tenantAFollowUps.single().id)
    }
}
