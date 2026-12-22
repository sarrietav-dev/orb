package dev.orb.control

import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Orb v1 JSON-Lines control protocol client over SSH exec channel 2 (`orbctl rpc --stdio`).
 * Bounded line reading (`MAX_LINE_BYTES = 256 KiB`), strict version validation, monotonic event seq.
 */
class OrbControlClient(
    private val input: InputStream,
    private val output: OutputStream,
    private val onEvent: (OrbEvent) -> Unit = {},
    private val onClosed: (Throwable?) -> Unit = {},
    private val onLog: (level: String, tag: String, message: String) -> Unit = { _, _, _ -> },
) : Closeable {
    companion object {
        const val PROTOCOL_VERSION = 1
        const val MAX_LINE_BYTES = 256 * 1024

        fun readBoundedLine(reader: BufferedReader): String? {
            val sb = StringBuilder()
            while (true) {
                val ch = reader.read()
                if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
                if (ch == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.deleteCharAt(sb.length - 1)
                    return sb.toString()
                }
                if (sb.length >= MAX_LINE_BYTES) {
                    throw IOException("Orb control line exceeded $MAX_LINE_BYTES bytes")
                }
                sb.append(ch.toChar())
            }
        }
    }

    data class OrbEvent(val event: String, val seq: Long, val taskId: String?, val data: JSONObject)
    data class OrbRpcException(val code: String, override val message: String) : IOException("$code: $message")

    private val reqSeq = AtomicLong(0)
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<String, (Result<JSONObject>) -> Unit>()

    @Volatile
    var lastSeq: Long = 0L
        private set

    private val readerThread = thread(start = true, isDaemon = true, name = "orb-control-rx") {
        var cause: Throwable? = null
        try {
            val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
            while (!closed.get()) {
                val line = readBoundedLine(reader) ?: break
                if (line.isBlank()) continue
                handleIncomingLine(line)
            }
        } catch (t: Throwable) {
            cause = t
        } finally {
            closeInternal(cause)
        }
    }

    internal fun handleIncomingLine(line: String) {
        val obj = JSONObject(line)
        val version = obj.optInt("v", -1)
        if (version != PROTOCOL_VERSION) {
            throw IOException("Unsupported Orb protocol version: $version")
        }
        if (obj.has("event")) {
            val seq = obj.optLong("seq", lastSeq)
            if (seq > lastSeq) lastSeq = seq
            val taskId = if (obj.isNull("task_id")) null else obj.optString("task_id", "")
            val data = obj.optJSONObject("data") ?: JSONObject()
            val evName = obj.getString("event")
            onLog("INFO", "RPC", "event=$evName seq=$seq task=${taskId ?: "-"}")
            onEvent(OrbEvent(evName, seq, taskId?.ifEmpty { null }, data))
        } else if (obj.has("id")) {
            val id = obj.getString("id")
            val cb = pending.remove(id) ?: return
            if (obj.has("error") && !obj.isNull("error")) {
                val err = obj.getJSONObject("error")
                val code = err.optString("code", "error")
                val msg = err.optString("message", "RPC error")
                onLog("WARN", "RPC", "error id=$id code=$code msg=$msg")
                cb(Result.failure(OrbRpcException(code, msg)))
            } else {
                cb(Result.success(obj.optJSONObject("result") ?: JSONObject()))
            }
        }
    }

    fun call(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 8000L): JSONObject {
        if (closed.get()) throw IOException("OrbControlClient is closed")
        val id = "req-${reqSeq.incrementAndGet()}"
        val lock = Object()
        var outcome: Result<JSONObject>? = null
        pending[id] = { res ->
            synchronized(lock) {
                outcome = res
                lock.notifyAll()
            }
        }
        val req = JSONObject()
            .put("v", PROTOCOL_VERSION)
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val bytes = (req.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_LINE_BYTES) {
            pending.remove(id)
            throw IOException("Request exceeds $MAX_LINE_BYTES bytes")
        }
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (outcome == null && !closed.get()) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                lock.wait(rem)
            }
        }
        pending.remove(id)
        val finalOutcome = outcome ?: run {
            onLog("WARN", "RPC", "timeout waiting for method=$method id=$id")
            throw IOException("RPC timeout waiting for $method")
        }
        return finalOutcome.getOrThrow()
    }

    fun hello(deviceId: String): JSONObject =
        call("hello", JSONObject().put("device_id", deviceId))

    fun hostStatus(): JSONObject = call("host.status")

    fun eventsResume(sinceSeq: Long = lastSeq): JSONObject =
        call("events.resume", JSONObject().put("last_seq", sinceSeq))

    fun focusGet(): JSONObject = call("focus.get")

    fun inputText(text: String, expectedFocusEpoch: Long? = null): JSONObject {
        val params = JSONObject().put("text", text)
        if (expectedFocusEpoch != null) {
            params.put("expected_focus_epoch", expectedFocusEpoch)
        }
        return call("input.text", params)
    }

    fun taskSubmit(
        prompt: String,
        clientTaskId: String,
        deviceId: String,
        replace: Boolean = false,
    ): JSONObject = call(
        "task.submit",
        JSONObject()
            .put("prompt", prompt)
            .put("client_task_id", clientTaskId)
            .put("device_id", deviceId)
            .put("replace", replace),
        timeoutMs = 15_000L,
    )

    fun taskCancel(): JSONObject = call("task.cancel")

    fun taskResume(): JSONObject = call("task.resume")

    fun approvalRespond(
        actionId: String,
        taskId: String,
        deviceId: String,
        approveOnce: Boolean,
    ): JSONObject = call(
        "approval.respond",
        JSONObject()
            .put("action_id", actionId)
            .put("task_id", taskId)
            .put("device_id", deviceId)
            .put("decision", if (approveOnce) "approve_once" else "deny"),
    )

    fun clarificationRespond(taskId: String, answer: String): JSONObject = call(
        "clarification.respond",
        JSONObject().put("task_id", taskId).put("answer", answer),
    )

    fun inputTakeover(reason: String = "user_touch"): JSONObject =
        call("input.takeover", JSONObject().put("reason", reason))

    fun inputRelease(): JSONObject = call("input.release")

    fun clientLog(deviceId: String, entries: org.json.JSONArray): JSONObject = call(
        "client.log",
        JSONObject().put("device_id", deviceId).put("entries", entries),
        timeoutMs = 5_000L,
    )

    override fun close() {
        try {
            if (!closed.get()) {
                val req = JSONObject().put("v", PROTOCOL_VERSION).put("id", "bye").put("method", "disconnect").put("params", JSONObject())
                synchronized(writeLock) {
                    output.write((req.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                }
            }
        } catch (_: Exception) {}
        closeInternal(null)
    }

    private fun closeInternal(cause: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        if (cause != null) {
            onLog("WARN", "RPC", "closed with error: ${cause.javaClass.simpleName}: ${cause.message}")
        }
        val err = cause ?: IOException("Control channel closed")
        pending.values.forEach { it(Result.failure(err)) }
        pending.clear()
        try { input.close() } catch (_: Exception) {}
        try { output.close() } catch (_: Exception) {}
        onClosed(cause)
    }
}
