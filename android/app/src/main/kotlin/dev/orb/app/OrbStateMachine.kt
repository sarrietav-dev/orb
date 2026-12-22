package dev.orb.app

import org.json.JSONObject

/**
 * Pure, JVM-testable Orb voice/agent state machine.
 *
 * Product & safety invariants:
 * - Zero chat history, zero hidden reasoning/chain-of-thought.
 * - Keeps at most 6 short observed status events for the on-demand Stop/status drawer.
 * - Touching the desktop while the agent holds control (`Processing`/`Approval`/`Clarification`)
 *   returns `false` from `onDesktopTouch()` so the interrupting tap is NEVER replayed, transitions
 *   to `TakeoverPaused("You have control")`, and fires `onTakeoverRequested()`.
 * - Approvals strictly require explicit UI button tap (`approveOnce`/`deny`) — voice input is
 *   refused while an approval modal is active.
 */
class OrbStateMachine(
    private val onTakeoverRequested: () -> Unit = {},
    private val maxRecentEvents: Int = 6,
) {
    sealed class State {
        data object Idle : State()
        data class Listening(val partialTranscript: String) : State()
        data class Reviewing(val transcript: String) : State()
        data class Processing(
            val taskId: String,
            val step: String,
            val summary: String,
            val recentEvents: List<String>,
        ) : State()
        data class Clarification(
            val taskId: String,
            val question: String,
            val options: List<String>,
        ) : State()
        data class Approval(
            val taskId: String,
            val actionId: String,
            val tool: String,
            val summary: String,
            val target: String,
            val effect: String,
        ) : State()
        data class TakeoverPaused(
            val taskId: String,
            val acked: Boolean,
        ) : State()
        data class Completed(val summary: String) : State()
        data class Error(val message: String) : State()
    }

    var state: State = State.Idle
        private set

    var busyConflictPrompt: String? = null
        private set

    var reviewBeforeSend: Boolean = true

    fun hasActiveAgentLease(): Boolean = when (state) {
        is State.Processing, is State.Approval, is State.Clarification -> true
        else -> false
    }

    fun startListening(): Boolean {
        // Never allow voice to bypass or accidentally answer an approval modal.
        if (state is State.Approval) return false
        state = State.Listening("")
        return true
    }

    fun onPartialTranscript(text: String) {
        if (state is State.Listening) {
            state = State.Listening(text.take(160))
        }
    }

    fun onFinalTranscript(text: String): String? {
        val clean = text.trim()
        if (clean.isEmpty()) {
            state = State.Idle
            return null
        }
        return if (reviewBeforeSend) {
            state = State.Reviewing(clean)
            null
        } else {
            clean
        }
    }

    fun openTypedInput(initial: String = "") {
        if (state is State.Approval) return
        state = State.Reviewing(initial)
    }

    fun cancelLocalInput() {
        if (state is State.Listening || state is State.Reviewing || state is State.Error || state is State.Completed) {
            state = State.Idle
        }
        busyConflictPrompt = null
    }

    fun onTaskSubmitted(taskId: String, summary: String = "Working on desktop…") {
        busyConflictPrompt = null
        state = State.Processing(
            taskId = taskId,
            step = "starting",
            summary = summary,
            recentEvents = listOf(summary),
        )
    }

    fun onBusyConflict(prompt: String) {
        busyConflictPrompt = prompt
    }

    fun dismissBusyConflict() {
        busyConflictPrompt = null
    }

    /**
     * Gate called by DesktopGestureController before forwarding ANY pointer event.
     * - Returns `true` to allow manual pointer forwarding.
     * - Returns `false` to block forwarding (never replay the interrupting tap!).
     */
    fun onDesktopTouch(): Boolean {
        val current = state
        if (current is State.Processing || current is State.Approval || current is State.Clarification) {
            val tid = when (current) {
                is State.Processing -> current.taskId
                is State.Approval -> current.taskId
                is State.Clarification -> current.taskId
                else -> ""
            }
            state = State.TakeoverPaused(taskId = tid, acked = false)
            onTakeoverRequested()
            return false
        }
        if (current is State.TakeoverPaused && !current.acked) {
            // Keep manual pointer input blocked until host confirms lease revocation.
            return false
        }
        return true
    }

    fun onTakeoverAcked(taskId: String?) {
        val cur = state
        if (cur is State.TakeoverPaused) {
            state = cur.copy(taskId = taskId ?: cur.taskId, acked = true)
        }
    }

    fun onHostEvent(event: String, taskId: String?, data: JSONObject) {
        when (event) {
            "task.started" -> {
                if (taskId != null && state !is State.TakeoverPaused) {
                    onTaskSubmitted(taskId, "Starting agent task")
                }
            }
            "task.progress" -> {
                if (taskId == null) return
                val step = data.optString("step", "step")
                val summary = data.optString("summary", "Working…").take(140)
                val prev = (state as? State.Processing)?.recentEvents ?: emptyList()
                val next = (prev + summary).takeLast(maxRecentEvents)
                if (state !is State.TakeoverPaused) {
                    state = State.Processing(taskId, step, summary, next)
                }
            }
            "approval.requested" -> {
                val tid = taskId ?: data.optString("task_id", "")
                val aid = data.optString("action_id", "")
                if (aid.isNotBlank()) {
                    state = State.Approval(
                        taskId = tid,
                        actionId = aid,
                        tool = data.optString("tool", "action"),
                        summary = data.optString("summary", "Confirm action"),
                        target = data.optString("target", "desktop"),
                        effect = data.optString("effect", "Modifies desktop state"),
                    )
                }
            }
            "approval.resolved" -> {
                val cur = state
                if (cur is State.Approval && cur.actionId == data.optString("action_id", "")) {
                    val decision = data.optString("decision", "deny")
                    val note = if (decision.startsWith("approve")) "Approved once — continuing" else "Denied by user"
                    state = State.Processing(cur.taskId, "approval", note, listOf(note))
                }
            }
            "clarification.requested" -> {
                val tid = taskId ?: ""
                val question = data.optString("question", "Please clarify your request.")
                val optsArr = data.optJSONArray("options")
                val options = if (optsArr != null) {
                    List(optsArr.length()) { optsArr.optString(it) }.filter { it.isNotBlank() }
                } else emptyList()
                state = State.Clarification(tid, question, options)
            }
            "task.completed" -> {
                val summary = data.optString("summary", "Done.").take(180)
                state = State.Completed(summary)
            }
            "task.failed" -> {
                val msg = data.optString("message", "Task failed.").take(180)
                state = State.Error(msg)
            }
            "task.cancelled" -> {
                state = State.Idle
            }
            "task.paused" -> {
                val tid = taskId ?: ""
                state = State.TakeoverPaused(taskId = tid, acked = true)
            }
        }
    }

    fun dismissTransientBanner() {
        if (state is State.Completed || state is State.Error) {
            state = State.Idle
        }
    }

    fun resetToIdle() {
        busyConflictPrompt = null
        state = State.Idle
    }
}
