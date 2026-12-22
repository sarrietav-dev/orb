package dev.orb.gliff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeyToolsTest {
    @Test
    fun generatedEd25519KeyParsesInSshjAndMatchesPublicKey() {
        val gen = SshKeyTools.generateEd25519KeyPair("orb-test")
        assertTrue(gen.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
        assertTrue(gen.privateKeyPem.trimEnd().endsWith("\n-----END OPENSSH PRIVATE KEY-----"))
        assertTrue(gen.publicKeyLine.startsWith("ssh-ed25519 "))

        val parsed = SshKeyTools.normalizeAndValidatePrivateKeyPem(gen.privateKeyPem, "orb-test")
        assertTrue("Expected valid normalized key, got ${parsed.exceptionOrNull()}", parsed.isSuccess)
        val norm = parsed.getOrThrow()
        assertEquals(gen.publicKeyLine, norm.publicKeyLine)
    }

    @Test
    fun repairsCollapsedSingleLineClipboardPaste() {
        val gen = SshKeyTools.generateEd25519KeyPair("orb-samsung")
        val mangled = gen.privateKeyPem.replace("\n", "   ")
        val parsed = SshKeyTools.normalizeAndValidatePrivateKeyPem(mangled, "orb-samsung")
        assertTrue("Expected mangled single-line PEM to repair cleanly: ${parsed.exceptionOrNull()}", parsed.isSuccess)
        assertEquals(gen.publicKeyLine, parsed.getOrThrow().publicKeyLine)
    }

    @Test
    fun rejectsPublicKeyAndBlankInputWithHelpfulMessages() {
        val blank = SshKeyTools.normalizeAndValidatePrivateKeyPem("   ")
        assertTrue(blank.isFailure)
        assertTrue(blank.exceptionOrNull()!!.message!!.contains("Generate Key"))

        val gen = SshKeyTools.generateEd25519KeyPair("orb-pub")
        val pubErr = SshKeyTools.normalizeAndValidatePrivateKeyPem(gen.publicKeyLine)
        assertTrue(pubErr.isFailure)
        assertTrue(pubErr.exceptionOrNull()!!.message!!.contains("public key"))
    }

    @Test
    fun generatedKeyAcceptedByOpenSshKeygen() {
        val sshKeygen = java.io.File("/usr/bin/ssh-keygen")
        if (!sshKeygen.exists()) return
        val gen = SshKeyTools.generateEd25519KeyPair("orb-openssh")
        val tmp = java.io.File.createTempFile("orb-ed25519-", ".pem")
        try {
            tmp.writeText(gen.privateKeyPem)
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
            val proc = ProcessBuilder(sshKeygen.absolutePath, "-y", "-f", tmp.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val rc = proc.waitFor()
            assertEquals("ssh-keygen failed (rc=$rc): $out", 0, rc)
            val expectedKeyBody = gen.publicKeyLine.split(" ").take(2).joinToString(" ")
            val actualKeyBody = out.split(" ").take(2).joinToString(" ")
            assertEquals(expectedKeyBody, actualKeyBody)
        } finally {
            tmp.delete()
        }
    }
}
