package dev.orb.gliff

import android.graphics.Bitmap
import android.view.Surface
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Full Gliff v0.5.1 Single420 session client running over an SSH exec channel
 * (`gliff-server --stdio --low-bandwidth --output <output>`).
 */
class GliffSessionClient(
    private val command: Session.Command,
    private val surface: Surface,
    private val maxWidth: Long = 1920L,
    private val maxHeight: Long = 1080L,
    private val onState: (StreamState) -> Unit,
    private val onStreamConfig: (GliffCborCodec.ServerMessage.StreamConfig) -> Unit,
    private val onCursorPos: (CursorSnapshot) -> Unit = {},
    private val onStats: (StreamStats) -> Unit = {},
    private val onLog: (level: String, tag: String, message: String) -> Unit = { _, _, _ -> },
) : Closeable {
    sealed class StreamState {
        data object Connecting : StreamState()
        data class Live(
            val output: String,
            val width: Int,
            val height: Int,
            val scaleMilli: Int = 1000,
        ) : StreamState()
        data class Disconnected(val reason: String, val fatal: Boolean = false) : StreamState()
    }

    data class CursorSnapshot(
        val x: Double,
        val y: Double,
        val visible: Boolean,
        val bitmap: Bitmap?,
        val hotX: Int,
        val hotY: Int,
    )

    data class StreamStats(
        val fps: Int,
        val framesDecoded: Int,
        val pipeline: String,
        val width: Int,
        val height: Int,
        val scaleMilli: Int,
        val lastFrameAgeMs: Long,
    )

    private val running = AtomicBoolean(true)
    private val txDispatcher = GliffTxDispatcher(
        out = command.outputStream,
        onError = { msgName, err ->
            onLog("WARN", "Gliff", "tx error ($msgName): ${err.javaClass.simpleName}: ${err.message}")
        },
    )
    private val frameCount = AtomicInteger(0)
    private val rxFrameCount = AtomicInteger(0)
    private val lastFrameMs = AtomicLong(0L)

    @Volatile
    private var currentPipeline: String = "?"
    @Volatile
    private var streamW: Int = 0
    @Volatile
    private var streamH: Int = 0
    @Volatile
    private var scaleMilli: Int = 1000
    @Volatile
    private var activeOutput: String = "auto"

    private val cursorShapes = HashMap<Long, Triple<Bitmap, Int, Int>>()

    private var worker: Thread? = null
    private var stderrWorker: Thread? = null

    fun start() {
        onState(StreamState.Connecting)
        txDispatcher.start()
        stderrWorker = thread(start = true, isDaemon = true, name = "gliff-stderr") {
            try {
                BufferedReader(InputStreamReader(command.errorStream, StandardCharsets.UTF_8)).use { reader ->
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() &&
                            (trimmed.contains("WARN", ignoreCase = true) || trimmed.contains("ERROR", ignoreCase = true))
                        ) {
                            onLog("WARN", "GliffSrv", trimmed.take(180))
                        }
                    }
                }
            } catch (_: Throwable) {
                // Ignore stream closure during shutdown.
            }
        }
        worker = thread(start = true, isDaemon = true, name = "gliff-rx") {
            runLoop()
        }
    }

    fun sendClientMsg(msg: GliffCborCodec.ClientMessage) {
        if (!running.get()) return
        txDispatcher.enqueue(msg)
    }

    fun sendPointerMotion(x: Double, y: Double) = sendClientMsg(GliffCborCodec.ClientMessage.PointerMotion(x, y))
    fun sendPointerButton(button: Long, pressed: Boolean) = sendClientMsg(GliffCborCodec.ClientMessage.PointerButton(button, pressed))
    fun sendPointerAxis(axis: GliffCborCodec.Axis, value: Double, discrete: Int?, stop: Boolean = false) =
        sendClientMsg(GliffCborCodec.ClientMessage.PointerAxis(axis, value, discrete, stop))
    fun sendKey(evdevCode: Long, pressed: Boolean) = sendClientMsg(GliffCborCodec.ClientMessage.Key(evdevCode, pressed))

    private fun runLoop() {
        var decoder: GliffAvcDecoder? = null
        var fatal = false
        var reason = "disconnected"
        var fpsWindowStart = System.currentTimeMillis()
        var fpsWindowFrames = 0

        try {
            decoder = GliffAvcDecoder(
                surface = surface,
                onFrameDecoded = { fid, _, _, _ ->
                    val now = System.currentTimeMillis()
                    lastFrameMs.set(now)
                    val total = frameCount.incrementAndGet()
                    if (total == 1) {
                        onLog("INFO", "Gliff", "first decoded frame fid=$fid ${streamW}x${streamH} pipe=$currentPipeline")
                    }
                    fpsWindowFrames++
                    if (now - fpsWindowStart >= 1000L) {
                        val fps = fpsWindowFrames
                        fpsWindowFrames = 0
                        fpsWindowStart = now
                        onStats(StreamStats(fps, total, currentPipeline, streamW, streamH, scaleMilli, 0L))
                    }
                },
                onKeyframeNeeded = { reason ->
                    onLog("WARN", "Gliff", "RequestKeyframe: $reason")
                    sendClientMsg(GliffCborCodec.ClientMessage.RequestKeyframe)
                },
                onLog = onLog,
            )

            // 1. Send Hello (Single420 H.264, lock-state feature, no clipboard negotiation)
            onLog("INFO", "Gliff", "sending Hello max=${maxWidth}x${maxHeight}")
            sendClientMsg(
                GliffCborCodec.ClientMessage.Hello(
                    version = GliffCborCodec.PROTOCOL_VERSION,
                    keymap = "",
                    caps = GliffCborCodec.ClientCaps(
                        codecs = listOf(GliffCborCodec.Codec.H264),
                        maxWidth = maxWidth,
                        maxHeight = maxHeight,
                        chroma = listOf(GliffCborCodec.ChromaMode.SINGLE_420),
                        features = listOf(GliffCborCodec.FEATURE_LOCK_STATE),
                    ),
                ),
            )

            val input = command.inputStream
            var pingCount = 0
            while (running.get()) {
                val (msg, payload) = GliffCborCodec.readServerFrame(input)
                when (msg) {
                    is GliffCborCodec.ServerMessage.HelloAck -> {
                        activeOutput = msg.session.output
                        onLog("INFO", "Gliff", "HelloAck output=$activeOutput")
                    }
                    is GliffCborCodec.ServerMessage.Ping -> {
                        pingCount++
                        if (pingCount == 1 || pingCount % 10 == 0) {
                            onLog("INFO", "Gliff", "Ping #$pingCount")
                        }
                        sendClientMsg(GliffCborCodec.ClientMessage.Pong(msg.t))
                    }
                    is GliffCborCodec.ServerMessage.StreamConfig -> {
                        streamW = msg.width
                        streamH = msg.height
                        scaleMilli = msg.scaleMilli
                        currentPipeline = msg.pipeline?.name?.lowercase() ?: "?"
                        onLog("INFO", "Gliff", "StreamConfig ${msg.width}x${msg.height} scale=${msg.scaleMilli} pipe=$currentPipeline")
                        decoder.configureFromStreamConfig(msg)
                        onStreamConfig(msg)
                        onState(StreamState.Live(activeOutput, msg.width, msg.height, msg.scaleMilli))
                    }
                    is GliffCborCodec.ServerMessage.VideoFrame -> {
                        rxFrameCount.incrementAndGet()
                        val frameData = if (msg.auxLen == 0) {
                            payload
                        } else {
                            payload.copyOfRange(0, msg.dataLen)
                        }
                        decoder.submitFrame(msg, frameData)
                        // Ack immediately like official gliff client so inflight_bytes credit never deadlocks.
                        sendClientMsg(GliffCborCodec.ClientMessage.FrameAck(msg.frameId, System.currentTimeMillis()))
                    }
                    is GliffCborCodec.ServerMessage.CursorShape -> {
                        if (msg.width in 1..256 && msg.height in 1..256 && payload.size == msg.width * msg.height * 4) {
                            val bmp = Bitmap.createBitmap(msg.width, msg.height, Bitmap.Config.ARGB_8888)
                            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(payload))
                            cursorShapes[msg.id] = Triple(bmp, msg.hotX, msg.hotY)
                        }
                    }
                    is GliffCborCodec.ServerMessage.CursorPos -> {
                        val shape = cursorShapes[msg.shapeId]
                        onCursorPos(CursorSnapshot(msg.x, msg.y, msg.visible, shape?.first, shape?.second ?: 0, shape?.third ?: 0))
                    }
                    is GliffCborCodec.ServerMessage.Error -> {
                        fatal = msg.isFatalIncompatible
                        reason = "${msg.message} (code ${msg.code})"
                        onLog("ERROR", "Gliff", "server error fatal=$fatal: $reason")
                        break
                    }
                    is GliffCborCodec.ServerMessage.Pong,
                    is GliffCborCodec.ServerMessage.Unknown -> Unit
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                reason = t.message ?: t.javaClass.simpleName
                onLog("ERROR", "Gliff", "rx error: ${t.javaClass.simpleName}: $reason")
            } else {
                reason = "closed"
                onLog("INFO", "Gliff", "rx loop closed cleanly")
            }
        } finally {
            running.set(false)
            txDispatcher.stop(sendBye = false)
            stderrWorker?.interrupt()
            try { decoder?.close() } catch (_: Exception) {}
            try { command.close() } catch (_: Exception) {}
            onLog("INFO", "Gliff", "disconnected reason=$reason fatal=$fatal rx=${rxFrameCount.get()} decoded=${frameCount.get()}")
            onState(StreamState.Disconnected(reason, fatal))
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        txDispatcher.stop(sendBye = true)
        try { command.close() } catch (_: Exception) {}
    }
}
