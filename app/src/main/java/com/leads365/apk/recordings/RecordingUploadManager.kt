package com.leads365.apk.recordings

import android.content.Context
import android.net.Uri
import android.util.Log
import com.leads365.apk.core.PrivacyRedactor
import com.leads365.apk.database.entity.UploadTaskEntity
import com.leads365.apk.network.auth.TokenProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

sealed class UploadExecutionResult {
    data class Success(
        val callId: String,
        val recordingUrl: String?,
        val checksum: String,
        val isAlreadyUploaded: Boolean = false
    ) : UploadExecutionResult()

    data class RetryableFailure(
        val statusCode: Int?,
        val reason: String,
        val retryAfterSeconds: Long? = null,
        val isWorkspaceMismatch: Boolean = false
    ) : UploadExecutionResult()

    data class PermanentFailure(
        val statusCode: Int?,
        val reason: String
    ) : UploadExecutionResult()

    data class RejectedByServer(
        val statusCode: Int,
        val reason: String
    ) : UploadExecutionResult()

    data class QuarantinedTenantMismatch(
        val taskTenantId: String?,
        val sessionTenantId: String?,
        val reason: String
    ) : UploadExecutionResult()
}

@Singleton
open class RecordingUploadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val tokenProvider: TokenProvider,
    @Named("baseUrl") private val baseUrl: String
) {

    internal val uploadHttpClient: OkHttpClient by lazy {
        runCatching {
            okHttpClient.newBuilder()
                .connectTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.MINUTES)
                .readTimeout(5, TimeUnit.MINUTES)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }.getOrElse { okHttpClient }
    }

    open fun openStream(uriString: String): InputStream? {
        return try {
            val parsed = Uri.parse(uriString)
            when {
                parsed.scheme.equals("file", ignoreCase = true) -> {
                    val uriFile = runCatching { java.io.File(java.net.URI(uriString)) }.getOrNull()
                    val candidatePaths = listOfNotNull(
                        parsed.path?.takeIf { it.isNotBlank() },
                        parsed.schemeSpecificPart?.removePrefix("//")?.takeIf { it.isNotBlank() },
                        uriString.removePrefix("file://").takeIf { it.isNotBlank() }
                    ).map { it.replaceFirst(Regex("^/([A-Za-z]:)"), "$1") }

                    val file = uriFile?.takeIf { it.exists() }
                        ?: candidatePaths.asSequence().map { java.io.File(it) }.firstOrNull { it.exists() }
                        ?: return null
                    if (file.canRead()) java.io.FileInputStream(file) else null
                }
                parsed.scheme.isNullOrBlank() && uriString.startsWith("/") -> {
                    val file = java.io.File(uriString)
                    if (file.exists() && file.canRead()) java.io.FileInputStream(file) else null
                }
                else -> context.contentResolver.openInputStream(parsed)
            }
        } catch (e: Exception) {
            null
        }
    }

    data class StreamInspection(
        val sha256Hex: String,
        val bytesRead: Long
    )

    fun inspectStream(uriString: String): StreamInspection? {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val stream: InputStream = openStream(uriString) ?: return null
            var totalBytes = 0L
            stream.use {
                val buffer = ByteArray(BUFFER_SIZE)
                var bytesRead: Int
                while (it.read(buffer).also { bytesRead = it } != -1) {
                    md.update(buffer, 0, bytesRead)
                    totalBytes += bytesRead
                }
            }
            val digest = md.digest()
            val hex = digest.joinToString("") { "%02x".format(it) }
            StreamInspection(hex, totalBytes)
        } catch (e: Exception) {
            Log.e(TAG, "Error calculating checksum for $uriString: ${e.message}")
            null
        }
    }

    suspend fun uploadRecording(
        task: UploadTaskEntity,
        onProgress: ((progressPercent: Int, bytesSent: Long, totalBytes: Long) -> Unit)? = null
    ): UploadExecutionResult = withContext(Dispatchers.IO) {
        val callId = task.callId
        if (callId.isNullOrBlank()) {
            return@withContext UploadExecutionResult.PermanentFailure(null, "Missing callId on upload task")
        }

        // 0. Strict tenant isolation check BEFORE touching file streams or network
        val token = tokenProvider.getAccessToken()
        val taskTenantId = task.tenantId?.trim()?.ifEmpty { null }
        val sessionTenantId = tokenProvider.getAgencyAccountId()?.trim()?.ifEmpty { null }
            ?: extractTenantIdFromJwt(token)

        if (taskTenantId != null && (sessionTenantId == null || taskTenantId != sessionTenantId)) {
            Log.w(TAG, "QUARANTINE: Blocking upload for task ${task.id}. taskTenant=$taskTenantId, sessionTenant=$sessionTenantId")
            return@withContext UploadExecutionResult.QuarantinedTenantMismatch(
                taskTenantId = taskTenantId,
                sessionTenantId = sessionTenantId,
                reason = "Tenant mismatch: task belongs to '$taskTenantId', active session is '${sessionTenantId ?: "unauthenticated"}'"
            )
        }
        if (sessionTenantId != null && (taskTenantId == null || taskTenantId != sessionTenantId)) {
            Log.w(TAG, "QUARANTINE: Blocking unbound/mismatched task ${task.id}. taskTenant=$taskTenantId, sessionTenant=$sessionTenantId")
            return@withContext UploadExecutionResult.QuarantinedTenantMismatch(
                taskTenantId = taskTenantId,
                sessionTenantId = sessionTenantId,
                reason = "Tenant isolation blocked upload: task tenant '${taskTenantId ?: "unbound"}' does not match session '$sessionTenantId'"
            )
        }

        // 1. Max File Size Enforcement (200MB upfront check)
        if (task.fileSizeBytes > MAX_FILE_SIZE_BYTES) {
            return@withContext UploadExecutionResult.PermanentFailure(
                413,
                "File size (${task.fileSizeBytes} bytes) exceeds maximum permitted 200MB limit"
            )
        }

        // 2. Inspect stream without loading entire file into memory
        val inspection = inspectStream(task.localFileUri)
            ?: return@withContext UploadExecutionResult.PermanentFailure(null, "Cannot read recording file: ${task.localFileUri}")

        val totalBytes = inspection.bytesRead
        val checksumSha256 = inspection.sha256Hex

        if (totalBytes > MAX_FILE_SIZE_BYTES) {
            return@withContext UploadExecutionResult.PermanentFailure(
                413,
                "File size ($totalBytes bytes) exceeds maximum permitted 200MB limit"
            )
        }

        // 3. MIME type detection & validation
        val resolvedMime = resolveMimeType(task.fileName)
        if (!ALLOWED_MIME_TYPES.contains(resolvedMime)) {
            return@withContext UploadExecutionResult.RejectedByServer(
                415,
                "Unsupported recording MIME type: $resolvedMime. Permitted audio formats: m4a, mp3, aac, amr, wav, 3gp."
            )
        }

        val mediaType = resolvedMime.toMediaTypeOrNull()

        // 4. Construct Streaming RequestBody
        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType? = mediaType
            override fun contentLength(): Long = totalBytes

            override fun writeTo(sink: BufferedSink) {
                val inputStream = openStream(task.localFileUri)
                    ?: throw IOException("Cannot open input stream for: ${task.localFileUri}")

                inputStream.use { stream ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead: Int
                    var uploadedBytes = 0L

                    while (stream.read(buffer).also { bytesRead = it } != -1) {
                        sink.write(buffer, 0, bytesRead)
                        uploadedBytes += bytesRead
                        val progress = if (totalBytes > 0) ((uploadedBytes * 100) / totalBytes).toInt() else 0
                        onProgress?.invoke(progress, uploadedBytes, totalBytes)
                    }
                }
            }
        }

        // 5. Construct URL
        val cleanBaseUrl = baseUrl.trimEnd('/')
        val uploadUrl = if (cleanBaseUrl.endsWith("/api")) {
            "$cleanBaseUrl/calls/$callId/recording"
        } else {
            "$cleanBaseUrl/api/calls/$callId/recording"
        }

        val redactedName = PrivacyRedactor.redactFilename(task.fileName)
        val requestBuilder = Request.Builder()
            .url(uploadUrl)
            .put(streamingBody)
            .addHeader("Content-Type", resolvedMime)
            .addHeader("X-Content-SHA256", checksumSha256)
            .addHeader("X-Audio-SHA256", checksumSha256)
            .addHeader("X-File-Name", redactedName)

        if (!task.workspaceId.isNullOrBlank()) {
            requestBuilder.addHeader("X-Workspace-Id", task.workspaceId)
        }

        if (token.isNullOrBlank()) {
            Log.i(TAG, "Local Recording Test Mode: Server upload disabled because no authenticated session exists.")
            return@withContext UploadExecutionResult.PermanentFailure(
                401,
                "Local Recording Test Mode — server upload unavailable until login"
            )
        }
        requestBuilder.addHeader("Authorization", "Bearer $token")

        // 6. Execute Streaming Upload with long-transfer OkHttp timeouts
        try {
            uploadHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                val code = response.code
                val responseBody = response.body?.string().orEmpty()

                when (code) {
                    200, 201 -> {
                        val isAlreadyUploaded = responseBody.contains("already uploaded", ignoreCase = true)
                        val recordingUrl = try {
                            val json = JSONObject(responseBody)
                            val dataObj = json.optJSONObject("data")
                            listOf(
                                json.optString("recordingUrl", ""),
                                json.optString("remoteRecordingUrl", ""),
                                dataObj?.optString("recordingUrl", "").orEmpty(),
                                dataObj?.optString("remoteRecordingUrl", "").orEmpty()
                            ).firstOrNull { it.isNotBlank() && it != "null" }
                                ?: "/api/calls/$callId/recording"
                        } catch (e: Exception) {
                            "/api/calls/$callId/recording"
                        }
                        UploadExecutionResult.Success(
                            callId = callId,
                            recordingUrl = recordingUrl,
                            checksum = checksumSha256,
                            isAlreadyUploaded = isAlreadyUploaded
                        )
                    }
                    400 -> {
                        val sanitized = extractErrorMessage(responseBody, "Server rejected upload (checksum or bad request)")
                        UploadExecutionResult.RejectedByServer(400, sanitized)
                    }
                    401 -> {
                        UploadExecutionResult.RetryableFailure(401, "Authentication required or revoked device token")
                    }
                    403 -> {
                        val sanitized = extractErrorMessage(responseBody, "Server rejected upload (DNR, cross-tenant or unassigned lead)")
                        UploadExecutionResult.RejectedByServer(403, sanitized)
                    }
                    404 -> {
                        val isWorkspaceMismatch = responseBody.contains("WORKSPACE_NOT_FOUND", ignoreCase = true) ||
                            responseBody.contains("Workspace not found", ignoreCase = true) ||
                            responseBody.contains("does not belong to this organization", ignoreCase = true)
                        val sanitized = extractErrorMessage(responseBody, "Call record not found on server")
                        UploadExecutionResult.RetryableFailure(
                            statusCode = 404,
                            reason = sanitized,
                            isWorkspaceMismatch = isWorkspaceMismatch
                        )
                    }
                    413 -> {
                        UploadExecutionResult.PermanentFailure(413, "File exceeds maximum permitted size (200MB)")
                    }
                    415 -> {
                        UploadExecutionResult.RejectedByServer(415, "Server rejected media type: $resolvedMime")
                    }
                    429 -> {
                        val retryAfterSec = parseRetryAfterSeconds(response.header("Retry-After"))
                            ?: DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS
                        UploadExecutionResult.RetryableFailure(
                            statusCode = 429,
                            reason = "Rate limit hit (HTTP 429). Pausing retries for ${retryAfterSec}s before exponential backoff.",
                            retryAfterSeconds = retryAfterSec
                        )
                    }
                    in 500..599 -> {
                        UploadExecutionResult.RetryableFailure(code, "Server error (HTTP $code). Will retry.")
                    }
                    else -> {
                        val sanitized = extractErrorMessage(responseBody, "Unexpected response from upload server: HTTP $code")
                        UploadExecutionResult.PermanentFailure(code, sanitized)
                    }
                }
            }
        } catch (e: SocketTimeoutException) {
            UploadExecutionResult.RetryableFailure(null, "Connection timed out during streaming upload: ${e.message}")
        } catch (e: IOException) {
            UploadExecutionResult.RetryableFailure(null, "Network I/O failure during streaming upload: ${e.message}")
        } catch (e: Exception) {
            UploadExecutionResult.PermanentFailure(null, "Upload error: ${e.message}")
        }
    }

    internal fun extractTenantIdFromJwt(token: String?): String? {
        if (token.isNullOrBlank()) return null
        return try {
            val parts = token.split(".")
            if (parts.size != 3) return null
            val decodedBytes = android.util.Base64.decode(
                parts[1],
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            )
            val payload = JSONObject(String(decodedBytes, Charsets.UTF_8))
            payload.optString("tenantId", "").trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseRetryAfterSeconds(headerValue: String?): Long? {
        if (headerValue.isNullOrBlank()) return null
        val trimmed = headerValue.trim()
        trimmed.toLongOrNull()?.let { seconds ->
            return seconds.coerceIn(MIN_RATE_LIMIT_COOLDOWN_SECONDS, MAX_RATE_LIMIT_COOLDOWN_SECONDS)
        }
        return try {
            val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            val parsedDate = format.parse(trimmed) ?: return null
            val deltaSeconds = ((parsedDate.time - System.currentTimeMillis()) + 999L) / 1000L
            deltaSeconds.coerceIn(MIN_RATE_LIMIT_COOLDOWN_SECONDS, MAX_RATE_LIMIT_COOLDOWN_SECONDS)
        } catch (_: Exception) {
            null
        }
    }

    internal fun extractErrorMessage(responseBody: String, defaultMessage: String): String {
        return try {
            val json = JSONObject(responseBody)
            val err = json.optString("error", "").ifBlank { json.optString("message", "") }
            if (err.isNotBlank()) err else defaultMessage
        } catch (e: Exception) {
            defaultMessage
        }
    }

    fun resolveMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".m4a") -> "audio/m4a"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".amr") -> "audio/amr"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".3gp") || lower.endsWith(".3gpp") -> "audio/3gpp"
            else -> "audio/m4a"
        }
    }

    companion object {
        private const val TAG = "RecordingUploadManager"
        private const val BUFFER_SIZE = 65_536
        const val MAX_FILE_SIZE_BYTES = 200L * 1024L * 1024L // 200MB

        internal const val UPLOAD_CONNECT_TIMEOUT_SEC = 45L
        internal const val UPLOAD_WRITE_TIMEOUT_MIN = 5L
        internal const val UPLOAD_READ_TIMEOUT_MIN = 5L
        const val DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS = 60L
        internal const val MIN_RATE_LIMIT_COOLDOWN_SECONDS = 15L
        internal const val MAX_RATE_LIMIT_COOLDOWN_SECONDS = 900L

        val ALLOWED_MIME_TYPES = setOf(
            "audio/m4a",
            "audio/mp4",
            "audio/aac",
            "audio/mpeg",
            "audio/mp3",
            "audio/amr",
            "audio/3gpp",
            "audio/wav",
            "audio/ogg",
            "audio/x-m4a"
        )
    }
}
