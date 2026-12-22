package dev.orb.app

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import dev.orb.control.OrbControlClient
import dev.orb.gliff.GliffKeyMapper
import dev.orb.gliff.GliffSessionClient
import dev.orb.gliff.KeyStoreCredentialStore
import dev.orb.gliff.SshTransportSpike
import org.json.JSONArray
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Phase 2 screen-first MainActivity:
 * - Direct touch/mouse/scroll/pinch-zoom/trackpad manual control over Gliff.
 * - Focus-aware soft keyboard: auto-opens ONLY on user click within 1.2s + fresh `editable` focus.
 *   Never auto-opens on `unknown` terminals/Neovim or during agent work.
 * - Single-commit Unicode text via `orbctl input.text`, sticky modifiers with auto-release safety,
 *   and hardware/Bluetooth keyboard passthrough via `GliffKeyMapper`.
 */
class MainActivity : ComponentActivity() {
    private lateinit var store: KeyStoreCredentialStore

    private var activeProfile by mutableStateOf<KeyStoreCredentialStore.HostProfile?>(null)
    private var showAddHost by mutableStateOf(true)
    private var streamState by mutableStateOf<GliffSessionClient.StreamState>(GliffSessionClient.StreamState.Connecting)
    private var cursor by mutableStateOf<GliffSessionClient.CursorSnapshot?>(null)
    private var stats by mutableStateOf<GliffSessionClient.StreamStats?>(null)
    private var outputs by mutableStateOf<List<String>>(emptyList())
    private var selectedOutput by mutableStateOf("auto")
    private var onboardingError by mutableStateOf<String?>(null)

    private var focusEpoch: Long = 0L
    private var focusState: String = "unknown"
    private var sensitiveFocus by mutableStateOf(false)
    private var keyboardVisible by mutableStateOf(false)
    private var noticeMessage by mutableStateOf<String?>(null)
    private var lastUserDesktopClickMs: Long = 0L
    private var modifierSnapshot by mutableStateOf<Map<ModifierKey, StickyKeyState>>(emptyMap())

    private val modifierState = ModifierState { evdev, pressed ->
        gliffClient?.sendKey(evdev, pressed)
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
        store = KeyStoreCredentialStore(this)
        modifierSnapshot = modifierState.snapshot()

        if (intent.getBooleanExtra("openKeyboard", false)) {
            keyboardVisible = true
        }

        // Optional intent launch for reproducible QA (still enforces strict SHA-256 pinning!)
        val intentHost = intent.getStringExtra("host")
        val intentFp = intent.getStringExtra("fingerprint")
        val intentKey = intent.getStringExtra("keyPath")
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
                        sensitiveFocus = sensitiveFocus,
                        keyboardVisible = keyboardVisible,
                        noticeMessage = noticeMessage,
                        modifierStates = modifierSnapshot,
                        onSurfaceReady = { surface ->
                            currentSurface = surface
                            connectSession(prof, surface)
                        },
                        onSurfaceDestroyed = {
                            currentSurface = null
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
                        onOrbClick = {
                            // Phase 3 wires voice capture here; Phase 2 keeps quick manual keyboard toggle.
                            updateKeyboardVisible(!keyboardVisible)
                        },
                        onSwitchHost = {
                            teardownSession()
                            showAddHost = true
                        },
                        onPointerMotion = { x, y -> gliffClient?.sendPointerMotion(x, y) },
                        onPointerButton = { b, p -> gliffClient?.sendPointerButton(b, p) },
                        onPointerAxis = { axis, value, discrete -> gliffClient?.sendPointerAxis(axis, value, discrete) },
                        onUserDesktopClick = {
                            lastUserDesktopClickMs = SystemClock.uptimeMillis()
                            // Strict auto-IME: check focus via host only if not already open.
                            val ctrl = controlClient
                            if (ctrl != null) {
                                thread(start = true, isDaemon = true, name = "orb-focus-check") {
                                    runCatching { ctrl.focusGet() }.onSuccess { f ->
                                        runOnUiThread { applyFocusUpdate(f.optLong("epoch"), f.optString("state", "unknown"), f.optBoolean("sensitive", false)) }
                                    }
                                }
                            }
                        },
                        onUserDesktopTouch = { true },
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
                    )
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Hardware / Bluetooth keyboard passthrough when viewing live desktop.
        val gc = gliffClient
        if (!showAddHost && gc != null && streamState is GliffSessionClient.StreamState.Live) {
            val evdev = GliffKeyMapper.toEvdev(event.keyCode)
            if (evdev != null && event.keyCode != KeyEvent.KEYCODE_BACK && event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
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
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        releaseModifiersSafe()
        keyboardVisible = false
        teardownSession()
    }

    override fun onStart() {
        super.onStart()
        val prof = activeProfile
        val surf = currentSurface
        if (!showAddHost && prof != null && surf != null && gliffClient == null) {
            connectSession(prof, surf)
        }
    }

    private fun updateKeyboardVisible(visible: Boolean) {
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
        // If a non-Shift modifier (Ctrl/Alt/Super) is latched/locked, route single ASCII char as key chord.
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
            thread(start = true, isDaemon = true, name = "orb-input-text") {
                try {
                    ctrl.inputText(text, epoch)
                } catch (e: OrbControlClient.OrbRpcException) {
                    if (e.code == "xwayland_non_ascii_unsupported") {
                        runOnUiThread {
                            noticeMessage = "Non-ASCII text blocked on XWayland window (prevents corruption)"
                        }
                    } else if (e.code == "host_locked") {
                        runOnUiThread { noticeMessage = "Host screen is locked" }
                    } else if (e.code == "stale_focus") {
                        runOnUiThread { noticeMessage = "Focus changed before typing" }
                    }
                } catch (_: Exception) {
                }
            }
        } else if (text.length == 1 && text[0].code in 32..126) {
            // Fallback single ASCII if control RPC isn't installed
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
        if (recentUserClick && state == "editable" && !keyboardVisible) {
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
                val conn = SshTransportSpike.connect(
                    host = profile.host,
                    port = profile.port,
                    user = profile.user,
                    pinnedHostKeySha256 = profile.pinnedHostKeySha256,
                    privateKeyPath = profile.privateKeyPath,
                )
                if (attempt != connectAttemptId) {
                    conn.close()
                    return@thread
                }
                sshConn = conn

                // Channel 2: Orb control RPC (focus observer + safe text injection)
                try {
                    val ctrlCmd = conn.openExec("orbctl rpc --stdio")
                    val ctrl = OrbControlClient(
                        input = ctrlCmd.inputStream,
                        output = ctrlCmd.outputStream,
                        onEvent = { ev ->
                            if (ev.event == "focus.changed" && attempt == connectAttemptId) {
                                val ep = ev.data.optLong("epoch", 0L)
                                val st = ev.data.optString("state", "unknown")
                                val sens = ev.data.optBoolean("sensitive", false)
                                runOnUiThread { applyFocusUpdate(ep, st, sens) }
                            }
                        },
                    )
                    controlClient = ctrl
                    val helloRes = ctrl.hello("android-" + android.os.Build.MODEL)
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
                } catch (_: Exception) {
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
                            runOnUiThread {
                                streamState = st
                                if (st is GliffSessionClient.StreamState.Disconnected) {
                                    releaseModifiersSafe()
                                    keyboardVisible = false
                                }
                            }
                        }
                    },
                    onStreamConfig = {},
                    onCursorPos = { c ->
                        if (attempt == connectAttemptId) runOnUiThread { cursor = c }
                    },
                    onStats = { s ->
                        if (attempt == connectAttemptId) runOnUiThread { stats = s }
                    },
                )
                gliffClient = gc
                gc.start()
            } catch (t: Throwable) {
                if (attempt == connectAttemptId) {
                    runOnUiThread {
                        releaseModifiersSafe()
                        streamState = GliffSessionClient.StreamState.Disconnected(
                            reason = t.message ?: t.javaClass.simpleName,
                            fatal = t.javaClass.simpleName.contains("Transport"),
                        )
                    }
                }
            }
        }
    }

    private fun teardownSession() {
        connectAttemptId++
        releaseModifiersSafe()
        try { gliffClient?.close() } catch (_: Exception) {}
        gliffClient = null
        try { controlClient?.close() } catch (_: Exception) {}
        controlClient = null
        try { sshConn?.close() } catch (_: Exception) {}
        sshConn = null
    }

    private fun sanitizeOutputArg(raw: String): String =
        raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "auto" }
}
