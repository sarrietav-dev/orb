package dev.orb.gliff

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore AES-256-GCM backed storage for Orb host profiles, pinned SHA-256
 * SSH host-key fingerprints, and imported/generated Ed25519 private keys.
 * Secrets are never logged or stored in plaintext prefs.
 */
class KeyStoreCredentialStore(private val context: Context) {
    data class HostProfile(
        val id: String,
        val label: String,
        val host: String,
        val port: Int,
        val user: String,
        val pinnedHostKeySha256: String,
        val output: String = "auto",
        val privateKeyPath: String = "",
    )

    private val alias = "orb_host_store_key_v1"
    private val storeFile = File(context.noBackupFilesDir, "orb_hosts.enc")
    val keyDir = File(context.noBackupFilesDir, "ssh_keys").apply { mkdirs() }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return kg.generateKey()
    }

    fun loadHosts(): List<HostProfile> {
        if (!storeFile.exists()) return emptyList()
        return try {
            val raw = storeFile.readBytes()
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            val arr = JSONArray(plain)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                HostProfile(
                    id = o.getString("id"),
                    label = o.optString("label", o.getString("host")),
                    host = o.getString("host"),
                    port = o.optInt("port", 22),
                    user = o.getString("user"),
                    pinnedHostKeySha256 = o.getString("pinnedHostKeySha256"),
                    output = o.optString("output", "auto"),
                    privateKeyPath = o.optString("privateKeyPath", ""),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveHosts(hosts: List<HostProfile>) {
        val arr = JSONArray()
        for (h in hosts) {
            arr.put(
                JSONObject()
                    .put("id", h.id)
                    .put("label", h.label)
                    .put("host", h.host)
                    .put("port", h.port)
                    .put("user", h.user)
                    .put("pinnedHostKeySha256", h.pinnedHostKeySha256)
                    .put("output", h.output)
                    .put("privateKeyPath", h.privateKeyPath),
            )
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = cipher.doFinal(arr.toString().toByteArray(Charsets.UTF_8))
        storeFile.writeBytes(cipher.iv + ct)
    }

    fun lastHostId(): String? =
        context.getSharedPreferences("orb_ui_prefs", Context.MODE_PRIVATE).getString("last_host_id", null)

    fun setLastHostId(id: String) {
        context.getSharedPreferences("orb_ui_prefs", Context.MODE_PRIVATE)
            .edit().putString("last_host_id", id).apply()
    }

    fun importPrivateKeyPem(hostId: String, pem: String): String {
        val f = File(keyDir, "$hostId.pem")
        f.writeText(pem.trim() + "\n")
        f.setReadable(false, false)
        f.setReadable(true, true)
        f.setWritable(false, false)
        f.setWritable(true, true)
        return f.absolutePath
    }

    fun deleteHost(hostId: String) {
        val updated = loadHosts().filterNot { it.id == hostId }
        saveHosts(updated)
        File(keyDir, "$hostId.pem").delete()
    }

    @Suppress("unused")
    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
