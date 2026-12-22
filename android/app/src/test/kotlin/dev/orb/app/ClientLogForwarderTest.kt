package dev.orb.app

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientLogForwarderTest {
    @Test
    fun disabledDropsEverythingAndTogglingOffClearsBuffer() {
        val sent = mutableListOf<JSONArray>()
        val fwd = ClientLogForwarder(sendBatch = { sent.add(it); true })

        fwd.info("SSH", "should be dropped")
        assertEquals(0, fwd.bufferedCount())
        assertEquals(0, fwd.flushNow())
        assertTrue(sent.isEmpty())

        fwd.setEnabled(true)
        fwd.info("SSH", "buffered message")
        assertEquals(1, fwd.bufferedCount())
        fwd.setEnabled(false)
        assertEquals(0, fwd.bufferedCount())
        fwd.shutdown()
    }

    @Test
    fun boundedRingDropsOldestAndRedactsSecrets() {
        val sent = mutableListOf<JSONArray>()
        val fwd = ClientLogForwarder(maxBuffer = 3, maxBatch = 2, sendBatch = { sent.add(it); true })
        fwd.setEnabled(true)
        fwd.info("SSH", "m1")
        fwd.info("SSH", "m2")
        fwd.info("SSH", "-----BEGIN OPENSSH PRIVATE KEY----- b3BlbnNzaA==")
        fwd.warn("Auth", "password=hunter2 token=abc123")
        assertEquals(3, fwd.bufferedCount())

        val n = fwd.flushNow()
        assertEquals(2, n)
        assertEquals(1, fwd.bufferedCount())
        val firstBatch = sent[0]
        assertEquals("m2", firstBatch.getJSONObject(0).getString("message"))
        assertEquals("[REDACTED PEM]", firstBatch.getJSONObject(1).getString("message"))

        fwd.flushNow()
        val msg = sent[1].getJSONObject(0).getString("message")
        assertFalse(msg.contains("hunter2"))
        assertFalse(msg.contains("abc123"))
        assertTrue(msg.contains("password=[REDACTED]"))
        assertTrue(msg.contains("token=[REDACTED]"))
        fwd.shutdown()
    }

    @Test
    fun failedSendRequeuesBatchWhileEnabled() {
        var allow = false
        val fwd = ClientLogForwarder(sendBatch = { allow })
        fwd.setEnabled(true)
        fwd.info("Gliff", "connected")
        assertEquals(0, fwd.flushNow())
        assertEquals(1, fwd.bufferedCount())
        allow = true
        assertEquals(1, fwd.flushNow())
        assertEquals(0, fwd.bufferedCount())
        fwd.shutdown()
    }
}
