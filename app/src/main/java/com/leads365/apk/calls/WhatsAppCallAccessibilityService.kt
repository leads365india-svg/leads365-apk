package com.leads365.apk.calls

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.CallLog
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.leads365.apk.recordings.VoipRecordingService

/**
 * Phase 3 — Accessibility service that detects active WhatsApp and WhatsApp Business
 * VoIP calls and drives [VoipRecordingService] via explicit Intents.
 *
 * NOT annotated with @AndroidEntryPoint — Hilt does NOT support AccessibilityService.
 * All dependencies are obtained via applicationContext or Intents; no Hilt injection here.
 *
 * Detection strategy:
 *   • Monitors window-content changes in TARGET_PACKAGES.
 *   • Looks for the call timer (HH:MM or HH:MM:SS regex) → call is active.
 *   • Looks for the end-call button by resource-id or text.
 *   • When end-call disappears AND call was active → 3-second debounce → fire ACTION_STOP.
 *
 * Recording is only started when RECORD_AUDIO permission is granted; the service
 * remains alive and monitoring even without it, so it can record as soon as permission
 * is granted without requiring a reboot.
 */
class WhatsAppCallAccessibilityService : AccessibilityService() {

    // ── Call state ──────────────────────────────────────────────────────────
    private var isCallActive            = false
    private var isRecordingStarted      = false
    private var serviceConfirmedRunning = false
    private var activePackage: String?  = null
    private var callStartTimeMs         = 0L
    private var currentCaller           = ""
    private var currentSourceApp        = ""
    private var detectedCallType: Int   = CallLog.Calls.OUTGOING_TYPE
    private var lastDirectionCueAtMs    = 0L
    private var sawCommunicationModeInCall = false
    private var heartbeatNoCallUiChecks = 0
    private var lastTimerNoControlsDiagMs = 0L
    private var lastStoppedCaller       = ""
    private var lastStoppedPackage      = ""
    private var lastStoppedAtMs         = 0L

    private val audioManager: AudioManager? by lazy {
        getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val powerManager: PowerManager? by lazy {
        getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    // ── Debounce & heartbeat handler ────────────────────────────────────────
    private val stopHandler              = Handler(Looper.getMainLooper())
    private var pendingStopRunnable: Runnable? = null
    private var heartbeatRunnable: Runnable?   = null

    // ── AccessibilityService callbacks ──────────────────────────────────────

    override fun onServiceConnected() {
        try {
            Log.i(TAG, "WhatsApp Accessibility Service connected")
            resetCallState()
            WhatsAppCallNotificationListener.onCallNotificationRemovedListener = { removedPkg ->
                stopHandler.post {
                    if (isCallActive && (activePackage == null || activePackage == removedPkg)) {
                        val mode = currentAudioMode()
                        if (mode != AudioManager.MODE_IN_COMMUNICATION) {
                            Log.i(TAG, "Ongoing WhatsApp call notification removed and mode=$mode — stopping recording immediately")
                            sendStopIntent(durationSec = elapsedCallSeconds())
                        } else {
                            Log.i(TAG, "Ongoing WhatsApp call notification removed — scheduling 3s watchdog stop")
                            schedulePendingStop()
                        }
                    }
                }
            }
            WhatsAppAccessibilityHelper.appendDiagEvent(this, "Service connected & ready")
            // Runtime config is loaded from whatsapp_accessibility_config.xml,
            // but set feedback type here defensively.
            serviceInfo = serviceInfo?.also { info ->
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            }
        } catch (t: Throwable) {
            handleA11yThrowable(t)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            event ?: return
            val pkg = event.packageName?.toString() ?: return
            if (pkg !in TARGET_PACKAGES) return

            // Capture ongoing WhatsApp call notifications delivered via TYPE_NOTIFICATION_STATE_CHANGED
            if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                val parcelable = event.parcelableData
                if (parcelable is Notification) {
                    if (WhatsAppCallNotificationListener.recordAccessibilityCallNotification(pkg, parcelable)) {
                        val notifCaller = WhatsAppCallNotificationListener.getActiveCallCaller(pkg)
                        val notifDir = WhatsAppCallNotificationListener.getActiveCallDirection(pkg)
                        if (!isCallActive && notifDir == CallLog.Calls.INCOMING_TYPE) {
                            detectedCallType = CallLog.Calls.INCOMING_TYPE
                            lastDirectionCueAtMs = System.currentTimeMillis()
                        }
                        if (isCallActive && !notifCaller.isNullOrBlank() &&
                            (currentCaller.isBlank() || currentCaller.equals("WhatsApp Contact", ignoreCase = true))
                        ) {
                            currentCaller = notifCaller
                        }
                        Log.i(TAG, "Verified ongoing WhatsApp call notification via A11y event (pkg=$pkg, caller='${notifCaller ?: "-"}', dir=$notifDir)")
                    }
                }
                return
            }

            // Reset stale state immediately if VoipRecordingService already auto-stopped via watchdog
            if (isCallActive) {
                if (VoipRecordingService.isRunning) {
                    serviceConfirmedRunning = true
                } else if (serviceConfirmedRunning || System.currentTimeMillis() - callStartTimeMs >= SERVICE_STARTUP_GRACE_MS) {
                    Log.i(TAG, "VoipRecordingService stopped externally — resetting active VoIP call state")
                    recordStopCooldown(currentCaller, currentSourceApp)
                    resetCallState()
                }
            }

            // Never interfere with an active native SIM cellular call
            val audioModeNow = currentAudioMode()
            if (audioModeNow == AudioManager.MODE_IN_CALL) {
                if (isCallActive) {
                    Log.i(TAG, "Native SIM call detected (MODE_IN_CALL) — immediately finalizing active WhatsApp session")
                    sendStopIntent(durationSec = elapsedCallSeconds())
                }
                return
            }

            val activeRoot = try { rootInActiveWindow } catch (_: Throwable) { null }
            val rootsToRecycle = mutableListOf<AccessibilityNodeInfo>()
            if (activeRoot != null) rootsToRecycle.add(activeRoot)

            try {
                val activePkg = activeRoot?.packageName?.toString()
                val activeMatchesPackage = activeRoot != null && (activePkg == null || activePkg in TARGET_PACKAGES)
                if (activeMatchesPackage &&
                    hasInCallControls(activeRoot!!) &&
                    (isCallActive || findCallTimerText(activeRoot) != null)
                ) {
                    processWindowState(activeRoot, activePkg ?: pkg)
                    return
                }

                // Active window did not show complete call UI (or belonged to another window): inspect all WhatsApp windows
                val windowCandidates = collectTargetWindowRoots(rootsToRecycle)

                if (!isCallActive) {
                    if (activeMatchesPackage) updateDetectedCallDirection(activeRoot!!)
                    windowCandidates.forEach { (node, _) -> updateDetectedCallDirection(node) }
                }

                val controlCandidate =
                    windowCandidates.firstOrNull { (node, _) ->
                        findCallTimerText(node) != null && hasInCallControls(node)
                    } ?: windowCandidates.firstOrNull { (node, _) ->
                        hasInCallControls(node)
                    }

                when {
                    controlCandidate != null -> {
                        processWindowState(controlCandidate.first, controlCandidate.second)
                    }
                    activeMatchesPackage -> {
                        processWindowState(activeRoot!!, activePkg ?: pkg)
                    }
                    windowCandidates.isNotEmpty() -> {
                        processWindowState(windowCandidates.first().first, windowCandidates.first().second)
                    }
                    isCallActive -> {
                        schedulePendingStop()
                    }
                }
            } finally {
                rootsToRecycle.forEach { safeRecycle(it) }
            }
        } catch (t: Throwable) {
            handleA11yThrowable(t)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
        WhatsAppAccessibilityHelper.appendDiagEvent(this, "Service interrupted")
        cancelPendingStop()
        stopHeartbeat()
    }

    override fun onDestroy() {
        super.onDestroy()
        WhatsAppCallNotificationListener.onCallNotificationRemovedListener = null
        WhatsAppAccessibilityHelper.appendDiagEvent(this, "Service destroyed")
        cancelPendingStop()
        stopHeartbeat()
        // If the service is killed while recording, stop VoipRecordingService cleanly
        if (isCallActive) {
            sendStopIntent(durationSec = elapsedCallSeconds())
        }
    }

    private fun currentAudioMode(): Int = try {
        audioManager?.mode ?: AudioManager.MODE_NORMAL
    } catch (_: Exception) {
        AudioManager.MODE_NORMAL
    }

    // ── Core detection logic ────────────────────────────────────────────────

    private fun processWindowState(root: AccessibilityNodeInfo, pkg: String) {
        if (!isCallActive) {
            updateDetectedCallDirection(root)
        }
        val audioMode           = currentAudioMode()
        val listenerConnected   = WhatsAppCallNotificationListener.isListenerConnected
        val hasChronometer      = hasActiveChronometerInTree(root)
        val hasCallTimer        = hasChronometer || findCallTimerText(root) != null
        val hasEndCallBtn       = findEndCallButton(root) != null
        val hasVerifiedCallUi   = hasEndCallBtn && hasCallTimer
        val hasInCallControls   = hasEndCallBtn || hasVoipControlMarker(root)
        val hasCallNotification = WhatsAppCallNotificationListener.hasActiveCallNotification(
            pkg = pkg,
            activeCallVerified = isCallActive && (audioMode == AudioManager.MODE_IN_COMMUNICATION || hasVerifiedCallUi || hasInCallControls)
        )
        val rawCallerText       = extractCallerIdentifier(root)
        val notifCaller         = WhatsAppCallNotificationListener.getActiveCallCaller(pkg)
        val callerText          = notifCaller?.takeUnless { isBlacklistedUiLabel(it) }
            ?: rawCallerText?.takeUnless { isBlacklistedUiLabel(it) }

        if (!isCallActive) {
            val notifDirection = WhatsAppCallNotificationListener.getActiveCallDirection(pkg)
            if (notifDirection == CallLog.Calls.INCOMING_TYPE) {
                detectedCallType = CallLog.Calls.INCOMING_TYPE
                lastDirectionCueAtMs = System.currentTimeMillis()
            }
        }

        if (isCallActive) {
            if (audioMode == AudioManager.MODE_IN_COMMUNICATION) {
                sawCommunicationModeInCall = true
            }
            VoipRecordingService.hasVerifiedInCallUiForActiveCall = hasVerifiedCallUi || hasInCallControls
        }

        val canStartRealVoipCall = shouldStartVoipCall(
            hasActiveCallNotification = hasCallNotification,
            audioMode = audioMode,
            hasVerifiedInCallUi = hasVerifiedCallUi,
            isNotificationListenerConnected = listenerConnected
        )

        when {
            // ── Strict 2-Factor Start: active ongoing WhatsApp call notification AND (MODE_IN_COMMUNICATION OR verified end-call + timer/chronometer) ──
            //    When Notification Access is not granted, also allows verified in-call UI (end-call + active timer) AND MODE_IN_COMMUNICATION.
            !isCallActive && canStartRealVoipCall -> {
                val candidateCaller = callerText ?: "WhatsApp Contact"
                if (isBlacklistedUiLabel(candidateCaller)) {
                    Log.d(TAG, "Blocked ghost VoIP start: blacklisted UI label '$candidateCaller'")
                    return
                }
                val nowMs = System.currentTimeMillis()
                if (VoipRecordingService.isRunning || VoipRecordingService.isEnqueuing) {
                    Log.d(TAG, "Ignoring VoIP start while VoipRecordingService is still running/enqueuing")
                    return
                }
                if (shouldSuppressRestartAfterStop(
                        nowMs = nowMs,
                        lastStoppedAtMs = lastStoppedAtMs,
                        lastStoppedCaller = lastStoppedCaller,
                        lastStoppedPackage = lastStoppedPackage,
                        candidateCaller = candidateCaller,
                        candidatePackage = pkg
                    )
                ) {
                    Log.i(
                        TAG,
                        "Suppressing rapid duplicate VoIP start within post-stop cooldown: caller='$candidateCaller' pkg=$pkg"
                    )
                    return
                }
                isCallActive            = true
                serviceConfirmedRunning = false
                sawCommunicationModeInCall = audioMode == AudioManager.MODE_IN_COMMUNICATION
                VoipRecordingService.hasVerifiedInCallUiForActiveCall = hasVerifiedCallUi || hasInCallControls
                heartbeatNoCallUiChecks = 0
                activePackage           = pkg
                callStartTimeMs         = nowMs
                currentSourceApp        = pkg
                currentCaller           = candidateCaller
                cancelPendingStop()
                Log.i(
                    TAG,
                    "Verified VoIP call started: caller='$currentCaller' pkg=$pkg callType=$detectedCallType mode=$audioMode notif=$hasCallNotification ui=$hasVerifiedCallUi listener=$listenerConnected"
                )
                WhatsAppAccessibilityHelper.appendDiagEvent(
                    this,
                    "Call started: caller=$currentCaller, type=$detectedCallType, pkg=$pkg"
                )
                isRecordingStarted = sendStartIntent()
                if (isRecordingStarted) {
                    startHeartbeat()
                } else {
                    isCallActive = false
                    sawCommunicationModeInCall = false
                    VoipRecordingService.hasVerifiedInCallUiForActiveCall = false
                    activePackage = null
                    detectedCallType = CallLog.Calls.OUTGOING_TYPE
                    lastDirectionCueAtMs = 0L
                }
            }

            // ── Call is active; stay active while verified controls, active notification, or MODE_IN_COMMUNICATION persist ──
            isCallActive && (hasInCallControls || (audioMode == AudioManager.MODE_IN_COMMUNICATION && hasCallNotification)) -> {
                if (audioMode == AudioManager.MODE_NORMAL && !hasCallNotification && !hasVerifiedCallUi) {
                    schedulePendingStop()
                } else {
                    cancelPendingStop()
                    heartbeatNoCallUiChecks = 0
                    activePackage = pkg
                    if (!listenerConnected) {
                        WhatsAppCallNotificationListener.refreshAccessibilityCallNotificationIfActive(pkg)
                    }
                    // Prevent mid-call chat switching from overwriting currentCaller:
                    // only refine when currentCaller is blank/"WhatsApp Contact", preferring verified notification title
                    // or verified in-call UI caller text (never arbitrary chat window titles).
                    currentCaller = resolveMidCallCallerUpdate(
                        currentCaller = currentCaller,
                        notifCaller = notifCaller,
                        rawUiCaller = rawCallerText,
                        hasVerifiedCallUi = hasVerifiedCallUi
                    )
                }
            }

            // ── Call may have ended (controls/audio/notification gone while call was active) ──
            isCallActive && !hasInCallControls -> {
                schedulePendingStop()
            }

            // ── Diagnostic log when timer-like text is visible without verified call notification/controls ──
            !isCallActive && hasCallTimer && !canStartRealVoipCall -> {
                val now = System.currentTimeMillis()
                if (now - lastTimerNoControlsDiagMs >= TIMER_NO_CONTROLS_DIAG_COOLDOWN_MS) {
                    lastTimerNoControlsDiagMs = now
                    Log.d(
                        TAG,
                        "Ignoring non-call screen in $pkg (notif=$hasCallNotification, mode=$audioMode, endBtn=$hasEndCallBtn)"
                    )
                }
            }
        }
    }

    // ── Intent helpers ──────────────────────────────────────────────────────

    private fun sendStartIntent(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO not granted — skipping recording start")
            WhatsAppAccessibilityHelper.appendDiagEvent(this, "Start failed: RECORD_AUDIO permission missing")
            return false
        }
        val intent = Intent(this, VoipRecordingService::class.java).apply {
            action = VoipRecordingService.ACTION_START
            putExtra(VoipRecordingService.EXTRA_CALLER,      currentCaller)
            putExtra(VoipRecordingService.EXTRA_SOURCE_APP,  currentSourceApp)
            putExtra(VoipRecordingService.EXTRA_START_TIME,  callStartTimeMs)
            putExtra(VoipRecordingService.EXTRA_CALL_TYPE,   detectedCallType)
        }
        return try {
            startForegroundService(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VoipRecordingService", e)
            WhatsAppAccessibilityHelper.appendDiagEvent(this, "Start failed: ${e.message}")
            false
        }
    }

    private fun sendStopIntent(durationSec: Int) {
        val wasRecording = isRecordingStarted
        val stopCallType = detectedCallType
        val stopCaller = currentCaller
        val stopSourceApp = currentSourceApp
        val stopStartTimeMs = callStartTimeMs
        recordStopCooldown(stopCaller, stopSourceApp)
        WhatsAppCallNotificationListener.clearAccessibilityCallNotification(stopSourceApp.ifBlank { null })
        resetCallState()
        if (!wasRecording) return

        WhatsAppAccessibilityHelper.appendDiagEvent(this, "Call stopped: duration=${durationSec}s")
        if (!VoipRecordingService.isRunning) return

        val intent = Intent(this, VoipRecordingService::class.java).apply {
            action = VoipRecordingService.ACTION_STOP
            putExtra(VoipRecordingService.EXTRA_CALLER,       stopCaller)
            putExtra(VoipRecordingService.EXTRA_SOURCE_APP,   stopSourceApp)
            putExtra(VoipRecordingService.EXTRA_START_TIME,   stopStartTimeMs)
            putExtra(VoipRecordingService.EXTRA_DURATION_SEC, durationSec)
            putExtra(VoipRecordingService.EXTRA_CALL_TYPE,    stopCallType)
        }
        try {
            startService(intent)
        } catch (e: IllegalStateException) {
            if (VoipRecordingService.isRunning) {
                try {
                    startForegroundService(intent)
                } catch (fgErr: Exception) {
                    Log.e(TAG, "Failed to stop VoipRecordingService via foreground fallback", fgErr)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop VoipRecordingService", e)
        }
    }

    private fun recordStopCooldown(caller: String, sourcePkg: String) {
        lastStoppedCaller = caller
        lastStoppedPackage = sourcePkg
        lastStoppedAtMs = System.currentTimeMillis()
    }

    private fun resetCallState() {
        cancelPendingStop()
        stopHeartbeat()
        isCallActive = false
        isRecordingStarted = false
        serviceConfirmedRunning = false
        sawCommunicationModeInCall = false
        VoipRecordingService.hasVerifiedInCallUiForActiveCall = false
        heartbeatNoCallUiChecks = 0
        activePackage = null
        detectedCallType = CallLog.Calls.OUTGOING_TYPE
        lastDirectionCueAtMs = 0L
    }

    private fun updateDetectedCallDirection(root: AccessibilityNodeInfo) {
        if (isCallActive) return
        val now = System.currentTimeMillis()
        when (detectCallDirectionInTree(root)) {
            CallLog.Calls.INCOMING_TYPE -> {
                if (detectedCallType != CallLog.Calls.INCOMING_TYPE) {
                    Log.i(TAG, "Detected pre-connect INCOMING WhatsApp call cues")
                }
                detectedCallType = CallLog.Calls.INCOMING_TYPE
                lastDirectionCueAtMs = now
            }
            CallLog.Calls.OUTGOING_TYPE -> {
                detectedCallType = CallLog.Calls.OUTGOING_TYPE
                lastDirectionCueAtMs = now
            }
            else -> {
                if (detectedCallType == CallLog.Calls.INCOMING_TYPE &&
                    lastDirectionCueAtMs > 0L &&
                    (now - lastDirectionCueAtMs) > STALE_PRE_CONNECT_DIRECTION_TTL_MS
                ) {
                    detectedCallType = CallLog.Calls.OUTGOING_TYPE
                    lastDirectionCueAtMs = 0L
                }
            }
        }
    }

    // ── Heartbeat (2 s) for screen-lock / app-exit safety ───────────────────

    private fun startHeartbeat() {
        stopHeartbeat()
        val runnable = object : Runnable {
            override fun run() {
                try {
                    if (!isCallActive) {
                        heartbeatRunnable = null
                        return
                    }

                    if (VoipRecordingService.isRunning) {
                        serviceConfirmedRunning = true
                    } else if (serviceConfirmedRunning || System.currentTimeMillis() - callStartTimeMs >= SERVICE_STARTUP_GRACE_MS) {
                        Log.i(TAG, "Heartbeat: VoipRecordingService no longer running — resetting call state")
                        recordStopCooldown(currentCaller, currentSourceApp)
                        resetCallState()
                        return
                    }

                    val mode = currentAudioMode()
                    // Native SIM cellular call took over — never hold WhatsApp recording during SIM call
                    if (mode == AudioManager.MODE_IN_CALL) {
                        Log.i(TAG, "Heartbeat: native SIM call (MODE_IN_CALL) active — stopping WhatsApp recording immediately")
                        sendStopIntent(durationSec = elapsedCallSeconds())
                        return
                    }

                    val isInComm = mode == AudioManager.MODE_IN_COMMUNICATION
                    if (isInComm) {
                        sawCommunicationModeInCall = true
                    }
                    val activePkg = activePackage
                    val listenerAuthoritative = WhatsAppCallNotificationListener.isListenerConnected
                    val screenInteractive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
                    val hasActiveUi = screenInteractive && hasActiveWhatsAppCallUi()
                    VoipRecordingService.hasVerifiedInCallUiForActiveCall = hasActiveUi

                    if (!listenerAuthoritative && (isInComm || hasActiveUi)) {
                        WhatsAppCallNotificationListener.refreshAccessibilityCallNotificationIfActive(activePkg)
                    }

                    val hasActiveNotif = WhatsAppCallNotificationListener.hasActiveCallNotification(
                        pkg = activePkg,
                        activeCallVerified = isInComm || hasActiveUi
                    )

                    val shouldCountStop = shouldHeartbeatCountTowardStop(
                        audioMode = mode,
                        sawCommunicationMode = sawCommunicationModeInCall,
                        isListenerAuthoritative = listenerAuthoritative,
                        hasActiveNotification = hasActiveNotif,
                        hasVerifiedInCallUi = hasActiveUi
                    )

                    if (shouldCountStop) {
                        heartbeatNoCallUiChecks++
                        if (heartbeatNoCallUiChecks >= HEARTBEAT_REQUIRED_NO_UI_CHECKS) {
                            Log.i(
                                TAG,
                                "Heartbeat watchdog: stopping WhatsApp recording after ${heartbeatNoCallUiChecks * HEARTBEAT_INTERVAL_MS}ms (mode=$mode, sawComm=$sawCommunicationModeInCall, notif=$hasActiveNotif, ui=$hasActiveUi)"
                            )
                            sendStopIntent(durationSec = elapsedCallSeconds())
                            return
                        }
                    } else {
                        heartbeatNoCallUiChecks = 0
                    }

                    if (isCallActive) {
                        stopHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                    }
                } catch (t: Throwable) {
                    handleA11yThrowable(t)
                    if (isCallActive) {
                        try {
                            stopHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                        } catch (_: Throwable) {}
                    }
                }
            }
        }
        heartbeatRunnable = runnable
        stopHandler.postDelayed(runnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun collectTargetWindowRoots(
        rootsToRecycle: MutableList<AccessibilityNodeInfo>
    ): List<Pair<AccessibilityNodeInfo, String>> {
        val result = mutableListOf<Pair<AccessibilityNodeInfo, String>>()
        try {
            windows?.forEach { win ->
                val winRoot = win?.root ?: return@forEach
                val winPkg = winRoot.packageName?.toString()
                if (winPkg != null && winPkg in TARGET_PACKAGES) {
                    rootsToRecycle.add(winRoot)
                    result.add(winRoot to winPkg)
                } else {
                    safeRecycle(winRoot)
                }
            }
        } catch (_: Throwable) {}
        return result
    }

    private fun hasActiveWhatsAppCallUi(): Boolean {
        val checkedRoots = mutableListOf<AccessibilityNodeInfo>()
        try {
            rootInActiveWindow?.let { root ->
                val pkg = root.packageName?.toString()
                if (pkg == null || pkg in TARGET_PACKAGES) {
                    checkedRoots.add(root)
                } else {
                    safeRecycle(root)
                }
            }
            collectTargetWindowRoots(checkedRoots)

            return checkedRoots.any { node ->
                findEndCallButton(node) != null || hasInCallControls(node)
            }
        } catch (_: Throwable) {
            return false
        } finally {
            checkedRoots.forEach { safeRecycle(it) }
        }
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            try {
                node.recycle()
            } catch (_: Throwable) {}
        }
    }

    private fun handleA11yThrowable(t: Throwable) {
        try {
            Log.e(TAG, "Accessibility error", t)
            WhatsAppAccessibilityHelper.appendDiagEvent(this, "A11y err: ${t.javaClass.simpleName}")
        } catch (_: Throwable) {}
    }

    private fun stopHeartbeat() {
        heartbeatRunnable?.let { stopHandler.removeCallbacks(it) }
        heartbeatRunnable = null
    }

    // ── Debounce ─────────────────────────────────────────────────────────────

    private fun schedulePendingStop() {
        if (pendingStopRunnable != null) return // already scheduled
        val runnable = Runnable {
            try {
                pendingStopRunnable = null
                if (isCallActive) {
                    Log.i(TAG, "Call ended (debounce elapsed) — duration=${elapsedCallSeconds()}s")
                    sendStopIntent(durationSec = elapsedCallSeconds())
                }
            } catch (t: Throwable) {
                handleA11yThrowable(t)
            }
        }
        pendingStopRunnable = runnable
        stopHandler.postDelayed(runnable, STOP_DEBOUNCE_MS)
    }

    private fun cancelPendingStop() {
        pendingStopRunnable?.let { stopHandler.removeCallbacks(it) }
        pendingStopRunnable = null
    }

    private fun elapsedCallSeconds(): Int =
        ((System.currentTimeMillis() - callStartTimeMs) / 1000L).toInt().coerceAtLeast(1)

    // ── Node search helpers ──────────────────────────────────────────────────

    /**
     * Finds the in-call end-call / hang-up button by resource-id or text/contentDescription.
     */
    private fun findEndCallButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        findEndCallButtonInTree(root)

    /**
     * Returns true when active VoIP call controls (end-call, mute, speaker, bluetooth,
     * audio route, or call control container) are present in [root].
     */
    private fun hasInCallControls(root: AccessibilityNodeInfo): Boolean =
        hasInCallControlsInTree(root)

    private fun hasVoipControlMarker(root: AccessibilityNodeInfo): Boolean =
        hasVoipControlMarkerInTree(root)

    /**
     * Finds the call timer text node matching HH:MM or HH:MM:SS.
     */
    private fun findCallTimerText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        bfsFind(root) { node ->
            val text = node.text?.toString() ?: ""
            TIMER_REGEX.matches(text)
        }

    /**
     * Extracts caller name/number from the call screen.
     * Checks known resource-id hints and valid phone number patterns first, then falls back to
     * upper call-header TextViews that are not status labels, timers, or device/UI noise.
     */
    private fun extractCallerIdentifier(root: AccessibilityNodeInfo): String? {
        val screenHeightPx = runCatching { resources?.displayMetrics?.heightPixels ?: 0 }.getOrDefault(0)
        return extractCallerIdentifierInTree(root, screenHeightPx)
    }

    /**
     * Collects up to [limit] clickable node IDs/descriptions/texts for diagnostic logging.
     */
    private fun summarizeClickableNodes(root: AccessibilityNodeInfo, limit: Int = 8): String {
        val items = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && items.size < limit) {
            val node = queue.removeFirst()
            if (node.isClickable) {
                val resId = node.viewIdResourceName ?: "-"
                val desc = node.contentDescription?.toString()?.take(40) ?: "-"
                val text = node.text?.toString()?.take(30) ?: "-"
                items.add("[id=$resId desc='$desc' text='$text']")
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return if (items.isEmpty()) "none" else items.joinToString(", ")
    }

    // ── Constants ────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "WhatsAppAccessibility"

        /** Packages monitored by this service (must match whatsapp_accessibility_config.xml). */
        private val TARGET_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        /** Wait 3 seconds after end-call button disappears before treating the call as ended. */
        private const val STOP_DEBOUNCE_MS = 3_000L

        /** Poll interval while active call is tracked so call-end watchdog fires promptly (>3s). */
        private const val HEARTBEAT_INTERVAL_MS = 1_500L

        /** Grace period for VoipRecordingService.onStartCommand() to flip isRunning = true. */
        private const val SERVICE_STARTUP_GRACE_MS = 2_500L

        /** Consecutive 1.5s checks with MODE_NORMAL or missing ongoing call notification before stopping (>3s). */
        private const val HEARTBEAT_REQUIRED_NO_UI_CHECKS = 2

        /**
         * Strict 2-factor VoIP call start gate:
         * Never starts solely from Accessibility window/content text.
         * Requires:
         *  - Never during native SIM call (MODE_IN_CALL).
         *  - Primary 2-factor gate: Active ongoing WhatsApp call notification AND (MODE_IN_COMMUNICATION OR verified end-call + timer/Chronometer).
         *  - Fallback 2-factor gate when Notification Access is not granted: verified in-call UI (end-call + active timer/Chronometer) AND MODE_IN_COMMUNICATION.
         */
        internal fun shouldStartVoipCall(
            hasActiveCallNotification: Boolean,
            audioMode: Int,
            hasVerifiedInCallUi: Boolean,
            isNotificationListenerConnected: Boolean = true
        ): Boolean {
            if (audioMode == AudioManager.MODE_IN_CALL) return false
            if (hasActiveCallNotification) {
                return audioMode == AudioManager.MODE_IN_COMMUNICATION || hasVerifiedInCallUi
            }
            if (!isNotificationListenerConnected) {
                return hasVerifiedInCallUi && audioMode == AudioManager.MODE_IN_COMMUNICATION
            }
            return false
        }

        /**
         * Determines whether a heartbeat sample should count toward stopping an active VoIP recording.
         * Protects OEM devices that keep AudioManager in MODE_NORMAL throughout a real WhatsApp call
         * while either an authoritative call notification or verified in-call UI remains active.
         */
        internal fun shouldHeartbeatCountTowardStop(
            audioMode: Int,
            sawCommunicationMode: Boolean,
            isListenerAuthoritative: Boolean,
            hasActiveNotification: Boolean,
            hasVerifiedInCallUi: Boolean
        ): Boolean {
            if (audioMode == AudioManager.MODE_IN_CALL) return true
            if (isListenerAuthoritative && !hasActiveNotification) return true
            if (audioMode == AudioManager.MODE_IN_COMMUNICATION) return false
            // MODE_NORMAL:
            if (sawCommunicationMode) return true
            // OEM never entered MODE_IN_COMMUNICATION: keep alive while authoritative notification OR verified in-call UI exists
            return !((isListenerAuthoritative && hasActiveNotification) || hasVerifiedInCallUi)
        }

        /**
         * Prevents mid-call chat switching from overwriting an already resolved caller name.
         * Only refines when [currentCaller] is blank or placeholder "WhatsApp Contact".
         */
        internal fun resolveMidCallCallerUpdate(
            currentCaller: String,
            notifCaller: String?,
            rawUiCaller: String?,
            hasVerifiedCallUi: Boolean
        ): String {
            val isPlaceholder = currentCaller.isBlank() || currentCaller.equals("WhatsApp Contact", ignoreCase = true)
            if (!isPlaceholder) return currentCaller

            val safeNotif = notifCaller?.trim()?.takeIf { it.isNotEmpty() && !isBlacklistedUiLabel(it) }
            if (safeNotif != null) return safeNotif

            if (hasVerifiedCallUi) {
                val safeUi = rawUiCaller?.trim()?.takeIf { it.isNotEmpty() && !isBlacklistedUiLabel(it) }
                if (safeUi != null) return safeUi
            }
            return currentCaller
        }

        internal fun hasActiveChronometerInTree(root: AccessibilityNodeInfo): Boolean =
            bfsFind(root) { node ->
                val cls = node.className?.toString()?.lowercase() ?: ""
                val id = node.viewIdResourceName?.lowercase() ?: ""
                val text = node.text?.toString()?.trim() ?: ""
                (cls.contains("chronometer") || id.contains("chronometer") || id.contains("call_duration") || id.contains("call_timer")) &&
                    TIMER_REGEX.matches(text)
            } != null

        /** Cooldown for persisting "Timer seen, controls=false" diagnostic events. */
        private const val TIMER_NO_CONTROLS_DIAG_COOLDOWN_MS = 5_000L

        /** Post-stop cooldown to prevent lingering hangup frames from starting a duplicate recording. */
        internal const val POST_STOP_COOLDOWN_MS = 6_000L

        /** Expire unanswered/missed pre-connect INCOMING cues so later outgoing calls cannot inherit them. */
        private const val STALE_PRE_CONNECT_DIRECTION_TTL_MS = 45_000L

        internal fun shouldSuppressRestartAfterStop(
            nowMs: Long,
            lastStoppedAtMs: Long,
            lastStoppedCaller: String,
            lastStoppedPackage: String,
            candidateCaller: String,
            candidatePackage: String,
            cooldownMs: Long = POST_STOP_COOLDOWN_MS
        ): Boolean {
            if (lastStoppedAtMs <= 0L) return false
            val elapsedMs = nowMs - lastStoppedAtMs
            if (elapsedMs < 0L || elapsedMs >= cooldownMs) return false
            if (lastStoppedPackage.isNotBlank() && candidatePackage != lastStoppedPackage) return false

            val prev = lastStoppedCaller.trim()
            val next = candidateCaller.trim()
            if (prev.isBlank() || next.isBlank() ||
                prev.equals("WhatsApp Contact", ignoreCase = true) ||
                next.equals("WhatsApp Contact", ignoreCase = true)
            ) {
                return true
            }
            if (prev.equals(next, ignoreCase = true)) return true
            val prevDigits = prev.replace(Regex("[^0-9]"), "").takeLast(10)
            val nextDigits = next.replace(Regex("[^0-9]"), "").takeLast(10)
            return prevDigits.length >= 7 && prevDigits == nextDigits
        }

        /** Matches call timer strings like "0:42", "1:05", "12:34", "1:23:45". */
        private val TIMER_REGEX = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")

        /** Text fragments to skip when searching for the caller identifier. */
        private val STATUS_LABELS = listOf(
            "Calling", "Ringing", "Connecting", "Reconnecting",
            "End-to-end encrypted", "encrypted", "WhatsApp call"
        )

        /** View-ID substrings matching end-call controls across WhatsApp / WhatsApp Business variants. */
        private val END_CALL_VIEW_ID_TOKENS = listOf(
            "end_call", "call_end", "hangup", "hang_up", "disconnect"
        )

        /** Clickable end-call button labels across WhatsApp / WhatsApp Business builds. */
        private val END_CALL_LABELS = listOf(
            "end call", "hang up", "leave call", "disconnect"
        )

        /** Strict active VoIP call-control markers (excludes generic Status/Chat mute or speaker icons). */
        private val IN_CALL_CONTROL_TOKENS = listOf(
            "audio_route", "call_controls", "voip_call", "speaker_button", "speaker_toggle", "bluetooth_button"
        )

        /** Case-insensitive unambiguous incoming call banner/prompt substrings across WhatsApp & W4B builds. */
        private val INCOMING_CALL_PHRASES = listOf(
            "incoming voice call",
            "incoming video call",
            "incoming call",
            "swipe up to accept",
            "swipe to answer"
        )

        /** Generic WhatsApp/W4B call labels displayed on both outgoing and incoming calls (never force direction). */
        private val GENERIC_CALL_HEADER_PHRASES = listOf(
            "whatsapp voice call",
            "whatsapp video call",
            "whatsapp business voice call",
            "whatsapp business video call"
        )

        private val INCOMING_ACTION_REGEX = Regex("""\b(answer|accept|decline)\b""", RegexOption.IGNORE_CASE)
        private val INCOMING_VIEW_ID_TOKENS = listOf("accept_call", "answer_call", "decline_call", "reject_call", "incoming_call")
        private val OUTGOING_CALLING_CUE_REGEX = Regex("""\bcalling\b""", RegexOption.IGNORE_CASE)
        private val OUTGOING_CUE_REGEX = Regex("""\b(calling|ringing)\b""", RegexOption.IGNORE_CASE)

        internal fun classifyCallDirectionText(
            text: CharSequence?,
            contentDesc: CharSequence?
        ): Int? {
            val candidates = listOfNotNull(
                text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                contentDesc?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            )
            var sawIncomingPhrase = false
            var sawIncomingAction = false
            var sawCalling = false
            var sawRinging = false

            for (raw in candidates) {
                val lower = raw.lowercase()
                if (lower.length <= 120 && INCOMING_CALL_PHRASES.any { lower.contains(it) }) {
                    sawIncomingPhrase = true
                }
                if (lower != "no answer" && lower.length <= 32 && INCOMING_ACTION_REGEX.containsMatchIn(lower)) {
                    sawIncomingAction = true
                }
                if (lower.length <= 32 && OUTGOING_CALLING_CUE_REGEX.containsMatchIn(lower)) {
                    sawCalling = true
                } else if (lower.length <= 32 && OUTGOING_CUE_REGEX.containsMatchIn(lower)) {
                    sawRinging = true
                }
            }

            if (sawCalling && !sawIncomingAction && !sawIncomingPhrase) {
                return CallLog.Calls.OUTGOING_TYPE
            }
            if (sawIncomingPhrase || sawIncomingAction) {
                return CallLog.Calls.INCOMING_TYPE
            }
            if (sawCalling || sawRinging) {
                return CallLog.Calls.OUTGOING_TYPE
            }
            return null
        }

        internal fun detectCallDirectionInTree(root: AccessibilityNodeInfo): Int? {
            var sawIncoming = false
            var sawCalling = false
            var sawRinging = false
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val viewIdLower = node.viewIdResourceName?.lowercase() ?: ""
                if (INCOMING_VIEW_ID_TOKENS.any { viewIdLower.contains(it) }) {
                    sawIncoming = true
                }
                val textStr = node.text?.toString()?.trim().orEmpty()
                val descStr = node.contentDescription?.toString()?.trim().orEmpty()
                when (classifyCallDirectionText(node.text, node.contentDescription)) {
                    CallLog.Calls.INCOMING_TYPE -> sawIncoming = true
                    CallLog.Calls.OUTGOING_TYPE -> {
                        val isExplicitCalling = (textStr.length <= 32 && OUTGOING_CALLING_CUE_REGEX.containsMatchIn(textStr)) ||
                            (descStr.length <= 32 && OUTGOING_CALLING_CUE_REGEX.containsMatchIn(descStr))
                        if (isExplicitCalling) {
                            sawCalling = true
                        } else {
                            sawRinging = true
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
            return when {
                sawIncoming -> CallLog.Calls.INCOMING_TYPE
                sawCalling || sawRinging -> CallLog.Calls.OUTGOING_TYPE
                else -> null
            }
        }

        internal fun findEndCallButtonInTree(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
            bfsFindWithParentClickable(root) { node, parentClickable ->
                matchesEndCallNode(
                    viewId = node.viewIdResourceName,
                    text = node.text,
                    contentDesc = node.contentDescription,
                    isNodeOrParentClickable = node.isClickable || parentClickable
                )
            }

        internal fun hasInCallControlsInTree(root: AccessibilityNodeInfo): Boolean =
            findEndCallButtonInTree(root) != null || hasVoipControlMarkerInTree(root)

        internal fun hasVoipControlMarkerInTree(root: AccessibilityNodeInfo): Boolean =
            bfsFindWithParentClickable(root) { node, parentClickable ->
                matchesInCallControlMarker(
                    viewId = node.viewIdResourceName,
                    contentDesc = node.contentDescription,
                    isNodeOrParentClickable = node.isClickable || parentClickable
                )
            } != null

        internal fun matchesEndCallNode(
            viewId: String?,
            text: CharSequence?,
            contentDesc: CharSequence?,
            isNodeOrParentClickable: Boolean
        ): Boolean {
            val normalizedId = viewId?.lowercase() ?: ""
            if (END_CALL_VIEW_ID_TOKENS.any { normalizedId.contains(it) }) return true
            if (!isNodeOrParentClickable) return false
            return matchesEndCallLabel(text) || matchesEndCallLabel(contentDesc)
        }

        internal fun matchesEndCallLabel(raw: CharSequence?): Boolean {
            val value = raw?.toString()?.trim()?.lowercase() ?: return false
            if (value.isEmpty()) return false
            return value == "end" || END_CALL_LABELS.any { value.contains(it) }
        }

        internal fun matchesInCallControlMarker(
            viewId: String?,
            contentDesc: CharSequence?,
            isNodeOrParentClickable: Boolean
        ): Boolean {
            val normalizedId = viewId?.lowercase() ?: ""
            val normalizedDesc = contentDesc?.toString()?.trim()?.lowercase() ?: ""

            if (IN_CALL_CONTROL_TOKENS.any { normalizedId.contains(it) || normalizedDesc.contains(it) }) {
                return true
            }

            // Handle "mute" while ignoring chat-list muted-conversation status icons
            val idHasMute = normalizedId.contains("mute") &&
                !normalizedId.contains("indicator") &&
                !normalizedId.contains("row_mute") &&
                !normalizedId.contains("chat_mute") &&
                !normalizedId.contains("status_mute")
            if (idHasMute) return true

            val descHasMute = normalizedDesc.contains("mute") &&
                !normalizedDesc.contains("muted chat") &&
                !normalizedDesc.contains("notifications muted") &&
                (normalizedDesc != "muted" || isNodeOrParentClickable)
            return descHasMute
        }

        private val CALLER_VIEW_ID_TOKENS = listOf(
            "call_screen_title",
            "name",
            "contact_name",
            "subtitle"
        )

        private val PHONE_CANDIDATE_REGEX = Regex("""^\+?[\d\s\-().]{7,25}$""")
        private val ISO_DATE_REGEX = Regex("""^\d{4}[-/]\d{2}[-/]\d{2}$""")
        private val DATA_SIZE_UNIT_REGEX = Regex(
            """(?:^|[^a-zA-Z])(?:mb|kb)(?:ps|[^a-zA-Z]|$)""",
            RegexOption.IGNORE_CASE
        )
        /** Static WhatsApp / WhatsApp Business UI labels that must NEVER be parsed as a caller name. */
        internal val BLACKLISTED_UI_LABELS = setOf(
            "add status",
            "my status",
            "updates",
            "chats",
            "calls",
            "communities",
            "search",
            "type a message",
            "status",
            "channels",
            "ask meta ai or search",
            "meta ai",
            "business tools",
            "tools",
            "settings",
            "catalog",
            "advertise",
            "broadcast lists",
            "new group",
            "linked devices",
            "starred messages",
            "tap to add status update",
            "recent updates",
            "viewed updates",
            "muted updates",
            "create call link",
            "favorites",
            "all",
            "unread",
            "groups",
            "archive",
            "archived",
            "message",
            "camera",
            "new chat",
            "new call",
            "whatsapp",
            "whatsapp business"
        )

        private val REJECTED_CALLER_SUBSTRINGS = listOf(
            "%",
            "performance",
            "today",
            "yesterday",
            "last ",
            "battery",
            "charging",
            "@"
        )

        internal fun isBlacklistedUiLabel(raw: CharSequence?): Boolean {
            val normalized = raw?.toString()?.trim()?.lowercase()?.replace(Regex("\\s+"), " ") ?: return false
            if (normalized.isEmpty()) return false
            return normalized in BLACKLISTED_UI_LABELS
        }

        internal data class CallerTextCandidate(
            val text: String,
            val hintRank: Int,
            val isPhone: Boolean,
            val isTextView: Boolean,
            val headerBucket: Int,
            val order: Int
        )

        internal fun callerIdHintRank(viewId: String?): Int {
            if (viewId.isNullOrBlank()) return -1
            val normalized = viewId.trim().lowercase()
            for ((index, token) in CALLER_VIEW_ID_TOKENS.withIndex()) {
                if (normalized == "com.whatsapp:id/$token" ||
                    normalized == "com.whatsapp.w4b:id/$token" ||
                    normalized.endsWith(":id/$token")
                ) {
                    return index
                }
            }
            return -1
        }

        internal fun isValidPhoneCandidate(raw: CharSequence?): Boolean {
            val trimmed = raw?.toString()?.trim() ?: return false
            if (trimmed.length !in 7..25) return false
            if (!PHONE_CANDIDATE_REGEX.matches(trimmed)) return false
            if (ISO_DATE_REGEX.matches(trimmed)) return false
            val digitCount = trimmed.count { it.isDigit() }
            return digitCount in 7..15
        }

        private fun isStatusOrTimerText(trimmed: String): Boolean =
            trimmed.matches(TIMER_REGEX) ||
                STATUS_LABELS.any { trimmed.contains(it, ignoreCase = true) } ||
                INCOMING_CALL_PHRASES.any { trimmed.contains(it, ignoreCase = true) } ||
                GENERIC_CALL_HEADER_PHRASES.any { trimmed.contains(it, ignoreCase = true) }

        private fun hasRejectedUiKeyword(trimmed: String): Boolean {
            val lower = trimmed.lowercase()
            return REJECTED_CALLER_SUBSTRINGS.any { lower.contains(it) } ||
                DATA_SIZE_UNIT_REGEX.containsMatchIn(lower)
        }

        internal fun isRejectedCallerText(raw: CharSequence?): Boolean {
            val trimmed = raw?.toString()?.trim() ?: return true
            if (trimmed.isEmpty()) return true
            if (isValidPhoneCandidate(trimmed)) return false
            return trimmed.length > 45 ||
                isBlacklistedUiLabel(trimmed) ||
                isStatusOrTimerText(trimmed) ||
                hasRejectedUiKeyword(trimmed)
        }

        internal fun selectBestCallerCandidate(candidates: List<CallerTextCandidate>): String? {
            if (candidates.isEmpty()) return null

            val hintedCandidate = candidates
                .filter { candidate ->
                    candidate.hintRank >= 0 &&
                        !isBlacklistedUiLabel(candidate.text) &&
                        (candidate.isPhone ||
                            (!isStatusOrTimerText(candidate.text) &&
                                (candidate.hintRank < 3 || !isRejectedCallerText(candidate.text))))
                }
                .minWithOrNull(
                    compareBy<CallerTextCandidate>(
                        { if (it.headerBucket == 2) 1 else 0 },
                        { it.hintRank },
                        { it.headerBucket },
                        { it.order }
                    )
                )
            if (hintedCandidate != null) return hintedCandidate.text

            val phoneCandidate = candidates
                .filter { it.isPhone }
                .minWithOrNull(
                    compareBy<CallerTextCandidate>(
                        { it.headerBucket },
                        { if (it.isTextView) 0 else 1 },
                        { it.order }
                    )
                )
            if (phoneCandidate != null) return phoneCandidate.text

            return candidates
                .filter { it.isTextView && !isRejectedCallerText(it.text) }
                .minWithOrNull(
                    compareBy<CallerTextCandidate>(
                        { it.headerBucket },
                        { it.order }
                    )
                )
                ?.text
        }

        internal fun extractCallerIdentifierInTree(
            root: AccessibilityNodeInfo,
            screenHeightPx: Int = 0
        ): String? {
            val candidates = mutableListOf<CallerTextCandidate>()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val rect = Rect()
            val headerCutoffPx = if (screenHeightPx > 0) (screenHeightPx * 0.45f).toInt() else -1
            var order = 0

            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                val text = node.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    rect.setEmpty()
                    node.getBoundsInScreen(rect)
                    val hasValidBounds = headerCutoffPx > 0 && rect.bottom > rect.top && rect.top >= 0
                    val headerBucket = when {
                        !hasValidBounds -> 1
                        rect.top <= headerCutoffPx -> 0
                        else -> 2
                    }
                    candidates.add(
                        CallerTextCandidate(
                            text = text,
                            hintRank = callerIdHintRank(node.viewIdResourceName),
                            isPhone = isValidPhoneCandidate(text),
                            isTextView = node.className?.contains("TextView") == true,
                            headerBucket = headerBucket,
                            order = order++
                        )
                    )
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }

            return selectBestCallerCandidate(candidates)
        }

        private fun bfsFind(
            root: AccessibilityNodeInfo,
            predicate: (AccessibilityNodeInfo) -> Boolean
        ): AccessibilityNodeInfo? =
            bfsFindWithParentClickable(root) { node, _ -> predicate(node) }

        private fun bfsFindWithParentClickable(
            root: AccessibilityNodeInfo,
            predicate: (node: AccessibilityNodeInfo, parentClickable: Boolean) -> Boolean
        ): AccessibilityNodeInfo? {
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
            queue.add(root to false)
            while (queue.isNotEmpty()) {
                val (node, parentClickable) = queue.removeFirst()
                if (predicate(node, parentClickable)) return node
                val nodeClickable = node.isClickable
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it to nodeClickable) }
                }
            }
            return null
        }
    }
}
