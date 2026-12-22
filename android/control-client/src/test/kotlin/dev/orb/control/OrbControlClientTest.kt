package dev.orb.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class OrbControlClientTest {
    @Test
    fun roundTripsRpcAndTracksMonotonicEvents() {
        val clientIn = PipedInputStream()
        val serverOut = PipedOutputStream(clientIn)
        val serverIn = PipedInputStream()
        val clientOut = PipedOutputStream(serverIn)

        val events = CopyOnWriteArrayList<OrbControlClient.OrbEvent>()
        val client = OrbControlClient(clientIn, clientOut, onEvent = { events.add(it) })

        val serverThread = thread {
            val br = BufferedReader(java.io.InputStreamReader(serverIn))
            val reqLine = br.readLine()
            assertTrue(reqLine.contains("\"method\":\"hello\""))
            // Emit event before response
            serverOut.write("{\"v\":1,\"event\":\"host.started\",\"seq\":7,\"data\":{\"version\":\"0.1.0\"}}\n".toByteArray())
            serverOut.write("{\"v\":1,\"id\":\"req-1\",\"result\":{\"server\":\"orb-host-rs\",\"phase\":1}}\n".toByteArray())
            serverOut.flush()
            // Read disconnect
            br.readLine()
        }

        val res = client.hello("emu-test")
        assertEquals("orb-host-rs", res.getString("server"))
        assertEquals(7L, client.lastSeq)
        assertEquals(1, events.size)
        assertEquals("host.started", events[0].event)
        client.close()
        serverThread.join(2000)
    }

    @Test
    fun rejectsOversizedLine() {
        val huge = "x".repeat(OrbControlClient.MAX_LINE_BYTES + 10) + "\n"
        try {
            OrbControlClient.readBoundedLine(BufferedReader(StringReader(huge)))
            fail("Expected IOException for oversized line")
        } catch (_: IOException) {}
    }

    @Test
    fun rejectsUnsupportedVersion() {
        val pIn = PipedInputStream()
        val pOut = PipedOutputStream()
        val client = OrbControlClient(pIn, pOut)
        try {
            client.handleIncomingLine("{\"v\":99,\"event\":\"x\",\"seq\":1,\"data\":{}}")
            fail("Expected IOException for version 99")
        } catch (_: IOException) {}
        client.close()
    }
}
