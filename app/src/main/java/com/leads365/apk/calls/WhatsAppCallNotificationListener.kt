package com.leads365.apk.calls

import android.app.Notification
import android.os.Build
import android.provider.CallLog
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Monitors active system notifications from WhatsApp and WhatsApp Business to verify
 * genuine ongoing VoIP calls (`Notification.CATEGORY_CALL` or ongoing call notifications
 * with hangup/end-call actions).
 *
 * Also exposes a shared static verifier used by [WhatsAppCallAccessibilityService] when
 * processing `TYPE_NOTIFICATION_STATE_CHANGED` parcelable notifications as a fallback
 * before optional Notification Access is granted.
 */
class WhatsAppCallNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isListenerConnected = true
        refreshActiveCallNotifications()
        Log.i(TAG, "WhatsAppCallNotificationListener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isListenerConnected = false
        liveListenerCallNotifications.clear()
        Log.i(TAG, "WhatsAppCallNotificationListener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg !in TARGET_PACKAGES) return

        val notification = sbn.notification ?: return
        if (isOngoingWhatsAppCallNotification(pkg, notification)) {
            val now = System.currentTimeMillis()
            val caller = extractCallerTitleFromNotification(notification)
            val directionFromNotif = extractCallDirectionFromNotification(notification)
            val existing = liveListenerCallNotifications[pkg]
            // Preserve an observed INCOMING_TYPE across in-place ringing -> ongoing transitions
            val resolvedDirection = when {
                existing?.detectedCallType == CallLog.Calls.INCOMING_TYPE -> CallLog.Calls.INCOMING_TYPE
                directionFromNotif != null -> directionFromNotif
                else -> existing?.detectedCallType
            }
            liveListenerCallNotifications[pkg] = ActiveCallNotification(
                packageName = pkg,
                notificationKey = sbn.key,
                callerTitle = caller ?: existing?.callerTitle,
                startedAtMs = existing?.startedAtMs ?: now,
                lastSeenAtMs = now,
                detectedCallType = resolvedDirection
            )
            Log.i(TAG, "Verified active WhatsApp call notification posted: pkg=$pkg caller='${caller ?: "-"}' dir=$resolvedDirection")
        } else if (liveListenerCallNotifications[pkg]?.notificationKey == sbn.key) {
            // Notification updated in-place to a non-call state (e.g. "Missed voice call")
            liveListenerCallNotifications.remove(pkg)
            accessibilityCallNotifications.remove(pkg)
            Log.i(TAG, "WhatsApp call notification transitioned to non-call state: pkg=$pkg")
            onCallNotificationRemovedListener?.invoke(pkg)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg !in TARGET_PACKAGES) return

        val tracked = liveListenerCallNotifications[pkg]
        if (tracked != null && (tracked.notificationKey == sbn.key || !hasLiveNotificationInStatusBar(pkg))) {
            liveListenerCallNotifications.remove(pkg)
            accessibilityCallNotifications.remove(pkg)
            Log.i(TAG, "Ongoing WhatsApp call notification removed: pkg=$pkg")
            onCallNotificationRemovedListener?.invoke(pkg)
        }
    }

    private fun refreshActiveCallNotifications() {
        liveListenerCallNotifications.clear()
        val current = try {
            activeNotifications
        } catch (_: Throwable) {
            null
        } ?: return

        val now = System.currentTimeMillis()
        for (sbn in current) {
            val pkg = sbn.packageName ?: continue
            if (pkg !in TARGET_PACKAGES) continue
            val notification = sbn.notification ?: continue
            if (isOngoingWhatsAppCallNotification(pkg, notification)) {
                liveListenerCallNotifications[pkg] = ActiveCallNotification(
                    packageName = pkg,
                    notificationKey = sbn.key,
                    callerTitle = extractCallerTitleFromNotification(notification),
                    startedAtMs = now,
                    lastSeenAtMs = now,
                    detectedCallType = extractCallDirectionFromNotification(notification)
                )
            }
        }
    }

    private fun hasLiveNotificationInStatusBar(pkg: String): Boolean {
        val current = try {
            activeNotifications
        } catch (_: Throwable) {
            return false
        } ?: return false
        return current.any { sbn ->
            sbn.packageName == pkg &&
                sbn.notification != null &&
                isOngoingWhatsAppCallNotification(pkg, sbn.notification)
        }
    }

    companion object {
        private const val TAG = "WhatsAppCallNotif"

        internal val TARGET_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        /** Max freshness window for Accessibility TYPE_NOTIFICATION_STATE_CHANGED fallback when listener is not bound. */
        internal const val ACCESSIBILITY_NOTIFICATION_TTL_MS = 120_000L

        private val HANGUP_ACTION_TOKENS = listOf(
            "hang up", "hangup", "end call", "end", "decline", "reject", "leave call", "disconnect"
        )

        private val NON_CALL_ONGOING_TEXT_TOKENS = listOf(
            "checking for new messages",
            "backing up",
            "backup",
            "sending",
            "downloading",
            "uploading",
            "whatsapp web",
            "missed voice call",
            "missed video call",
            "missed call",
            "status"
        )

        private val ONGOING_CALL_TEXT_TOKENS = listOf(
            "ongoing voice call",
            "ongoing video call",
            "whatsapp voice call",
            "whatsapp video call",
            "whatsapp business voice call",
            "whatsapp business video call",
            "incoming voice call",
            "incoming video call",
            "calling",
            "ringing",
            "tap to return to call"
        )

        data class ActiveCallNotification(
            val packageName: String,
            val notificationKey: String?,
            val callerTitle: String?,
            val startedAtMs: Long,
            val lastSeenAtMs: Long,
            val detectedCallType: Int? = null
        )

        private val INCOMING_NOTIF_TEXT_TOKENS = listOf(
            "incoming voice call",
            "incoming video call",
            "incoming call"
        )
        private val INCOMING_NOTIF_ACTION_TOKENS = listOf(
            "answer", "accept", "decline", "reject"
        )
        private val OUTGOING_NOTIF_TEXT_TOKENS = listOf(
            "calling", "outgoing voice call", "outgoing video call", "outgoing call"
        )

        /**
         * Extracts INCOMING_TYPE or OUTGOING_TYPE from a live WhatsApp call notification
         * (including Android heads-up incoming call banners with Answer/Decline actions).
         */
        fun extractCallDirectionFromNotification(notification: Notification): Int? {
            val extras = notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
            val combinedLower = "$title $text $subText".lowercase()

            if (INCOMING_NOTIF_TEXT_TOKENS.any { combinedLower.contains(it) }) {
                return CallLog.Calls.INCOMING_TYPE
            }
            val hasIncomingAction = notification.actions?.any { action ->
                val actionTitle = action?.title?.toString()?.trim()?.lowercase().orEmpty()
                actionTitle.isNotEmpty() && INCOMING_NOTIF_ACTION_TOKENS.any { token ->
                    actionTitle == token || actionTitle.contains(token)
                }
            } == true
            if (hasIncomingAction) {
                return CallLog.Calls.INCOMING_TYPE
            }
            if (OUTGOING_NOTIF_TEXT_TOKENS.any { combinedLower.contains(it) }) {
                return CallLog.Calls.OUTGOING_TYPE
            }
            return null
        }

        @Volatile
        var isListenerConnected: Boolean = false
            internal set

        @Volatile
        var onCallNotificationRemovedListener: ((String) -> Unit)? = null

        private val liveListenerCallNotifications = ConcurrentHashMap<String, ActiveCallNotification>()
        private val accessibilityCallNotifications = ConcurrentHashMap<String, ActiveCallNotification>()

        /**
         * Returns true if [notification] from [pkg] represents a genuine ongoing WhatsApp call
         * (`Notification.CATEGORY_CALL` or ongoing notification with hangup/end-call action).
         */
        fun isOngoingWhatsAppCallNotification(pkg: String, notification: Notification): Boolean {
            if (pkg !in TARGET_PACKAGES) return false

            val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (notification.flags and Notification.FLAG_NO_CLEAR) != 0
            val extras = notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
            val bodyLower = "$text $subText".lowercase()
            val combinedLower = "$title $bodyLower".trim()

            // Check non-call ongoing banners strictly against body/subText so a contact whose
            // name includes "Status" or "Update" is never mistakenly rejected as non-call.
            if (NON_CALL_ONGOING_TEXT_TOKENS.any { bodyLower.contains(it) } &&
                !ONGOING_CALL_TEXT_TOKENS.any { combinedLower.contains(it) }
            ) {
                return false
            }

            val hasCallCategory = notification.category == Notification.CATEGORY_CALL
            val hasCallStyle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val template = extras?.getString(Notification.EXTRA_TEMPLATE).orEmpty()
                template.contains("CallStyle", ignoreCase = true)
            } else {
                false
            }
            val hasHangupAction = notification.actions?.any { action ->
                val actionTitle = action?.title?.toString()?.trim()?.lowercase().orEmpty()
                actionTitle.isNotEmpty() && HANGUP_ACTION_TOKENS.any { token ->
                    actionTitle == token || actionTitle.contains(token)
                }
            } == true

            return when {
                hasCallCategory && (isOngoing || hasHangupAction || hasCallStyle) -> true
                hasCallStyle && isOngoing -> true
                isOngoing && hasHangupAction -> true
                else -> false
            }
        }

        fun extractCallerTitleFromNotification(notification: Notification): String? {
            val extras = notification.extras ?: return null
            val candidates = listOfNotNull(
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim(),
                extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
            )
            return candidates.firstOrNull { candidate ->
                candidate.isNotBlank() &&
                    !WhatsAppCallAccessibilityService.isRejectedCallerText(candidate) &&
                    !ONGOING_CALL_TEXT_TOKENS.any { candidate.equals(it, ignoreCase = true) }
            }
        }

        /**
         * Records a verified ongoing call notification observed via AccessibilityService
         * `TYPE_NOTIFICATION_STATE_CHANGED` when NotificationListenerService is not connected.
         */
        fun recordAccessibilityCallNotification(
            pkg: String,
            notification: Notification,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            if (!isOngoingWhatsAppCallNotification(pkg, notification)) return false
            val caller = extractCallerTitleFromNotification(notification)
            val directionFromNotif = extractCallDirectionFromNotification(notification)
            val existing = accessibilityCallNotifications[pkg]
            val resolvedDirection = when {
                existing?.detectedCallType == CallLog.Calls.INCOMING_TYPE -> CallLog.Calls.INCOMING_TYPE
                directionFromNotif != null -> directionFromNotif
                else -> existing?.detectedCallType
            }
            accessibilityCallNotifications[pkg] = ActiveCallNotification(
                packageName = pkg,
                notificationKey = null,
                callerTitle = caller ?: existing?.callerTitle,
                startedAtMs = existing?.startedAtMs ?: nowMs,
                lastSeenAtMs = nowMs,
                detectedCallType = resolvedDirection
            )
            return true
        }

        /**
         * Refreshes the fallback Accessibility notification timestamp while an already-verified
         * call remains active (>2 minutes) when Notification Access is not granted.
         */
        fun refreshAccessibilityCallNotificationIfActive(
            pkg: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ) {
            if (isListenerConnected) return
            val targetPkg = pkg ?: accessibilityCallNotifications.keys.firstOrNull() ?: return
            val existing = accessibilityCallNotifications[targetPkg] ?: return
            accessibilityCallNotifications[targetPkg] = existing.copy(lastSeenAtMs = nowMs)
        }

        /**
         * Clears any cached fallback notification state once a call ends.
         */
        fun clearAccessibilityCallNotification(pkg: String? = null) {
            if (pkg == null) {
                accessibilityCallNotifications.clear()
            } else {
                accessibilityCallNotifications.remove(pkg)
            }
        }

        /**
         * Returns true when an active ongoing WhatsApp call notification is currently verified
         * for [pkg] (or any WhatsApp package if [pkg] is null).
         *
         * When [NotificationListenerService] is connected, live status-bar state is authoritative.
         * Otherwise, falls back to verified `TYPE_NOTIFICATION_STATE_CHANGED` ongoing call notifications
         * observed within [ACCESSIBILITY_NOTIFICATION_TTL_MS].
         */
        fun hasActiveCallNotification(
            pkg: String? = null,
            nowMs: Long = System.currentTimeMillis(),
            activeCallVerified: Boolean = false
        ): Boolean {
            if (isListenerConnected) {
                return if (pkg != null) {
                    liveListenerCallNotifications.containsKey(pkg)
                } else {
                    liveListenerCallNotifications.isNotEmpty()
                }
            }
            val entry = if (pkg != null) {
                accessibilityCallNotifications[pkg]
            } else {
                accessibilityCallNotifications.values.maxByOrNull { it.lastSeenAtMs }
            } ?: return false

            val ageMs = nowMs - entry.lastSeenAtMs
            if (ageMs < 0L || (ageMs > ACCESSIBILITY_NOTIFICATION_TTL_MS && !activeCallVerified)) {
                accessibilityCallNotifications.remove(entry.packageName)
                return false
            }
            if (activeCallVerified && ageMs > ACCESSIBILITY_NOTIFICATION_TTL_MS / 2) {
                accessibilityCallNotifications[entry.packageName] = entry.copy(lastSeenAtMs = nowMs)
            }
            return true
        }

        fun getActiveCallDirection(
            pkg: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ): Int? {
            if (!hasActiveCallNotification(pkg, nowMs)) return null
            val map = if (isListenerConnected) liveListenerCallNotifications else accessibilityCallNotifications
            return if (pkg != null) {
                map[pkg]?.detectedCallType
            } else {
                map.values.firstOrNull { it.detectedCallType != null }?.detectedCallType
            }
        }

        fun getActiveCallCaller(
            pkg: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ): String? {
            if (!hasActiveCallNotification(pkg, nowMs)) return null
            val map = if (isListenerConnected) liveListenerCallNotifications else accessibilityCallNotifications
            return if (pkg != null) {
                map[pkg]?.callerTitle
            } else {
                map.values.firstOrNull { !it.callerTitle.isNullOrBlank() }?.callerTitle
            }
        }

        /**
         * Test helper to inject or reset tracked notification state cleanly in unit tests.
         */
        internal fun resetForTesting() {
            isListenerConnected = false
            onCallNotificationRemovedListener = null
            liveListenerCallNotifications.clear()
            accessibilityCallNotifications.clear()
        }

        internal fun setListenerNotificationForTesting(
            pkg: String,
            callerTitle: String? = null,
            connected: Boolean = true,
            nowMs: Long = System.currentTimeMillis(),
            detectedCallType: Int? = null
        ) {
            isListenerConnected = connected
            liveListenerCallNotifications[pkg] = ActiveCallNotification(
                packageName = pkg,
                notificationKey = "test_key_$pkg",
                callerTitle = callerTitle,
                startedAtMs = nowMs,
                lastSeenAtMs = nowMs,
                detectedCallType = detectedCallType
            )
        }
    }
}
