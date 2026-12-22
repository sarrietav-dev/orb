package dev.orb.gliff

import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Single-writer FIFO background dispatcher for Gliff client messages.
 *
 * Guarantees that touch/key callers on the Android Main thread never perform
 * blocking socket I/O (which triggers `NetworkOnMainThreadException` inside SSHJ
 * and tears down the shared SSH transport).
 */
class GliffTxDispatcher(
    private val out: OutputStream,
    private val onError: (msgName: String, error: Throwable) -> Unit = { _, _ -> },
    capacity: Int = 1024,
) {
    private sealed class Item {
        data class Msg(val message: GliffCborCodec.ClientMessage) : Item()
        data class Stop(val sendBye: Boolean) : Item()
    }

    private val queue = LinkedBlockingQueue<Item>(capacity)
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    fun start() {
        if (stopped.get()) return
        if (!started.compareAndSet(false, true)) return
        worker = thread(start = true, isDaemon = true, name = "gliff-tx") {
            runLoop()
        }
    }

    fun enqueue(message: GliffCborCodec.ClientMessage): Boolean {
        if (stopped.get()) return false
        val item = Item.Msg(message)
        while (!stopped.get()) {
            if (queue.offer(item)) return true
            // Drop oldest queued message under extreme backpressure instead of blocking the UI thread.
            queue.poll()
        }
        return false
    }

    fun stop(sendBye: Boolean = true, joinTimeoutMs: Long = 150L) {
        if (!stopped.compareAndSet(false, true)) return
        queue.clear()
        val w = worker
        if (sendBye && w != null) {
            queue.offer(Item.Stop(sendBye = true))
            if (Thread.currentThread() !== w && joinTimeoutMs > 0L) {
                try {
                    w.join(joinTimeoutMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } else {
            w?.interrupt()
        }
    }

    private fun runLoop() {
        try {
            while (true) {
                val item = queue.take()
                when (item) {
                    is Item.Msg -> {
                        try {
                            writeMessage(item.message)
                        } catch (t: Throwable) {
                            stopped.set(true)
                            onError(item.message.javaClass.simpleName, t)
                            return
                        }
                    }
                    is Item.Stop -> {
                        if (item.sendBye) {
                            try {
                                writeMessage(GliffCborCodec.ClientMessage.Bye)
                            } catch (_: Throwable) {
                                // Best-effort during shutdown.
                            }
                        }
                        return
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Shutdown requested without Bye.
        }
    }

    private fun writeMessage(message: GliffCborCodec.ClientMessage) {
        val frame = GliffFrameCodec.encodeFrame(GliffCborCodec.encodeClient(message))
        out.write(frame)
        out.flush()
    }
}
