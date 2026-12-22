package dev.orb.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.orb.control.OrbControlClient
import dev.orb.gliff.GliffKeyMapper
import dev.orb.gliff.GliffSessionClient
import dev.orb.gliff.KeyStoreCredentialStore
import dev.orb.gliff.SshTransportSpike
import org.json.JSONArray
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Phase 3 screen-first MainActivity:
 * - Direct touch/mouse/scroll/pinch-zoom/trackpad manual control over Gliff.
 * - Focus-aware soft keyboard with strict editable-only auto-open & modifier auto-release.
 * - Voice-first Orb overlay backed by Rust `orb-host` + mediated MCP gateway:
 *   - On-device SpeechRecognizer preferred (API 31+), explicit consent for network fallback.
 *   - RECORD_AUDIO requested ONLY on first Orb tap.
 *   - Touching desktop during active agent work immediately revokes lease via `input.takeover`
 *     and never replays the interrupting tap.
 */
class MainActivity : ComponentActivity() {
    private lateinit var store: KeyStoreCredentialStore
    private lateinit var voiceController: VoiceCaptureController
    private lateinit var deviceId: String

    private var activeProfile by mutableStateOf<KeyStoreCredentialStore.HostProfile?>(null)
    private var showAddHost by mutableStateOf(true)
    private var streamState by mutableStateOf<GliffSessionClient.StreamState>(GliffSessionClient.StreamState.Connecting)
    private var cursor by mutableStateOf<GliffSessionClient.CursorSnapshot?>(null)
    private var stats by mutableStateOf<GliffSessionClient.StreamStats?>(null)
    private var outputs by mutableStateOf<List<String>>(emptyList())
    private var selectedOutput by mutableStateOf("auto")
    private var activeAgent by mutableStateOf("")
    private var onboardingError by mutableStateOf<String?>(null)

    private var focusEpoch: Long = 0L
    private var focusState: String = "unknown"
    private var sensitiveFocus by mutableStateOf(false)
    private var keyboardVisible by mutableStateOf(false)
    private var noticeMessage by mutableStateOf<String?>(null)
    private var lastUserDesktopClickMs: Long = 0L
    private var modifierSnapshot by mutableStateOf<Map<ModifierKey, StickyKeyState>>(emptyMap())

    private var orbState by mutableStateOf<OrbStateMachine.State>(OrbStateMachine.State.Idle)
    private var busyConflictPrompt by mutableStateOf<String?>(null)
    private var reviewBeforeSend by mutableStateOf(true)
    private var sendLogsToHost by mutableStateOf(false)
    private var showNetworkSpeechConsent by mutableStateOf(false)
    private var networkSpeechAllowed = false
    private var pendingAutoSubmitTask: String? = null
    private var lastStatsLogMs: Long = 0L

    private val inputTextExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orb-input-text").apply { isDaemon = true }
    }

    private val logForwarder = ClientLogForwarder { entries ->
        val ctrl = controlClient ?: return@ClientLogForwarder false
        try {
            ctrl.clientLog(deviceId, entries)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private val orbMachine: OrbStateMachine = OrbStateMachine(
        onTakeoverRequested = {
            releaseModifiersSafe()
            val ctrl = controlClient
            if (ctrl != null) {
                thread(start = true, isDaemon = true, name = "orb-takeover") {
                    runCatching { ctrl.inputTakeover("user_touch") }.onSuccess { res ->
                        val tid = res.optString("revoked_task_id", "").ifBlank { null }
                        runOnUiThread {
                            orbMachine.onTakeoverAcked(tid)
                            syncOrbUi()
                        }
                    }.onFailure {
                        runOnUiThread {
                            orbMachine.onTakeoverAcked(null)
                            syncOrbUi()
                        }
                    }
                }
            } else {
                orbMachine.onTakeoverAcked(null)
            }
        },
    )

    private val modifierState = ModifierState { evdev, pressed ->
        gliffClient?.sendKey(evdev, pressed)
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            beginVoiceListening()
        } else {
            orbMachine.openTypedInput("")
            syncOrbUi()
            noticeMessage = "Microphone denied — type your task instead"
        }
    }

    @Volatile
    private var currentSurface: Surface? = null
    private var sshConn: SshTransportSpike.DualChannelConnection? = null
    private var gliffClient: GliffSessionClient? = null
    private var controlClient: OrbControlClient? = null
    private var connectAttemptId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        store = KeyStoreCredentialStore(this)
        deviceId = "android-" + android.os.Build.MODEL.filter { it.isLetterOrDigit() || it == '-' }.ifBlank { "device" }
        modifierSnapshot = modifierState.snapshot()

        val prefs = getSharedPreferences("orb_ui_prefs", MODE_PRIVATE)
        reviewBeforeSend = prefs.getBoolean("review_before_send", true)
        sendLogsToHost = prefs.getBoolean("send_logs_to_host", false)
        networkSpeechAllowed = prefs.getBoolean("allow_network_speech", false)
        orbMachine.reviewBeforeSend = reviewBeforeSend
        logForwarder.setEnabled(sendLogsToHost)
        if (sendLogsToHost) {
            logForwarder.info("Lifecycle", "onCreate device=$deviceId")
        }

        voiceController = VoiceCaptureController(
            context = this,
            onPartial = { p ->
                runOnUiThread {
                    orbMachine.onPartialTranscript(p)
                    syncOrbUi()
                }
            },
            onFinal = { finalText ->
                runOnUiThread {
                    val autoPrompt = orbMachine.onFinalTranscript(finalText)
                    syncOrbUi()
                    if (autoPrompt != null) {
                        submitAgentTask(autoPrompt, replace = false)
                    }
                }
            },
            onError = { msg ->
                runOnUiThread {
                    orbMachine.openTypedInput("")
                    syncOrbUi()
                    noticeMessage = msg
                }
            },
        )

        // Extras are honoured only via the DUMP-protected QA alias; MainActivity is exported.
        val qaLaunch = QaLaunch.isAllowed(intent.component?.className)
        if (qaLaunch && intent.getBooleanExtra("openKeyboard", false)) {
            keyboardVisible = true
        }
        pendingAutoSubmitTask = if (qaLaunch) intent.getStringExtra("submitTask")?.takeIf { it.isNotBlank() } else null

        // Optional intent launch for reproducible QA (still enforces strict SHA-256 pinning!)
        val intentHost = if (qaLaunch) intent.getStringExtra("host") else null
        val intentFp = if (qaLaunch) intent.getStringExtra("fingerprint") else null
        val intentKey = if (qaLaunch) intent.getStringExtra("keyPath") else null
        if (!intentHost.isNullOrBlank() && !intentFp.isNullOrBlank() && !intentKey.isNullOrBlank()) {
            val profile = KeyStoreCredentialStore.HostProfile(
                id = "intent-" + UUID.randomUUID().toString().take(8),
                label = intent.getStringExtra("label") ?: intentHost,
                host = intentHost,
                port = intent.getIntExtra("port", 22),
                user = intent.getStringExtra("user") ?: "sebas",
                pinnedHostKeySha256 = intentFp,
                output = intent.getStringExtra("output") ?: "auto",
                privateKeyPath = intentKey,
            )
            selectedOutput = profile.output
            activeProfile = profile
            showAddHost = false
        } else {
            val hosts = store.loadHosts()
            val lastId = store.lastHostId()
            val last = hosts.firstOrNull { it.id == lastId } ?: hosts.firstOrNull()
            if (last != null) {
                activeProfile = last
                selectedOutput = last.output
                showAddHost = false
            }
        }

        setContent {
            OrbTheme {
                LaunchedEffect(showAddHost) {
                    applySystemBarsMode(!showAddHost)
                }
                val prof = activeProfile
                if (showAddHost || prof == null) {
                    AddComputerScreen(
                        existingHosts = store.loadHosts(),
                        store = store,
                        initialError = onboardingError,
                        onConnect = { chosen ->
                            onboardingError = null
                            activeProfile = chosen
                            selectedOutput = chosen.output
                            store.setLastHostId(chosen.id)
                            showAddHost = false
                            currentSurface?.let { connectSession(chosen, it) }
                        },
                    )
                } else {
                    DesktopViewerScreen(
                        hostLabel = prof.label,
                        streamState = streamState,
                        cursor = cursor,
                        stats = stats,
                        outputs = outputs,
                        selectedOutput = selectedOutput,
                        activeAgent = activeAgent,
                        sensitiveFocus = sensitiveFocus,
                        keyboardVisible = keyboardVisible,
                        noticeMessage = noticeMessage,
                        modifierStates = modifierSnapshot,
                        orbState = orbState,
                        busyConflictPrompt = busyConflictPrompt,
                        reviewBeforeSend = reviewBeforeSend,
                        sendLogsToHost = sendLogsToHost,
                        onSurfaceReady = { surface ->
                            currentSurface = surface
                            logForwarder.info("Surface", "available")
                            connectSession(prof, surface)
                        },
                        onSurfaceDestroyed = {
                            currentSurface = null
                            logForwarder.info("Surface", "destroyed")
                            teardownSession()
                        },
                        onReconnect = {
                            currentSurface?.let { connectSession(prof, it) }
                        },
                        onDisconnect = {
                            teardownSession()
                            streamState = GliffSessionClient.StreamState.Disconnected("Disconnected by user")
                        },
                        onSelectOutput = { newOut ->
                            selectedOutput = newOut
                            val updated = prof.copy(output = newOut)
                            activeProfile = updated
                            currentSurface?.let { connectSession(updated, it) }
                        },
                        onOrbClick = { handleOrbTap() },
                        onSwitchHost = {
                            teardownSession()
                            showAddHost = true
                        },
                        onPointerMotion = { x, y -> gliffClient?.sendPointerMotion(x, y) },
                        onPointerButton = { b, p -> gliffClient?.sendPointerButton(b, p) },
                        onPointerAxis = { axis, value, discrete, stop -> gliffClient?.sendPointerAxis(axis, value, discrete, stop) },
                        onUserDesktopClick = {
                            lastUserDesktopClickMs = SystemClock.uptimeMillis()
                            val ctrl = controlClient
                            if (ctrl != null && !orbMachine.hasActiveAgentLease()) {
                                thread(start = true, isDaemon = true, name = "orb-focus-check") {
                                    runCatching { ctrl.focusGet() }.onSuccess { f ->
                                        runOnUiThread { applyFocusUpdate(f.optLong("epoch"), f.optString("state", "unknown"), f.optBoolean("sensitive", false)) }
                                    }
                                }
                            }
                        },
                        onUserDesktopTouch = {
                            val allowed = orbMachine.onDesktopTouch()
                            syncOrbUi()
                            allowed
                        },
                        onSetKeyboardVisible = { visible -> updateKeyboardVisible(visible) },
                        onCommitText = { text -> handleCommittedText(text) },
                        onKeyTap = { evdev -> sendKeyTap(evdev) },
                        onToggleModifier = { mod ->
                            modifierState.toggle(mod)
                            modifierSnapshot = modifierState.snapshot()
                        },
                        onSendChord = { mods, target ->
                            modifierState.sendChord(mods, target)
                            modifierSnapshot = modifierState.snapshot()
                        },
                        onClearNotice = { noticeMessage = null },
                        onOpenTypedTask = {
                            voiceController.stop()
                            orbMachine.openTypedInput("")
                            syncOrbUi()
                        },
                        onToggleReviewBeforeSend = { enabled ->
                            reviewBeforeSend = enabled
                            orbMachine.reviewBeforeSend = enabled
                            prefs.edit().putBoolean("review_before_send", enabled).apply()
                        },
                        onToggleSendLogsToHost = { enabled ->
                            sendLogsToHost = enabled
                            prefs.edit().putBoolean("send_logs_to_host", enabled).apply()
                            logForwarder.setEnabled(enabled)
                            if (enabled) {
                                logForwarder.info("Logs", "enabled by user")
                                logForwarder.flushAsync()
                            }
                        },
                        onCancelListening = {
                            voiceController.stop()
                            orbMachine.cancelLocalInput()
                            syncOrbUi()
                        },
                        onSubmitPrompt = { prompt, replace -> submitAgentTask(prompt, replace) },
                        onCancelReview = {
                            orbMachine.cancelLocalInput()
                            syncOrbUi()
                        },
                        onStopTask = { stopAgentTask() },
                        onResumeTask = { resumeAgentTask() },
                        onApproveAction = { tid, aid, approveOnce -> sendApprovalDecision(tid, aid, approveOnce) },
                        onAnswerClarification = { tid, answer -> sendClarification(tid, answer) },
                        onDismissTransientOrb = {
                            orbMachine.dismissTransientBanner()
                            syncOrbUi()
                        },
                        onDismissBusyConflict = {
                            orbMachine.dismissBusyConflict()
                            syncOrbUi()
                        },
                    )
                }

                if (showNetworkSpeechConsent) {
                    AlertDialog(
                        onDismissRequest = { showNetworkSpeechConsent = false },
                        containerColor = OrbColors.SurfaceElevated,
                        title = { Text("Enable network speech?", color = OrbColors.TextPrimary) },
                        text = {
                            Text(
                                "On-device speech recognition isn't available on this device. Allow Android's network speech service, or type your task directly?",
                                color = OrbColors.TextSecondary,
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                showNetworkSpeechConsent = false
                                networkSpeechAllowed = true
                                prefs.edit().putBoolean("allow_network_speech", true).apply()
                                beginVoiceListening()
                            }) { Text("Allow Network Speech") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showNetworkSpeechConsent = false
                                orbMachine.openTypedInput("")
                                syncOrbUi()
                            }) { Text("Type Instead") }
                        },
                    )
                }
            }
        }
    }

    private fun syncOrbUi() {
        val next = orbMachine.state
        if (next::class != orbState::class) {
            val tid = when (next) {
                is OrbStateMachine.State.Processing -> " task=${next.taskId}"
                is OrbStateMachine.State.Approval -> " task=${next.taskId}"
                is OrbStateMachine.State.Clarification -> " task=${next.taskId}"
                is OrbStateMachine.State.TakeoverPaused -> " task=${next.taskId} acked=${next.acked}"
                else -> ""
            }
            logForwarder.info("Orb", "state=${next::class.simpleName}$tid")
        }
        orbState = next
        busyConflictPrompt = orbMachine.busyConflictPrompt
    }

    private fun handleOrbTap() {
        when (orbMachine.state) {
            is OrbStateMachine.State.Approval -> {
                noticeMessage = "Tap Approve once or Deny on the confirmation dialog"
            }
            is OrbStateMachine.State.Listening -> {
                voiceController.stop()
                orbMachine.cancelLocalInput()
                syncOrbUi()
            }
            is OrbStateMachine.State.Processing -> {
                // Status pill opens the Stop/events drawer; tapping Orb directly opens quick typed input.
                orbMachine.openTypedInput("")
                syncOrbUi()
            }
            else -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    beginVoiceListening()
                } else {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
    }

    private fun beginVoiceListening() {
        val onDevice = voiceController.isOnDeviceAvailable()
        logForwarder.info("Voice", "begin listening onDevice=$onDevice allowNetwork=$networkSpeechAllowed")
        if (!onDevice && !networkSpeechAllowed) {
            showNetworkSpeechConsent = true
            return
        }
        if (orbMachine.startListening()) {
            syncOrbUi()
            voiceController.start(allowNetworkFallback = networkSpeechAllowed)
        }
    }

    private fun submitAgentTask(prompt: String, replace: Boolean) {
        val ctrl = controlClient
        if (ctrl == null) {
            noticeMessage = "Host control channel not connected"
            return
        }
        val clientTaskId = "ct-" + UUID.randomUUID().toString().take(12)
        orbMachine.dismissBusyConflict()
        orbMachine.onTaskSubmitted("pending", "Submitting task…")
        syncOrbUi()
        thread(start = true, isDaemon = true, name = "orb-task-submit") {
            try {
                val res = ctrl.taskSubmit(prompt, clientTaskId, deviceId, replace)
                val tid = res.optString("task_id", "task")
                runOnUiThread {
                    orbMachine.onTaskSubmitted(tid, "Starting agent task…")
                    syncOrbUi()
                }
            } catch (e: OrbControlClient.OrbRpcException) {
                runOnUiThread {
                    if (e.code == "conflict") {
                        orbMachine.onBusyConflict(prompt)
                        syncOrbUi()
                    } else {
                        orbMachine.onHostEvent("task.failed", null, org.json.JSONObject().put("message", e.message))
                        syncOrbUi()
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    orbMachine.onHostEvent("task.failed", null, org.json.JSONObject().put("message", t.message ?: "Submit failed"))
                    syncOrbUi()
                }
            }
        }
    }

    private fun stopAgentTask() {
        val ctrl = controlClient ?: return
        orbMachine.resetToIdle()
        syncOrbUi()
        thread(start = true, isDaemon = true, name = "orb-task-cancel") {
            runCatching { ctrl.taskCancel() }
        }
    }

    private fun resumeAgentTask() {
        val ctrl = controlClient ?: return
        thread(start = true, isDaemon = true, name = "orb-task-resume") {
            runCatching { ctrl.taskResume() }.onSuccess { res ->
                val tid = res.optString("task_id", "")
                runOnUiThread {
                    orbMachine.onTaskSubmitted(tid, "Resumed by user")
                    syncOrbUi()
                }
            }.onFailure {
                runOnUiThread {
                    orbMachine.resetToIdle()
                    syncOrbUi()
                }
            }
        }
    }

    private fun sendApprovalDecision(taskId: String, actionId: String, approveOnce: Boolean) {
        logForwarder.info("Approval", "respond task=$taskId action=$actionId approveOnce=$approveOnce")
        val ctrl = controlClient ?: return
        thread(start = true, isDaemon = true, name = "orb-approval") {
            runCatching { ctrl.approvalRespond(actionId, taskId, deviceId, approveOnce) }.onFailure { t ->
                runOnUiThread { noticeMessage = "Approval response failed: ${t.message}" }
            }
        }
    }

    private fun sendClarification(taskId: String, answer: String) {
        val ctrl = controlClient ?: return
        orbMachine.onTaskSubmitted(taskId, "Clarification sent")
        syncOrbUi()
        thread(start = true, isDaemon = true, name = "orb-clarify") {
            runCatching { ctrl.clarificationRespond(taskId, answer) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val gc = gliffClient
        if (!showAddHost && gc != null && streamState is GliffSessionClient.StreamState.Live && orbState !is OrbStateMachine.State.Reviewing && orbState !is OrbStateMachine.State.Clarification) {
            if (event.keyCode != KeyEvent.KEYCODE_BACK && event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
                @Suppress("DEPRECATION")
                val chars = event.characters
                @Suppress("DEPRECATION")
                if (event.action == KeyEvent.ACTION_MULTIPLE && !chars.isNullOrEmpty()) {
                    handleCommittedText(chars)
                    return true
                }
                val hasNonShift = event.isCtrlPressed || event.isAltPressed || event.isMetaPressed || modifierState.hasActiveNonShiftModifier()
                val evdev = GliffKeyMapper.toEvdev(event.keyCode)
                if (!hasNonShift && (evdev == null || event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD)) {
                    val printable = RemoteImeProxyView.extractPrintableText(
                        action = event.action,
                        unicodeChar = event.unicodeChar,
                        characters = chars,
                        hasNonShiftModifier = false,
                    )
                    if (printable != null) {
                        if (event.repeatCount == 0) {
                            handleCommittedText(printable)
                        }
                        return true
                    }
                    if (RemoteImeProxyView.isPrintableKeyUp(event.action, event.unicodeChar, hasNonShiftModifier = false)) {
                        return true
                    }
                }
                if (evdev != null) {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                            gc.sendKey(evdev, true)
                        }
                        KeyEvent.ACTION_UP -> {
                            gc.sendKey(evdev, false)
                            if (evdev !in listOf(GliffKeyMapper.KEY_LEFTCTRL, GliffKeyMapper.KEY_LEFTALT, GliffKeyMapper.KEY_LEFTMETA, GliffKeyMapper.KEY_LEFTSHIFT)) {
                                modifierState.consumeLatched()
                                modifierSnapshot = modifierState.snapshot()
                            }
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        logForwarder.info("Lifecycle", "onStop")
        if (sendLogsToHost) {
            thread(start = true, isDaemon = true, name = "orb-log-stop-flush") {
                runCatching { logForwarder.flushNow() }
            }
        }
        voiceController.stop()
        releaseModifiersSafe()
        keyboardVisible = false
        teardownSession()
    }

    override fun onDestroy() {
        inputTextExecutor.shutdownNow()
        logForwarder.shutdown()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        logForwarder.info("Lifecycle", "onStart")
        val prof = activeProfile
        val surf = currentSurface
        if (!showAddHost && prof != null && surf != null && gliffClient == null) {
            connectSession(prof, surf)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBarsMode(!showAddHost)
        }
    }

    private fun applySystemBarsMode(immersive: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun updateKeyboardVisible(visible: Boolean) {
        logForwarder.info("IME", "keyboardVisible=$visible")
        if (!visible) {
            releaseModifiersSafe()
        }
        keyboardVisible = visible
    }

    private fun releaseModifiersSafe() {
        modifierState.releaseAll()
        modifierSnapshot = modifierState.snapshot()
    }

    private fun sendKeyTap(evdev: Long) {
        val gc = gliffClient ?: return
        gc.sendKey(evdev, true)
        gc.sendKey(evdev, false)
        modifierState.consumeLatched()
        modifierSnapshot = modifierState.snapshot()
    }

    private fun handleCommittedText(text: String) {
        if (text.isEmpty()) return
        if (modifierState.hasActiveNonShiftModifier() && text.length == 1) {
            val ch = text[0].uppercaseChar()
            val keyCode = KeyEvent.keyCodeFromString("KEYCODE_$ch")
            val evdev = if (keyCode != KeyEvent.KEYCODE_UNKNOWN) GliffKeyMapper.toEvdev(keyCode) else null
            if (evdev != null) {
                sendKeyTap(evdev)
                return
            }
        }
        val ctrl = controlClient
        val epoch = if (focusEpoch > 0L) focusEpoch else null
        if (ctrl != null) {
            inputTextExecutor.execute {
                try {
                    ctrl.inputText(text, epoch)
                } catch (e: OrbControlClient.OrbRpcException) {
                    logForwarder.warn("IME", "input.text error code=${e.code} bytes=${text.toByteArray(Charsets.UTF_8).size}")
                    if (e.code == "xwayland_non_ascii_unsupported") {
                        runOnUiThread { noticeMessage = "Non-ASCII text blocked on XWayland window (prevents corruption)" }
                    } else if (e.code == "host_locked") {
                        runOnUiThread { noticeMessage = "Host screen is locked" }
                    } else if (e.code == "stale_focus") {
                        runOnUiThread { noticeMessage = "Focus changed before typing" }
                    }
                } catch (t: Throwable) {
                    logForwarder.warn("IME", "input.text failed: ${t.javaClass.simpleName}")
                }
            }
        } else if (text.length == 1 && text[0].code in 32..126) {
            val ch = text[0].uppercaseChar()
            val kc = KeyEvent.keyCodeFromString("KEYCODE_$ch")
            GliffKeyMapper.toEvdev(kc)?.let { sendKeyTap(it) }
        }
    }

    private fun applyFocusUpdate(epoch: Long, state: String, sensitive: Boolean) {
        val epochChanged = epoch != focusEpoch
        focusEpoch = epoch
        focusState = state
        sensitiveFocus = sensitive
        if (epochChanged) {
            releaseModifiersSafe()
        }
        val recentUserClick = (SystemClock.uptimeMillis() - lastUserDesktopClickMs) <= 1200L
        if (recentUserClick && state == "editable" && !keyboardVisible && !orbMachine.hasActiveAgentLease()) {
            keyboardVisible = true
        }
    }

    private fun connectSession(profile: KeyStoreCredentialStore.HostProfile, surface: Surface) {
        teardownSession()
        val attempt = ++connectAttemptId
        streamState = GliffSessionClient.StreamState.Connecting

        thread(start = true, isDaemon = true, name = "orb-connect-$attempt") {
            try {
                if (profile.privateKeyPath.isBlank() || !File(profile.privateKeyPath).exists()) {
                    throw IllegalStateException("Missing Ed25519 private key for ${profile.label}")
                }
                logForwarder.info("SSH", "connecting to ${profile.user}@${profile.host}:${profile.port}")
                val conn = SshTransportSpike.connect(
                    host = profile.host,
                    port = profile.port,
                    user = profile.user,
                    pinnedHostKeySha256 = profile.pinnedHostKeySha256,
                    privateKeyPath = profile.privateKeyPath,
                    onLog = { lvl, tag, msg -> logForwarder.log(lvl, tag, msg) },
                )
                if (attempt != connectAttemptId) {
                    conn.close()
                    return@thread
                }
                sshConn = conn
                logForwarder.info("SSH", "authenticated (streaming timeout=0, keepalive=15s)")

                // Channel 2: Orb control RPC (focus, safe text, tasks, approvals, takeover)
                try {
                    val ctrlCmd = conn.openExec(
                        "PATH=\"\$HOME/.local/bin:/usr/local/bin:\$PATH\" XDG_RUNTIME_DIR=\"\${XDG_RUNTIME_DIR:-/run/user/\$(id -u)}\" orbctl rpc --stdio",
                    )
                    var ctrlRef: OrbControlClient? = null
                    val ctrl = OrbControlClient(
                        input = ctrlCmd.inputStream,
                        output = ctrlCmd.outputStream,
                        onEvent = { ev ->
                            if (attempt != connectAttemptId) return@OrbControlClient
                            if (ev.event == "focus.changed") {
                                val ep = ev.data.optLong("epoch", 0L)
                                val st = ev.data.optString("state", "unknown")
                                val sens = ev.data.optBoolean("sensitive", false)
                                runOnUiThread { applyFocusUpdate(ep, st, sens) }
                            } else {
                                runOnUiThread {
                                    orbMachine.onHostEvent(ev.event, ev.taskId, ev.data)
                                    syncOrbUi()
                                }
                            }
                        },
                        onClosed = {
                            if (controlClient === ctrlRef) {
                                logForwarder.warn("Control", "channel closed")
                                controlClient = null
                            }
                        },
                        onLog = { lvl, tag, msg -> logForwarder.log(lvl, tag, msg) },
                    )
                    ctrlRef = ctrl
                    val helloRes = try {
                        ctrl.hello(deviceId)
                    } catch (t: Throwable) {
                        try { ctrl.close() } catch (_: Exception) {}
                        throw t
                    }
                    controlClient = ctrl
                    val selectedAgent = helloRes.optString("agent_selected", "")
                    if (selectedAgent.isNotBlank()) {
                        runOnUiThread { activeAgent = selectedAgent }
                    }
                    logForwarder.info("Control", "hello ok phase=${helloRes.optInt("phase", 0)} agent=${selectedAgent.ifBlank { "?" }}")
                    logForwarder.flushAsync()
                    val outArr: JSONArray? = helloRes.optJSONArray("outputs")
                    if (outArr != null) {
                        val names = List(outArr.length()) { outArr.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
                        runOnUiThread { outputs = names }
                    }
                    helloRes.optJSONObject("focus")?.let { f ->
                        runOnUiThread {
                            focusEpoch = f.optLong("epoch", 0L)
                            focusState = f.optString("state", "unknown")
                            sensitiveFocus = f.optBoolean("sensitive", false)
                        }
                    }
                } catch (e: Exception) {
                    logForwarder.warn("Control", "unavailable: ${e.message ?: e.javaClass.simpleName}")
                    // Stream viewer remains usable even when orb-host isn't installed yet.
                }

                // Channel 1: Gliff Single420 H.264 stream (no PTY, separate stderr)
                val outArg = sanitizeOutputArg(selectedOutput)
                val gliffCmd = conn.openExec("gliff-server --stdio --low-bandwidth --output $outArg")
                val gc = GliffSessionClient(
                    command = gliffCmd,
                    surface = surface,
                    onState = { st ->
                        if (attempt == connectAttemptId) {
                            when (st) {
                                is GliffSessionClient.StreamState.Connecting -> logForwarder.info("Gliff", "connecting output=$outArg")
                                is GliffSessionClient.StreamState.Live -> logForwarder.info("Gliff", "live ${st.output} ${st.width}x${st.height}")
                                is GliffSessionClient.StreamState.Disconnected -> logForwarder.warn("Gliff", "disconnected fatal=${st.fatal}: ${st.reason}")
                            }
                            runOnUiThread {
                                streamState = st
                                if (st is GliffSessionClient.StreamState.Live) {
                                    pendingAutoSubmitTask?.let { taskPrompt ->
                                        pendingAutoSubmitTask = null
                                        submitAgentTask(taskPrompt, replace = false)
                                    }
                                } else if (st is GliffSessionClient.StreamState.Disconnected) {
                                    voiceController.stop()
                                    releaseModifiersSafe()
                                    keyboardVisible = false
                                }
                            }
                        }
                    },
                    onStreamConfig = { cfg ->
                        logForwarder.info("Gliff", "config ${cfg.width}x${cfg.height} scale=${cfg.scaleMilli} pipe=${cfg.pipeline}")
                    },
                    onCursorPos = { c ->
                        if (attempt == connectAttemptId) runOnUiThread { cursor = c }
                    },
                    onStats = { s ->
                        val now = SystemClock.uptimeMillis()
                        if (now - lastStatsLogMs >= 10_000L) {
                            lastStatsLogMs = now
                            logForwarder.info("Gliff", "stats fps=${s.fps} frames=${s.framesDecoded} pipe=${s.pipeline}")
                        }
                        if (attempt == connectAttemptId) runOnUiThread { stats = s }
                    },
                    onLog = { lvl, tag, msg -> logForwarder.log(lvl, tag, msg) },
                )
                gliffClient = gc
                gc.start()
            } catch (t: Throwable) {
                logForwarder.error("SSH", "connect failed: ${t.message ?: t.javaClass.simpleName}")
                if (attempt == connectAttemptId) {
                    runOnUiThread {
                        releaseModifiersSafe()
                        streamState = GliffSessionClient.StreamState.Disconnected(
                            reason = t.message ?: t.javaClass.simpleName,
                            fatal = (t.message?.contains("verify", ignoreCase = true) == true) ||
                                (t.message?.contains("host key", ignoreCase = true) == true),
                        )
                    }
                }
            }
        }
    }

    private fun teardownSession() {
        connectAttemptId++
        voiceController.stop()
        releaseModifiersSafe()
        val oldGliff = gliffClient
        gliffClient = null
        val oldCtrl = controlClient
        controlClient = null
        val oldSsh = sshConn
        sshConn = null
        if (oldGliff != null || oldCtrl != null || oldSsh != null) {
            thread(start = true, isDaemon = true, name = "orb-teardown") {
                try { oldGliff?.close() } catch (_: Exception) {}
                try { oldCtrl?.close() } catch (_: Exception) {}
                try { oldSsh?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun sanitizeOutputArg(raw: String): String =
        raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "auto" }
}
