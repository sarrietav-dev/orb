package dev.orb.gliff

import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Base64

/**
 * In-app Ed25519 key generation, clipboard/PEM normalization, and upfront SSHJ validation.
 *
 * Fixes real-world phone onboarding errors:
 * - Collapsed newlines when pasting OpenSSH PEM keys through Android/Samsung clipboards
 *   ("No provider available for unknown key file").
 * - Accidental `.pub` pastes or empty keys ("Missing Ed25519 private key").
 * - Avoids transferring private keys at all via one-tap on-device key generation.
 */
object SshKeyTools {
    data class GeneratedKeyPair(
        val privateKeyPem: String,
        val publicKeyLine: String,
    )

    data class NormalizedKey(
        val privateKeyPem: String,
        val publicKeyLine: String,
    )

    private val PEM_REGEX = Regex(
        """-----BEGIN ([A-Z0-9 ]+)-----(.+?)-----END \1-----""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    fun generateEd25519KeyPair(comment: String = "orb-android"): GeneratedKeyPair {
        SshTransportSpike.ensureBouncyCastle()
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = pair.private as Ed25519PrivateKeyParameters
        val pub = pair.public as Ed25519PublicKeyParameters

        val openSshPrivBytes = OpenSSHPrivateKeyUtil.encodePrivateKey(priv)
        val privateKeyPem = wrapPem("OPENSSH PRIVATE KEY", openSshPrivBytes)
        val publicKeyLine = encodeOpenSshEd25519PublicKey(pub.encoded, comment)
        return GeneratedKeyPair(privateKeyPem = privateKeyPem, publicKeyLine = publicKeyLine)
    }

    /**
     * Repairs common Android copy-paste formatting damage (CRLF, leading/trailing spaces,
     * collapsed single-line PEM bodies), rejects public keys or blank inputs clearly,
     * and verifies SSHJ can actually parse the key before saving/connecting.
     */
    fun normalizeAndValidatePrivateKeyPem(
        raw: String,
        comment: String = "orb-android",
    ): Result<NormalizedKey> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("Paste an Ed25519 private key or tap Generate Key first."),
            )
        }
        if (trimmed.startsWith("ssh-ed25519") ||
            trimmed.startsWith("ssh-rsa") ||
            trimmed.startsWith("ecdsa-sha2-")
        ) {
            return Result.failure(
                IllegalArgumentException(
                    "That is a public key (.pub). Paste the private key (-----BEGIN OPENSSH PRIVATE KEY-----) or tap Generate Key.",
                ),
            )
        }

        val normalizedLines = trimmed
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .lines()
            .joinToString("\n") { it.trim() }

        val match = PEM_REGEX.find(normalizedLines)
            ?: return Result.failure(
                IllegalArgumentException(
                    "Invalid private key format. Expected -----BEGIN OPENSSH PRIVATE KEY----- ... -----END OPENSSH PRIVATE KEY-----.",
                ),
            )

        val pemLabel = match.groupValues[1].trim()
        val bodyBase64 = match.groupValues[2].filterNot { it.isWhitespace() }
        if (bodyBase64.isEmpty()) {
            return Result.failure(IllegalArgumentException("Private key body is empty."))
        }

        val wrappedBody = bodyBase64.chunked(70).joinToString("\n")
        val normalizedPem = "-----BEGIN $pemLabel-----\n$wrappedBody\n-----END $pemLabel-----\n"

        return try {
            SshTransportSpike.ensureBouncyCastle()
            val client = SSHClient(DefaultConfig())
            val keyProvider = client.loadKeys(normalizedPem, null, null)
            val pubKey: PublicKey = keyProvider.public
            val pubLine = encodeSshjPublicKey(pubKey, comment)
            Result.success(NormalizedKey(privateKeyPem = normalizedPem, publicKeyLine = pubLine))
        } catch (t: Throwable) {
            val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            val hint = if (detail.contains("passphrase", ignoreCase = true) || detail.contains("encrypted", ignoreCase = true)) {
                "Key appears passphrase-protected. Use an unencrypted Ed25519 key or tap Generate Key."
            } else {
                "Could not parse private key: $detail"
            }
            Result.failure(IllegalArgumentException(hint, t))
        }
    }

    private fun wrapPem(label: String, derOrOpenSshBytes: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(derOrOpenSshBytes)
        val wrapped = b64.chunked(70).joinToString("\n")
        return "-----BEGIN $label-----\n$wrapped\n-----END $label-----\n"
    }

    private fun encodeOpenSshEd25519PublicKey(pub32: ByteArray, comment: String): String {
        require(pub32.size == 32) { "Expected 32-byte Ed25519 public key, got ${pub32.size}" }
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        val alg = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        dos.writeInt(alg.size)
        dos.write(alg)
        dos.writeInt(pub32.size)
        dos.write(pub32)
        dos.flush()
        val b64 = Base64.getEncoder().encodeToString(baos.toByteArray())
        return if (comment.isBlank()) "ssh-ed25519 $b64" else "ssh-ed25519 $b64 $comment"
    }

    private fun encodeSshjPublicKey(key: PublicKey, comment: String): String {
        val buf = Buffer.PlainBuffer()
        buf.putPublicKey(key)
        val wire = buf.compactData
        val b64 = Base64.getEncoder().encodeToString(wire)
        val alg = when (key.algorithm.uppercase()) {
            "ED25519", "EDDSA" -> "ssh-ed25519"
            "RSA" -> "ssh-rsa"
            else -> "ssh-${key.algorithm.lowercase()}"
        }
        return if (comment.isBlank()) "$alg $b64" else "$alg $b64 $comment"
    }
}
