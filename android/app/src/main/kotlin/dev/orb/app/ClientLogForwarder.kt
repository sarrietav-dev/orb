package dev.orb.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Opt-in, bounded, redacted Android diagnostic log forwarder.
 *
 * - Off by default (`enabled = false`): logs are dropped immediately when disabled.
 * - Toggling off clears any buffered entries right away.
 * - Strips PEM key blocks, password/token/secret assignments, and truncates lines to 1024 chars
 *   before buffering or sending over the existing encrypted SSH control channel (`client.log`).
 */
class ClientLogForwarder(
    private val maxBuffer: Int = 500,
    private val maxBatch: Int = 50,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sendBatch: (JSONArray) -> Boolean,
) {
    data class Entry(
        val tsMs: Long,
        val level: String,
        val tag: String,
        val message: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ts_ms", tsMs)
            .put("level", level)
            .put("tag", tag)
            .put("message", message)
    }

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "orb-client-log-flush").apply { isDaemon = true }
    }
    private var periodicTask: ScheduledFuture<*>? = null

    @Volatile
    var enabled: Boolean = false
        private set

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            synchronized(lock) { queue.clear() }
            periodicTask?.cancel(false)
            periodicTask = null
        } else {
            ensurePeriodicFlush()
        }
    }

    fun bufferedCount(): Int = synchronized(lock) { queue.size }

    fun info(tag: String, message: String) = log("INFO", tag, message)
    fun warn(tag: String, message: String) = log("WARN", tag, message)
    fun error(tag: String, message: String) = log("ERROR", tag, message)

    fun log(level: String, tag: String, message: String) {
        if (!enabled) return
        val cleanLevel = when (level.uppercase()) {
            "WARN", "WARNING" -> "WARN"
            "ERROR", "ERR" -> "ERROR"
            else -> "INFO"
        }
        val cleanTag = tag.replace('\n', ' ').replace('\r', ' ').trim().take(32).ifBlank { "Orb" }
        val cleanMsg = sanitize(message)
        // Mirror to Android logcat cleanly (no-op under pure JVM unit tests)
        runCatching {
            when (cleanLevel) {
                "ERROR" -> android.util.Log.e("Orb.$cleanTag", cleanMsg)
                "WARN" -> android.util.Log.w("Orb.$cleanTag", cleanMsg)
                else -> android.util.Log.i("Orb.$cleanTag", cleanMsg)
            }
        }
        synchronized(lock) {
            while (queue.size >= maxBuffer) {
                queue.removeFirst()
            }
            queue.addLast(Entry(clockMs(), cleanLevel, cleanTag, cleanMsg))
        }
        if (cleanLevel == "ERROR" || cleanLevel == "WARN") {
            flushAsync()
        }
    }

    fun drainBatch(limit: Int = maxBatch): List<Entry> = synchronized(lock) {
        val out = ArrayList<Entry>(minOf(limit, queue.size))
        while (out.size < limit && queue.isNotEmpty()) {
            out.add(queue.removeFirst())
        }
        out
    }

    /** Synchronously sends one batch; re-queues entries up to `maxBuffer` if send returns false. */
    fun flushNow(): Int {
        if (!enabled) return 0
        val batch = drainBatch(maxBatch)
        if (batch.isEmpty()) return 0
        val arr = JSONArray()
        batch.forEach { arr.put(it.toJson()) }
        val ok = try {
            sendBatch(arr)
        } catch (_: Throwable) {
            false
        }
        if (!ok && enabled) {
            synchronized(lock) {
                for (entry in batch.asReversed()) {
                    if (queue.size >= maxBuffer) break
                    queue.addFirst(entry)
                }
            }
            return 0
        }
        return batch.size
    }

    fun flushAsync() {
        if (!enabled) return
        scheduler.execute { flushNow() }
    }

    fun shutdown() {
        periodicTask?.cancel(false)
        periodicTask = null
        scheduler.shutdownNow()
    }

    private fun ensurePeriodicFlush() {
        if (periodicTask != null && !periodicTask!!.isCancelled) return
        periodicTask = scheduler.scheduleWithFixedDelay(
            { if (enabled) flushNow() },
            1500L,
            1500L,
            TimeUnit.MILLISECONDS,
        )
    }

    companion object {
        private val SECRET_KV = Regex("""(?i)\b(password|passphrase|token|secret|authorization)\s*[:=]\s*\S+""")

        fun sanitize(raw: String): String {
            var s = raw.replace('\r', ' ').replace('\n', ' ').trim()
            if (s.contains("-----BEGIN ", ignoreCase = true)) {
                s = "[REDACTED PEM]"
            }
            s = SECRET_KV.replace(s) { m ->
                val key = m.groupValues[1]
                "$key=[REDACTED]"
            }
            return s.take(1024)
        }
    }
}
