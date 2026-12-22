package dev.orb.gliff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GliffTxDispatcherTest {
    private class RecordingOutputStream(
        private val onWriteComplete: (Int) -> Unit = {},
    ) : OutputStream() {
        val backing = ByteArrayOutputStream()
        val writeThreads = CopyOnWriteArrayList<String>()
        private val lock = Any()

        override fun write(b: Int) {
            writeThreads.add(Thread.currentThread().name)
            synchronized(lock) { backing.write(b) }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            writeThreads.add(Thread.currentThread().name)
            synchronized(lock) { backing.write(b, off, len) }
            onWriteComplete(len)
        }

        override fun flush() {
            writeThreads.add(Thread.currentThread().name)
        }

        fun toByteArray(): ByteArray = synchronized(lock) { backing.toByteArray() }
    }

    @Test
    fun enqueueNeverWritesOnCallingThread() {
        val latch = CountDownLatch(1)
        val out = RecordingOutputStream { latch.countDown() }
        val dispatcher = GliffTxDispatcher(out)
        dispatcher.start()

        assertTrue(dispatcher.enqueue(GliffCborCodec.ClientMessage.PointerMotion(120.5, 240.25)))
        assertTrue("Expected write on gliff-tx thread", latch.await(2, TimeUnit.SECONDS))
        dispatcher.stop(sendBye = false)

        assertTrue(out.writeThreads.isNotEmpty())
        assertTrue(
            "Expected all writes on gliff-tx, got ${out.writeThreads}",
            out.writeThreads.all { it == "gliff-tx" },
        )
    }

    @Test
    fun sendsPointerEventsInStrictFifoOrder() {
        val written = CountDownLatch(3)
        val out = RecordingOutputStream { written.countDown() }
        val dispatcher = GliffTxDispatcher(out)
        dispatcher.start()

        assertTrue(dispatcher.enqueue(GliffCborCodec.ClientMessage.PointerMotion(640.5, 360.25)))
        assertTrue(dispatcher.enqueue(GliffCborCodec.ClientMessage.PointerButton(GliffKeyMapper.BTN_LEFT, true)))
        assertTrue(dispatcher.enqueue(GliffCborCodec.ClientMessage.PointerButton(GliffKeyMapper.BTN_LEFT, false)))
        assertTrue("Expected all 3 pointer events to be written", written.await(2, TimeUnit.SECONDS))
        dispatcher.stop(sendBye = true, joinTimeoutMs = 2000L)

        val input = ByteArrayInputStream(out.toByteArray())
        val decoded = buildList {
            while (input.available() > 0) {
                val frame = GliffFrameCodec.readFrame(input)
                add(GliffCborCodec.decodeClient(frame.body))
            }
        }
        assertEquals(
            listOf(
                GliffCborCodec.ClientMessage.PointerMotion(640.5, 360.25),
                GliffCborCodec.ClientMessage.PointerButton(GliffKeyMapper.BTN_LEFT, true),
                GliffCborCodec.ClientMessage.PointerButton(GliffKeyMapper.BTN_LEFT, false),
                GliffCborCodec.ClientMessage.Bye,
            ),
            decoded,
        )
    }

    @Test
    fun stopWithByeSendsByeOnBackgroundThreadAndTerminates() {
        val out = RecordingOutputStream()
        val dispatcher = GliffTxDispatcher(out)
        dispatcher.start()
        dispatcher.stop(sendBye = true, joinTimeoutMs = 2000L)

        assertTrue(out.writeThreads.isNotEmpty())
        assertTrue(out.writeThreads.all { it == "gliff-tx" })

        val frame = GliffFrameCodec.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(GliffCborCodec.ClientMessage.Bye, GliffCborCodec.decodeClient(frame.body))
        // After stop, enqueue rejects cleanly.
        assertEquals(false, dispatcher.enqueue(GliffCborCodec.ClientMessage.RequestKeyframe))
    }
}
