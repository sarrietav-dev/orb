package dev.orb.gliff

import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.Closeable
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Security
import java.util.Base64

/**
 * SSHJ transport spike supporting:
 * - Android API 31+ safe BouncyCastle registration (replaces stripped system `BC` provider)
 * - Strict SHA-256 host-key pinning (rejects unknown and changed host keys)
 * - Ed25519 public-key authentication
 * - Multiple concurrent `exec` channels sharing one SSH connection
 */
object SshTransportSpike {
    @Volatile
    private var bcInstalled = false

    fun ensureBouncyCastle() {
        if (bcInstalled) return
        synchronized(this) {
            if (bcInstalled) return
            // Android ships a stripped BC provider; remove and install bcprov-jdk18on at position 1
            // so Ed25519 and modern SSHJ ciphers work identically on JVM and Android ART.
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.insertProviderAt(BouncyCastleProvider(), 1)
            SecurityUtils.setRegisterBouncyCastle(false)
            bcInstalled = true
        }
    }

    fun sha256Fingerprint(key: PublicKey): String {
        val buf = net.schmizz.sshj.common.Buffer.PlainBuffer()
        buf.putPublicKey(key)
        val digest = MessageDigest.getInstance("SHA-256").digest(buf.compactData)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    class PinnedHostKeyVerifier(private val expectedSha256: String) : HostKeyVerifier {
        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val actual = sha256Fingerprint(key)
            return actual == expectedSha256
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
    }

    class DualChannelConnection(
        val client: SSHClient,
    ) : Closeable {
        fun openExec(command: String): Session.Command {
            val session = client.startSession()
            return session.exec(command)
        }

        override fun close() {
            try { client.disconnect() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    fun fetchHostKeyFingerprint(host: String, port: Int): String {
        ensureBouncyCastle()
        var captured = ""
        val client = SSHClient(DefaultConfig())
        client.connectTimeout = 8_000
        client.timeout = 8_000
        client.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, p: Int, key: PublicKey): Boolean {
                captured = sha256Fingerprint(key)
                // Always refuse during probe so no session is opened before explicit user approval.
                return false
            }
            override fun findExistingAlgorithms(hostname: String, p: Int): List<String> = emptyList()
        })
        try {
            client.connect(host, port)
        } catch (_: Exception) {
            // Expected because verify() intentionally returns false
        } finally {
            try { client.disconnect() } catch (_: Exception) {}
        }
        check(captured.isNotEmpty()) { "Could not read SSH host key from $host:$port" }
        return captured
    }

    internal fun newStreamingClient(): SSHClient {
        // Must be set before connect(): SSHJ starts the keepalive thread in onConnect only if the
        // interval is already > 0. KEEP_ALIVE (not the default HEARTBEAT) notices missing replies.
        val config = DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
        val client = SSHClient(config)
        client.connection.keepAlive.keepAliveInterval = 15
        (client.connection.keepAlive as KeepAliveRunner).maxAliveCount = 3
        return client
    }

    fun connect(
        host: String,
        port: Int,
        user: String,
        pinnedHostKeySha256: String,
        privateKeyPath: String,
        onLog: (level: String, tag: String, message: String) -> Unit = { _, _, _ -> },
    ): DualChannelConnection {
        ensureBouncyCastle()
        val client = newStreamingClient()
        client.timeout = 10_000
        client.connectTimeout = 10_000
        client.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, p: Int, key: PublicKey): Boolean {
                val actual = sha256Fingerprint(key)
                val ok = actual == pinnedHostKeySha256
                if (ok) {
                    onLog("INFO", "SSH", "host key pin matched for $hostname:$p")
                } else {
                    onLog("ERROR", "SSH", "host key pin MISMATCH for $hostname:$p (actual=$actual)")
                }
                return ok
            }
            override fun findExistingAlgorithms(hostname: String, p: Int): List<String> = emptyList()
        })
        val t0 = System.currentTimeMillis()
        onLog("INFO", "SSH", "tcp+handshake start $host:$port")
        client.connect(host, port)
        onLog("INFO", "SSH", "handshake ok in ${System.currentTimeMillis() - t0}ms")
        try {
            val tAuth = System.currentTimeMillis()
            val keyProvider = client.loadKeys(privateKeyPath)
            client.authPublickey(user, keyProvider)
            // Switch from handshake timeout to long-lived streaming mode so idle desktops
            // or Tailscale/cellular jitter never trigger 10s SO_TIMEOUT disconnects.
            client.timeout = 0
            onLog("INFO", "SSH", "auth ok in ${System.currentTimeMillis() - tAuth}ms (timeout=0, keepAlive=15s)")
            return DualChannelConnection(client)
        } catch (t: Throwable) {
            onLog("ERROR", "SSH", "auth failed: ${t.message ?: t.javaClass.simpleName}")
            try { client.disconnect() } catch (_: Exception) {}
            throw t
        }
    }
}
