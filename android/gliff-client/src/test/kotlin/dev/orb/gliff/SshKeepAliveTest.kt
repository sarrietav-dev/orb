package dev.orb.gliff

import net.schmizz.keepalive.KeepAliveRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeepAliveTest {
    @Test
    fun streamingClientHasKeepAliveConfiguredBeforeConnect() {
        val keepAlive = SshTransportSpike.newStreamingClient().connection.keepAlive
        assertTrue("Expected KeepAliveRunner, got ${keepAlive.javaClass.name}", keepAlive is KeepAliveRunner)
        assertEquals(15, keepAlive.keepAliveInterval)
        assertEquals(3, (keepAlive as KeepAliveRunner).maxAliveCount)
    }
}
