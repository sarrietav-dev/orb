package dev.orb.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbStateMachineTest {
    @Test
    fun voiceReviewAndSubmitFlowWorks() {
        val sm = OrbStateMachine()
        assertTrue(sm.startListening())
        sm.onPartialTranscript("open calc")
        assertEquals(OrbStateMachine.State.Listening("open calc"), sm.state)

        // Default reviewBeforeSend holds transcript in Reviewing instead of auto-sending
        assertNull(sm.onFinalTranscript("open calculator"))
        assertEquals(OrbStateMachine.State.Reviewing("open calculator"), sm.state)

        sm.onTaskSubmitted("t-1", "Opening calculator")
        assertTrue(sm.hasActiveAgentLease())
    }

    @Test
    fun approvalModalBlocksVoiceBypassAndResolvesCleanly() {
        val sm = OrbStateMachine()
        sm.onHostEvent(
            "approval.requested",
            "t-1",
            JSONObject()
                .put("action_id", "act-1")
                .put("tool", "key_chord")
                .put("summary", "Close window")
                .put("target", "foot")
                .put("effect", "Sends Super+Q"),
        )
        assertTrue(sm.state is OrbStateMachine.State.Approval)
        // Voice cannot hijack or dismiss an active approval modal
        assertFalse(sm.startListening())

        sm.onHostEvent("approval.resolved", "t-1", JSONObject().put("action_id", "act-1").put("decision", "deny"))
        val proc = sm.state as OrbStateMachine.State.Processing
        assertEquals("Denied by user", proc.summary)
    }

    @Test
    fun takeoverBlocksInterruptingTapUntilHostAckAndNeverReplays() {
        var takeovers = 0
        val sm = OrbStateMachine(onTakeoverRequested = { takeovers++ })
        sm.onTaskSubmitted("t-9", "Working…")

        // First touch interrupts agent AND returns false (blocked so tap is never replayed!)
        assertFalse(sm.onDesktopTouch())
        assertEquals(1, takeovers)
        assertEquals(OrbStateMachine.State.TakeoverPaused("t-9", acked = false), sm.state)

        // Touch while waiting for host ack remains blocked
        assertFalse(sm.onDesktopTouch())

        // Once host acks revocation, user regains direct pointer control
        sm.onTakeoverAcked("t-9")
        assertTrue(sm.onDesktopTouch())
    }

    @Test
    fun keepsRecentEventsBoundedAndHandlesClarification() {
        val sm = OrbStateMachine(maxRecentEvents = 3)
        for (i in 1..5) {
            sm.onHostEvent("task.progress", "t-2", JSONObject().put("step", "s$i").put("summary", "Step $i"))
        }
        val proc = sm.state as OrbStateMachine.State.Processing
        assertEquals(listOf("Step 3", "Step 4", "Step 5"), proc.recentEvents)

        sm.onHostEvent(
            "clarification.requested",
            "t-2",
            JSONObject().put("question", "Which workspace?").put("options", JSONArray().put("WS 9").put("Current")),
        )
        val clar = sm.state as OrbStateMachine.State.Clarification
        assertEquals("Which workspace?", clar.question)
        assertEquals(listOf("WS 9", "Current"), clar.options)
    }

    @Test
    fun busyConflictStoresAndDismissesCleanly() {
        val sm = OrbStateMachine()
        sm.onBusyConflict("new prompt")
        assertEquals("new prompt", sm.busyConflictPrompt)
        sm.dismissBusyConflict()
        assertNull(sm.busyConflictPrompt)
    }
}
