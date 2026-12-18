package com.leads365.apk.ui.calls

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.CallLog
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.leads365.apk.core.RecordingCandidate
import com.leads365.apk.data.repository.CallRepository
import com.leads365.apk.data.repository.UploadQueueRepository
import com.leads365.apk.database.entity.CallEntity
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.network.auth.TokenProvider
import com.leads365.apk.recordings.MediaStoreRecordingSource
import com.leads365.apk.recordings.SafRecordingSource
import com.leads365.apk.work.RecordingUploadWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URI
import javax.inject.Inject
import javax.inject.Named

enum class CallFilterTab(val label: String) {
    ALL("All Calls"),
    WITH_RECORDINGS("Recordings"),
    LEAD_CALLS("Assigned Leads"),
    UNLINKED("Unlinked Inbound")
}

data class CallRecordUiModel(
    val id: String,
    val call: CallEntity? = null,
    val candidate: RecordingCandidate? = null,
    val uploadTask: UploadTaskEntity? = null,
    val isUnlinkedInbound: Boolean = false,
    val hasRecording: Boolean = false,
    val recordingFileName: String? = null,
    val recordingFileSizeBytes: Long? = null,
    val recordingUri: String? = null,
    val isCandidateOnly: Boolean = false,
    val discoveryState: String = "Matched", // "Matched", "Unmatched", "Inaccessible"
    val isCloudRecording: Boolean = false,
    val recordingOrigin: String = "sim_call",
    val remoteRecordingUrl: String? = null,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null
)

@HiltViewModel
class CallsViewModel @Inject constructor(
    private val callRepository: CallRepository,
    private val uploadQueueRepository: UploadQueueRepository,
    private val safRecordingSource: SafRecordingSource,
    private val mediaStoreRecordingSource: MediaStoreRecordingSource,
    private val okHttpClient: OkHttpClient?,
    private val tokenProvider: TokenProvider?,
    @Named("baseUrl") private val baseUrl: String?,
    @ApplicationContext private val context: Context
) : ViewModel() {

    constructor(
        callRepository: CallRepository,
        uploadQueueRepository: UploadQueueRepository,
        safRecordingSource: SafRecordingSource,
        mediaStoreRecordingSource: MediaStoreRecordingSource,
        context: Context
    ) : this(
        callRepository = callRepository,
        uploadQueueRepository = uploadQueueRepository,
        safRecordingSource = safRecordingSource,
        mediaStoreRecordingSource = mediaStoreRecordingSource,
        okHttpClient = null,
        tokenProvider = null,
        baseUrl = null,
        context = context
    )

    private val _selectedFilter = MutableStateFlow(CallFilterTab.ALL)
    val selectedFilter: StateFlow<CallFilterTab> = _selectedFilter.asStateFlow()

    private val _isRecordingAccessAvailable = MutableStateFlow(
        safRecordingSource.isAccessible() || mediaStoreRecordingSource.isAccessible()
    )
    val isRecordingAccessAvailable: StateFlow<Boolean> = _isRecordingAccessAvailable.asStateFlow()

    private val _isFolderConfigured = MutableStateFlow(
        safRecordingSource.isConfigured()
    )
    val isFolderConfigured: StateFlow<Boolean> = _isFolderConfigured.asStateFlow()

    private val _discoveredCandidates = MutableStateFlow<List<RecordingCandidate>>(emptyList())
    val discoveredCandidates: StateFlow<List<RecordingCandidate>> = _discoveredCandidates.asStateFlow()

    init {
        refreshDiscoveredRecordings()
        viewModelScope.launch {
            safRecordingSource.folderUpdateEvents.collect {
                refreshDiscoveredRecordings()
            }
        }
    }

    fun refreshDiscoveredRecordings(dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO) {
        refreshAccessState()
        viewModelScope.launch(dispatcher) {
            try {
                val safList = if (safRecordingSource.isAccessible()) {
                    safRecordingSource.listDiscoveredRecordings()
                } else emptyList()

                val mediaStoreList = if (mediaStoreRecordingSource.isAccessible()) {
                    mediaStoreRecordingSource.listDiscoveredRecordings()
                } else emptyList()

                val candidates = (safList + mediaStoreList).distinctBy { it.uriString }
                _discoveredCandidates.value = candidates
                refreshAccessState()

                // Reconcile discovered audio files with calls in Room that lack recordings
                try {
                    callRepository.reconcileUnmatchedRecordings(candidates)
                } catch (e: Exception) {
                    Log.w("CallsViewModel", "Error reconciling unmatched recordings: ${e.message}")
                }

                // Sync all pending/queued local calls to CRM backend
                try {
                    callRepository.syncPendingCallsToBackend()
                } catch (e: Exception) {
                    Log.w("CallsViewModel", "Error syncing pending calls to CRM: ${e.message}")
                }

                try {
                    callRepository.syncCallsFromBackend()
                } catch (ignored: Exception) {}
            } catch (e: Exception) {
                Log.w("CallsViewModel", "Error loading discovered recordings: ${e.message}")
            }
        }
    }

    // Combine all calls from Room with all upload tasks from Room
    private val allCallRecords = combine(
        callRepository.getAllCallsFlow(),
        uploadQueueRepository.getAllTasksFlow()
    ) { calls, tasks ->
        mapCallRecords(calls, tasks)
    }

    // Unified call & recording list based on active filter
    val callItems: StateFlow<List<CallRecordUiModel>> = combine(
        allCallRecords,
        _discoveredCandidates,
        _selectedFilter
    ) { callRecords, candidates, filter ->
        filterCallItems(callRecords, candidates, filter)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    val allCount: StateFlow<Int> = allCallRecords.map { it.size }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val recordingsCount: StateFlow<Int> = combine(
        allCallRecords,
        _discoveredCandidates
    ) { calls, candidates ->
        val matchedCount = calls.count { it.hasRecording }
        if (matchedCount > 0) {
            val knownUris = calls.mapNotNull { it.recordingUri }.toSet()
            val unmatchedCount = candidates.count { it.uriString !in knownUris }
            matchedCount + unmatchedCount
        } else {
            candidates.size
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val unlinkedCount: StateFlow<Int> = allCallRecords.map { items -> items.count { it.isUnlinkedInbound } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val leadCount: StateFlow<Int> = allCallRecords.map { items ->
        items.count { it.call != null && it.call.isLeadCall && !it.call.leadId.isNullOrBlank() }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    // Raw calls list
    val calls: StateFlow<List<CallEntity>> = callRepository.getAllCallsFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    fun setFilter(filter: CallFilterTab) {
        _selectedFilter.value = filter
        refreshDiscoveredRecordings()
    }

    fun refreshAccessState() {
        _isRecordingAccessAvailable.value = safRecordingSource.isAccessible() || mediaStoreRecordingSource.isAccessible()
        _isFolderConfigured.value = safRecordingSource.isConfigured()
    }

    suspend fun executeUploadRecording(callId: String) {
        val call = (callRepository.getCallById(callId) as? com.leads365.apk.core.AppResult.Success)?.data
            ?: (callRepository.getByClientCallId(callId) as? com.leads365.apk.core.AppResult.Success)?.data

        val targetCallId = call?.clientCallId ?: call?.id ?: callId

        var task = (uploadQueueRepository.getTaskByCallId(targetCallId) as? com.leads365.apk.core.AppResult.Success)?.data
            ?: (uploadQueueRepository.getTaskByCallId(callId) as? com.leads365.apk.core.AppResult.Success)?.data
            ?: (call?.recordingUri?.let { (uploadQueueRepository.getTaskByLocalFileUri(it) as? com.leads365.apk.core.AppResult.Success)?.data })

        if (task == null && call != null && !call.recordingUri.isNullOrBlank()) {
            val newTask = UploadTaskEntity(
                id = java.util.UUID.randomUUID().toString(),
                callId = targetCallId,
                leadId = call.leadId ?: "unlinked",
                localFileUri = call.recordingUri!!,
                fileName = call.recordingFileName ?: "recording_${System.currentTimeMillis()}.m4a",
                fileSizeBytes = call.recordingFileSizeBytes ?: 0L,
                status = UploadTaskEntity.STATUS_PENDING,
                tenantId = call.tenantId,
                workspaceId = call.workspaceId
            )
            uploadQueueRepository.enqueueTask(newTask)
            task = newTask
        }

        if (task != null) {
            uploadQueueRepository.resetRetryState(task.id, UploadTaskEntity.STATUS_PENDING)
            RecordingUploadWorker.enqueueUniqueUpload(
                context = context,
                taskId = task.id,
                callId = targetCallId,
                policy = androidx.work.ExistingWorkPolicy.REPLACE
            )
        }
    }

    fun uploadRecording(callId: String, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO) {
        viewModelScope.launch(dispatcher) {
            executeUploadRecording(callId)
        }
    }

    suspend fun executeRetryUpload(task: UploadTaskEntity) {
        uploadQueueRepository.resetRetryState(task.id, UploadTaskEntity.STATUS_PENDING)
        RecordingUploadWorker.enqueueUniqueUpload(
            context = context,
            taskId = task.id,
            callId = task.callId,
            policy = androidx.work.ExistingWorkPolicy.REPLACE
        )
    }

    fun retryUpload(task: UploadTaskEntity, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO) {
        viewModelScope.launch(dispatcher) {
            executeRetryUpload(task)
        }
    }

    /**
     * Plays a call recording.
     * - For WhatsApp VoIP calls (`recordingOrigin == "whatsapp_voip"`) when online with a valid
     *   `remoteRecordingUrl`, prefers the backend-normalized remote MP3 (falling back seamlessly
     *   to the local `.m4a` if offline or if remote playback fails).
     * - For normal SIM calls, checks local file existence first and falls back to remote CRM URL.
     */
    fun playCallRecording(item: CallRecordUiModel): Boolean {
        val localCandidateUri = item.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
            if (path.startsWith("file://") || path.startsWith("content://")) path else Uri.fromFile(File(path)).toString()
        } ?: item.recordingUri
        val hasAccessibleLocal = !localCandidateUri.isNullOrBlank() && isLocalAudioAccessible(localCandidateUri)

        val resolvedRemoteUrl = resolveRemoteRecordingUrl(item, baseUrl)
            ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        val isVoipCall = item.recordingOrigin == "whatsapp_voip" ||
            item.call?.recordingOrigin == "whatsapp_voip"

        if (isVoipCall && !resolvedRemoteUrl.isNullOrBlank() && okHttpClient != null && isNetworkOnline()) {
            streamRemoteRecordingWithAuth(
                remoteUrl = resolvedRemoteUrl,
                cacheKey = item.call?.clientCallId ?: item.id,
                workspaceId = item.call?.workspaceId,
                fallbackLocalUri = localCandidateUri.takeIf { hasAccessibleLocal }
            )
            return true
        }

        if (hasAccessibleLocal) {
            return playRecording(localCandidateUri)
        }

        if (!resolvedRemoteUrl.isNullOrBlank()) {
            streamRemoteRecordingWithAuth(
                remoteUrl = resolvedRemoteUrl,
                cacheKey = item.call?.clientCallId ?: item.id,
                workspaceId = item.call?.workspaceId
            )
            return true
        }

        return playRecording(localCandidateUri)
    }

    private fun isNetworkOnline(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    internal fun isLocalAudioAccessible(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return try {
            val rawUri = Uri.parse(uriString)
            when {
                rawUri.scheme.equals("file", ignoreCase = true) || uriString.startsWith("/") -> {
                    val file = resolveLocalFile(uriString, rawUri)
                    file.exists() && file.isFile && file.length() > 0L
                }
                rawUri.scheme.equals("content", ignoreCase = true) -> {
                    context.contentResolver.openAssetFileDescriptor(rawUri, "r")?.use { afd ->
                        afd.length != 0L
                    } ?: false
                }
                rawUri.scheme.equals("http", ignoreCase = true) || rawUri.scheme.equals("https", ignoreCase = true) -> true
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveLocalFile(uriString: String, rawUri: Uri): File {
        val decodedPath = rawUri.path?.takeIf { it.isNotBlank() }
            ?: rawUri.schemeSpecificPart?.removePrefix("//")
            ?: uriString.removePrefix("file://")
        val resolvedPath = decodedPath.replaceFirst(Regex("^/([A-Za-z]:)"), "$1")
        return File(resolvedPath)
    }

    private fun streamRemoteRecordingWithAuth(
        remoteUrl: String,
        cacheKey: String,
        workspaceId: String?,
        fallbackLocalUri: String? = null
    ) {
        val client = okHttpClient
        if (client == null) {
            if (!fallbackLocalUri.isNullOrBlank() && isLocalAudioAccessible(fallbackLocalUri)) {
                playRecording(fallbackLocalUri)
            } else {
                playRecording(remoteUrl)
            }
            return
        }

        val fallbackOrToast: suspend (String) -> Unit = { errorMessage ->
            if (!fallbackLocalUri.isNullOrBlank() && isLocalAudioAccessible(fallbackLocalUri)) {
                Log.w("CallsViewModel", "Remote VoIP recording unavailable ($errorMessage); falling back to local audio.")
                withContext(Dispatchers.Main) {
                    playRecording(fallbackLocalUri)
                }
            } else {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, errorMessage, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9_\\-]"), "_").take(80)
                val cacheDir = File(context.cacheDir, "playback_cache").apply { mkdirs() }
                val existingCached = listOf("mp3", "m4a", "wav", "aac", "amr", "3gp")
                    .map { ext -> File(cacheDir, "$safeKey.$ext") }
                    .firstOrNull { it.exists() && it.length() > 0L }

                if (existingCached != null) {
                    withContext(Dispatchers.Main) {
                        playRecording(Uri.fromFile(existingCached).toString())
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Loading recording from CRM...", android.widget.Toast.LENGTH_SHORT).show()
                }

                val token = tokenProvider?.getAccessToken()?.trim()
                val reqBuilder = Request.Builder()
                    .url(remoteUrl)
                    .get()
                if (!token.isNullOrBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer $token")
                }
                val ws = workspaceId?.trim()?.ifEmpty { null } ?: tokenProvider?.getActiveWorkspaceId()?.trim()?.ifEmpty { null }
                if (!ws.isNullOrBlank()) {
                    reqBuilder.addHeader("X-Workspace-Id", ws)
                }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = response.code
                        Log.w("CallsViewModel", "Remote recording download failed: HTTP $code ($remoteUrl)")
                        fallbackOrToast("Unable to stream recording from CRM (HTTP $code).")
                        return@launch
                    }

                    val body = response.body ?: run {
                        fallbackOrToast("Recording audio stream was empty.")
                        return@launch
                    }

                    val contentType = response.header("Content-Type").orEmpty().lowercase()
                    val ext = when {
                        contentType.contains("mpeg") || contentType.contains("mp3") -> "mp3"
                        contentType.contains("wav") -> "wav"
                        contentType.contains("amr") -> "amr"
                        contentType.contains("3gp") -> "3gp"
                        contentType.contains("aac") -> "aac"
                        else -> "m4a"
                    }
                    val tempFile = File(cacheDir, "$safeKey.$ext.tmp")
                    val targetFile = File(cacheDir, "$safeKey.$ext")

                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 16 * 1024)
                        }
                    }

                    if (!tempFile.exists() || tempFile.length() == 0L) {
                        runCatching { tempFile.delete() }
                        fallbackOrToast("Recording audio stream was empty.")
                        return@launch
                    }

                    if (targetFile.exists()) runCatching { targetFile.delete() }
                    val finalFile = if (tempFile.renameTo(targetFile)) targetFile else tempFile
                    enforcePlaybackCacheLimit(cacheDir)

                    withContext(Dispatchers.Main) {
                        playRecording(Uri.fromFile(finalFile).toString())
                    }
                }
            } catch (e: Exception) {
                Log.e("CallsViewModel", "Failed streaming remote CRM recording ($remoteUrl): ${e.message}", e)
                fallbackOrToast("Unable to load recording from CRM: ${e.message ?: "Network error"}")
            }
        }
    }

    fun playRecording(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return try {
            val rawUri = Uri.parse(uriString)
            val playUri = if (rawUri.scheme.equals("file", ignoreCase = true) || uriString.startsWith("/")) {
                val file = resolveLocalFile(uriString, rawUri)
                if (!file.exists()) {
                    android.widget.Toast.makeText(context, "Audio file not found on device.", android.widget.Toast.LENGTH_SHORT).show()
                    Log.w("CallsViewModel", "Playback aborted: local audio file does not exist (${file.path})")
                    return false
                }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } else {
                rawUri
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(playUri, "audio/*")
                clipData = ClipData.newRawUri("", playUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, "No media player app installed to play audio.", android.widget.Toast.LENGTH_SHORT).show()
            Log.e("CallsViewModel", "No app available to play audio: ${e.message}")
            false
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Unable to play audio: ${e.message ?: "File unreadable"}", android.widget.Toast.LENGTH_SHORT).show()
            Log.e("CallsViewModel", "Failed to launch native audio player: ${e.message}")
            false
        }
    }

    companion object {
        private const val MAX_PLAYBACK_CACHE_FILES = 25
        private const val MAX_PLAYBACK_CACHE_BYTES = 50L * 1024L * 1024L

        internal fun enforcePlaybackCacheLimit(
            cacheDir: File,
            maxFiles: Int = MAX_PLAYBACK_CACHE_FILES,
            maxBytes: Long = MAX_PLAYBACK_CACHE_BYTES
        ) {
            try {
                val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }
                    ?.sortedBy { it.lastModified() }
                    ?.toMutableList()
                    ?: return
                var totalBytes = files.sumOf { it.length() }
                while (files.isNotEmpty() && (files.size > maxFiles || totalBytes > maxBytes)) {
                    val oldest = files.removeAt(0)
                    val len = oldest.length()
                    if (runCatching { oldest.delete() }.getOrDefault(false)) {
                        totalBytes = (totalBytes - len).coerceAtLeast(0L)
                    }
                }
            } catch (_: Exception) {}
        }

        internal fun resolveRemoteRecordingUrl(item: CallRecordUiModel, baseUrl: String?): String? {
            val rawCandidate = item.remoteRecordingUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: run {
                    val isUploaded = item.uploadTask?.status == UploadTaskEntity.STATE_UPLOADED ||
                        item.uploadTask?.status == UploadTaskEntity.STATUS_COMPLETED
                    val callKey = item.call?.clientCallId?.takeIf { it.isNotBlank() }
                        ?: item.call?.id?.takeIf { it.isNotBlank() }
                    if (callKey != null && (isUploaded || (item.hasRecording && item.call?.syncStatus == "SYNCED"))) {
                        "/api/calls/$callKey/recording"
                    } else {
                        null
                    }
                }
                ?: return null

            if (rawCandidate.startsWith("http://", ignoreCase = true) ||
                rawCandidate.startsWith("https://", ignoreCase = true)
            ) {
                return rawCandidate
            }

            val cleanBase = baseUrl?.trim()?.trimEnd('/') ?: return null
            if (cleanBase.isEmpty()) return null

            return try {
                val parsed = URI(cleanBase)
                val origin = buildString {
                    append(parsed.scheme)
                    append("://")
                    append(parsed.host)
                    if (parsed.port != -1) {
                        append(":")
                        append(parsed.port)
                    }
                }
                val path = if (rawCandidate.startsWith("/")) rawCandidate else "/$rawCandidate"
                "$origin$path"
            } catch (_: Exception) {
                val rootBase = cleanBase.removeSuffix("/api")
                val path = if (rawCandidate.startsWith("/")) rawCandidate else "/$rawCandidate"
                "$rootBase$path"
            }
        }

        fun mapCallRecords(calls: List<CallEntity>, tasks: List<UploadTaskEntity>): List<CallRecordUiModel> {
            val taskMapByCallId = tasks.filter { !it.callId.isNullOrBlank() }
                .associateBy { it.callId!! }
            val taskMapByUri = tasks.filter { !it.localFileUri.isNullOrBlank() }
                .associateBy { it.localFileUri }

            return calls.map { call ->
                val task = taskMapByCallId[call.id] 
                    ?: taskMapByCallId[call.clientCallId]
                    ?: (call.recordingUri?.let { taskMapByUri[it] })
                val hasRec = call.hasRecording || task != null || !call.recordingUri.isNullOrBlank()
                val fileName = call.recordingFileName ?: task?.fileName
                val fileSize = call.recordingFileSizeBytes ?: task?.fileSizeBytes
                val uri = call.recordingUri ?: task?.localFileUri
                val isUnlinked = !call.isLeadCall || call.leadId.isNullOrBlank()
                val isInboundCallType = call.callType == CallLog.Calls.INCOMING_TYPE ||
                    call.callType == CallLog.Calls.MISSED_TYPE ||
                    call.callType == CallLog.Calls.REJECTED_TYPE
                val isUnlinkedInbound = isUnlinked && isInboundCallType

                val isCloud = call.recordingOrigin == "ai_receptionist"
                CallRecordUiModel(
                    id = call.id,
                    call = call,
                    uploadTask = task,
                    isUnlinkedInbound = isUnlinkedInbound,
                    hasRecording = hasRec,
                    recordingFileName = fileName,
                    recordingFileSizeBytes = fileSize,
                    recordingUri = uri,
                    isCandidateOnly = false,
                    discoveryState = if (hasRec) "Matched" else "No File Found",
                    isCloudRecording = isCloud,
                    recordingOrigin = call.recordingOrigin,
                    remoteRecordingUrl = call.remoteRecordingUrl,
                    isDownloaded = call.isDownloaded,
                    localFilePath = call.localFilePath
                )
            }
        }

        fun filterCallItems(
            callRecords: List<CallRecordUiModel>,
            candidates: List<RecordingCandidate>,
            filter: CallFilterTab
        ): List<CallRecordUiModel> {
            val knownUris = callRecords.mapNotNull { it.recordingUri }.toSet()
            val knownNames = callRecords.mapNotNull { it.recordingFileName }.toSet()

            val unmatchedCandidates = candidates.filter { c ->
                c.uriString !in knownUris && c.displayName !in knownNames
            }.map { c ->
                CallRecordUiModel(
                    id = "cand_${c.uriString.hashCode()}",
                    call = null,
                    candidate = c,
                    uploadTask = null,
                    isUnlinkedInbound = false,
                    hasRecording = true,
                    recordingFileName = c.displayName,
                    recordingFileSizeBytes = c.sizeBytes,
                    recordingUri = c.uriString,
                    isCandidateOnly = true,
                    discoveryState = if (!c.isReadable) "Inaccessible" else "Unmatched"
                )
            }

            return when (filter) {
                CallFilterTab.ALL -> callRecords
                CallFilterTab.WITH_RECORDINGS -> {
                    val matchedWithAudio = callRecords.filter { it.hasRecording }
                    matchedWithAudio + unmatchedCandidates
                }
                CallFilterTab.LEAD_CALLS -> callRecords.filter {
                    it.call != null && it.call.isLeadCall && !it.call.leadId.isNullOrBlank()
                }
                CallFilterTab.UNLINKED -> callRecords.filter { it.isUnlinkedInbound }
            }
        }
    }
}
