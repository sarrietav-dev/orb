package dev.orb.app

import android.os.Bundle
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import dev.orb.control.OrbControlClient
import dev.orb.gliff.GliffSessionClient
import dev.orb.gliff.KeyStoreCredentialStore
import dev.orb.gliff.SshTransportSpike
import org.json.JSONArray
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Phase 1 screen-first MainActivity:
 * - Returning user connects directly to last selected host/output (no dashboard/chat).
 * - First launch displays Add Computer with explicit SSH host-key fingerprint verification.
 * - Stops video decoding on ON_STOP for battery hygiene.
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
                            // Phase 3 wires voice capture here; Phase 1 stays read-only stream viewer.
                        },
                        onSwitchHost = {
                            teardownSession()
                            showAddHost = true
                        },
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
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

                // Channel 2: Orb control RPC (non-fatal in Phase 1 if orb-host is not running yet)
                try {
                    val ctrlCmd = conn.openExec("orbctl rpc --stdio")
                    val ctrl = OrbControlClient(
                        input = ctrlCmd.inputStream,
                        output = ctrlCmd.outputStream,
                        onEvent = {},
                    )
                    controlClient = ctrl
                    val helloRes = ctrl.hello("android-" + android.os.Build.MODEL)
                    val outArr: JSONArray? = helloRes.optJSONArray("outputs")
                    if (outArr != null) {
                        val names = List(outArr.length()) { outArr.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
                        runOnUiThread { outputs = names }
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
                        if (attempt == connectAttemptId) runOnUiThread { streamState = st }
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
