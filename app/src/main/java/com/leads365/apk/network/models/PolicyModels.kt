package com.leads365.apk.network.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PolicyData(
    @SerialName("agency_id") val agencyId: String = "default_agency",
    @SerialName("agency_name") val agencyName: String = "Leads365 Agency",
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    val workspaces: List<WorkspaceDto>? = null,
    @SerialName("require_consent_reminder") val requireConsentReminder: Boolean = true,
    @SerialName("consent_notice_text") val consentNoticeText: String = "",
    @SerialName("allow_recording_pause") val allowRecordingPause: Boolean = true,
    @SerialName("recording_sync_paused") val recordingSyncPaused: Boolean = false,
    @SerialName("enforce_strict_dnr") val enforceStrictDnr: Boolean = true,
    @SerialName("auto_lead_capture_enabled") val autoLeadCaptureEnabled: Boolean = true,
    @SerialName("auto_lead_capture_outgoing_enabled") val autoLeadCaptureOutgoingEnabled: Boolean = true,
    @SerialName("auto_lead_min_duration_seconds") val autoLeadMinDurationSeconds: Int = 10,
    @SerialName("server_time") val serverTime: Long = System.currentTimeMillis()
)

@Serializable
data class PolicyResponse(
    val success: Boolean = true,
    val data: PolicyData? = null,
    val error: String? = null
)

@Serializable
data class PauseSyncRequest(
    val paused: Boolean
)

@Serializable
data class PauseSyncResponse(
    val success: Boolean = true,
    val message: String? = null,
    @SerialName("recording_sync_paused") val recordingSyncPaused: Boolean = false,
    val error: String? = null
)

@Serializable
data class AutoLeadPolicyRequest(
    val enabled: Boolean? = null,
    @SerialName("outgoing_enabled") val outgoingEnabled: Boolean? = null,
    @SerialName("min_duration_seconds") val minDurationSeconds: Int? = null
)

@Serializable
data class AutoLeadPolicyData(
    @SerialName("auto_lead_capture_enabled") val autoLeadCaptureEnabled: Boolean = true,
    @SerialName("auto_lead_capture_outgoing_enabled") val autoLeadCaptureOutgoingEnabled: Boolean = true,
    @SerialName("auto_lead_min_duration_seconds") val autoLeadMinDurationSeconds: Int = 10
)

@Serializable
data class AutoLeadPolicyResponse(
    val success: Boolean = true,
    val message: String? = null,
    val data: AutoLeadPolicyData? = null,
    val error: String? = null
)
