package dev.orb.gliff

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit

/**
 * Validates SSHJ + BouncyCastle on Android 36 ART against a temporary unprivileged `sshd`
 * forwarded over `adb reverse tcp:<port> tcp:<port>`.
 * Arguments passed via instrumentation extras: `sshPort`, `sshUser`, `sshHostFp`.
 * Ephemeral Ed25519 client key is pushed to app cache dir (`test_ed25519`) by the test runner.
 */
@RunWith(AndroidJUnit4::class)
class SshDualChannelAndroidTest {
    @Test
    fun concurrentExecChannelsAndStrictHostKeyPinning() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("sshPort")?.toIntOrNull()
            ?: return // Skipped when run without ephemeral sshd harness
        val user = args.getString("sshUser") ?: error("missing sshUser")
        val fp = args.getString("sshHostFp") ?: error("missing sshHostFp")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val keyFile = File(ctx.cacheDir, "test_ed25519")
        assertTrue("Missing ephemeral test key ${keyFile.absolutePath}", keyFile.exists())

        // 1. Changed/wrong host key MUST be rejected
        try {
            SshTransportSpike.connect("127.0.0.1", port, user, "SHA256:WRONG_FINGERPRINT_FOR_TEST", keyFile.absolutePath).close()
            fail("Expected TransportException for mismatched host key")
        } catch (_: TransportException) {
            // Expected!
        }

        // 2. Valid pinned host key + 2 concurrent exec channels with independent flow control
        SshTransportSpike.connect("127.0.0.1", port, user, fp, keyFile.absolutePath).use { conn ->
            // Channel 1: continuous stream (simulates video channel with deliberately slow reader)
            val streamCmd = conn.openExec("sh -c 'i=0; while [ \$i -lt 500 ]; do echo STREAM_CHUNK_\$i; i=\$((i+1)); done'")
            // Channel 2: interactive ping/pong (simulates Orb control channel)
            val ctrlCmd = conn.openExec("sh -c 'while read line; do echo PONG:\$line; done'")

            // Throttle reading Channel 1 intentionally
            val streamReader = BufferedReader(InputStreamReader(streamCmd.inputStream))
            val firstLine = streamReader.readLine()
            assertEquals("STREAM_CHUNK_0", firstLine)

            val ctrlOut = OutputStreamWriter(ctrlCmd.outputStream)
            val ctrlIn = BufferedReader(InputStreamReader(ctrlCmd.inputStream))
            val latencies = mutableListOf<Long>()
            for (i in 1..5) {
                val t0 = System.nanoTime()
                ctrlOut.write("ping-$i\n")
                ctrlOut.flush()
                val pong = ctrlIn.readLine()
                val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                assertEquals("PONG:ping-$i", pong)
                latencies.add(ms)
            }
            ctrlCmd.outputStream.close()
            ctrlCmd.join(3, TimeUnit.SECONDS)

            // Now drain Channel 1 to verify stream integrity
            var count = 1
            while (streamReader.readLine() != null) count++
            streamCmd.join(5, TimeUnit.SECONDS)
            assertEquals(500, count)
            assertTrue("Control channel blocked during video backpressure: latencies=$latencies", latencies.maxOrNull()!! < 2000L)
        }
    }
}
