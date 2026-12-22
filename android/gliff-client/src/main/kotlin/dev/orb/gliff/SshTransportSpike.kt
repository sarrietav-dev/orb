package dev.orb.gliff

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

    fun connect(
        host: String,
        port: Int,
        user: String,
        pinnedHostKeySha256: String,
        privateKeyPath: String,
    ): DualChannelConnection {
        ensureBouncyCastle()
        val client = SSHClient(DefaultConfig())
        client.timeout = 10_000
        client.connectTimeout = 10_000
        client.addHostKeyVerifier(PinnedHostKeyVerifier(pinnedHostKeySha256))
        client.connect(host, port)
        try {
            val keyProvider = client.loadKeys(privateKeyPath)
            client.authPublickey(user, keyProvider)
            return DualChannelConnection(client)
        } catch (t: Throwable) {
            try { client.disconnect() } catch (_: Exception) {}
            throw t
        }
    }
}
