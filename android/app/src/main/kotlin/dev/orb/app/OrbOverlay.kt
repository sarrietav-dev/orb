package dev.orb.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compact Phase 3 Orb overlays:
 * - Zero chat UI, zero hidden reasoning/chain-of-thought.
 * - Takeover banner ("You have control" + Resume / Stop)
 * - Listening / Reviewing (also serves as typed fallback)
 * - Processing compact 1–2 line observed-event status pill (tap for Stop + safe event list)
 * - Unmistakable Approval modal (Action / Target / Effect + Approve once / Deny)
 * - Clarification card
 * - Busy conflict dialog (Stop & Replace vs Wait)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OrbStateOverlays(
    orbState: OrbStateMachine.State,
    busyConflictPrompt: String?,
    onCancelListening: () -> Unit,
    onSubmitPrompt: (String, Boolean) -> Unit,
    onCancelReview: () -> Unit,
    onStopTask: () -> Unit,
    onResumeTask: () -> Unit,
    onApproveAction: (taskId: String, actionId: String, approveOnce: Boolean) -> Unit,
    onAnswerClarification: (taskId: String, answer: String) -> Unit,
    onDismissTransient: () -> Unit,
    onDismissBusyConflict: () -> Unit,
) {
    var showTaskDrawer by remember { mutableStateOf(false) }

    // 1. Top "You have control" takeover banner
    if (orbState is OrbStateMachine.State.TakeoverPaused) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 10.dp, start = 12.dp, end = 60.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xEE1E2636),
                tonalElevation = 8.dp,
                modifier = Modifier.testTag("takeover_banner"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(OrbColors.Warning))
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            "You have control",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = OrbColors.TextPrimary,
                        )
                        Text(
                            if (orbState.acked) "Agent paused — resume or stop anytime" else "Pausing agent…",
                            fontSize = 11.sp,
                            color = OrbColors.TextSecondary,
                        )
                    }
                    Button(
                        onClick = onResumeTask,
                        colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                        shape = RoundedCornerShape(9.dp),
                    ) {
                        Text("Resume", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = onStopTask) {
                        Text("Stop", fontSize = 12.sp, color = OrbColors.Danger)
                    }
                }
            }
        }
    }

    // 2. Listening pill (animated pulsing ring + 1-line partial transcript + Cancel)
    if (orbState is OrbStateMachine.State.Listening) {
        val pulse = rememberInfiniteTransition(label = "orb_pulse")
        val s by pulse.animateFloat(
            initialValue = 0.85f,
            targetValue = 1.25f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "orb_pulse_scale",
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 84.dp, start = 16.dp, end = 16.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0xEE171A21),
                tonalElevation = 8.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(12.dp).scale(s).clip(CircleShape).background(OrbColors.Danger))
                    Text(
                        orbState.partialTranscript.ifBlank { "Listening…" },
                        fontSize = 13.sp,
                        color = OrbColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 260.dp),
                    )
                    TextButton(onClick = onCancelListening) {
                        Text("Cancel", fontSize = 12.sp, color = OrbColors.TextSecondary)
                    }
                }
            }
        }
    }

    // 3. Reviewing / Typed task input pill
    if (orbState is OrbStateMachine.State.Reviewing) {
        var text by remember(orbState.transcript) { mutableStateOf(orbState.transcript) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 84.dp, start = 16.dp, end = 16.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = OrbColors.Surface,
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Send task to Orb", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OrbColors.TextSecondary)
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = { Text("e.g. Check active workspace") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onCancelReview) { Text("Cancel") }
                        Button(
                            enabled = text.isNotBlank(),
                            onClick = { onSubmitPrompt(text.trim(), false) },
                            colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                        ) {
                            Text("Send", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }

    // 4. Compact 1-2 line observed-event status pill (tap for Stop + safe event list)
    if (orbState is OrbStateMachine.State.Processing) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 20.dp, start = 16.dp, end = 84.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AnimatedVisibility(visible = showTaskDrawer, enter = fadeIn(), exit = fadeOut()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xEE171A21),
                        tonalElevation = 8.dp,
                        modifier = Modifier.widthIn(max = 320.dp),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("Observed steps", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = OrbColors.TextSecondary)
                            orbState.recentEvents.forEach { ev ->
                                Text("• $ev", fontSize = 12.sp, color = OrbColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                Button(
                                    onClick = { showTaskDrawer = false; onStopTask() },
                                    colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Danger),
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text("Stop Agent", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0xEE171A21),
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .clickable { showTaskDrawer = !showTaskDrawer }
                        .testTag("orb_status_pill"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(OrbColors.Accent))
                        Text(
                            orbState.summary,
                            fontSize = 12.sp,
                            color = OrbColors.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 260.dp),
                        )
                    }
                }
            }
        }
    }

    // 5. Unmistakable Approval modal (Action / Target / Effect + Approve once / Deny)
    if (orbState is OrbStateMachine.State.Approval) {
        AlertDialog(
            onDismissRequest = { /* Explicit Approve once or Deny required */ },
            containerColor = OrbColors.SurfaceElevated,
            modifier = Modifier.testTag("approval_modal"),
            title = {
                Text("Approval Required", color = OrbColors.Warning, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DetailRow("Action", orbState.summary)
                    DetailRow("Target", orbState.target)
                    DetailRow("Effect", orbState.effect)
                    Text(
                        "Voice commands cannot approve this action. Tap explicitly.",
                        fontSize = 11.sp,
                        color = OrbColors.TextSecondary,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { onApproveAction(orbState.taskId, orbState.actionId, true) },
                    colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                ) {
                    Text("Approve once", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { onApproveAction(orbState.taskId, orbState.actionId, false) },
                ) {
                    Text("Deny", color = OrbColors.Danger, fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    // 6. Clarification card
    if (orbState is OrbStateMachine.State.Clarification) {
        var reply by remember { mutableStateOf("") }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 84.dp, start = 16.dp, end = 16.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = OrbColors.Surface,
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Quick question", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = OrbColors.Accent)
                    Text(orbState.question, fontSize = 13.sp, color = OrbColors.TextPrimary)
                    if (orbState.options.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            orbState.options.forEach { opt ->
                                OutlinedButton(onClick = { onAnswerClarification(orbState.taskId, opt) }) {
                                    Text(opt, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = reply,
                            onValueChange = { reply = it },
                            placeholder = { Text("Type reply…") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(enabled = reply.isNotBlank(), onClick = { onAnswerClarification(orbState.taskId, reply.trim()) }) {
                            Text("Reply")
                        }
                    }
                }
            }
        }
    }

    // 7. Transient Completed / Error pill
    if (orbState is OrbStateMachine.State.Completed || orbState is OrbStateMachine.State.Error) {
        val isErr = orbState is OrbStateMachine.State.Error
        val text = if (orbState is OrbStateMachine.State.Completed) orbState.summary else (orbState as OrbStateMachine.State.Error).message
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 20.dp, start = 16.dp, end = 84.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isErr) Color(0xEE351A20) else Color(0xEE18261E),
                tonalElevation = 6.dp,
                modifier = Modifier
                    .clickable { onDismissTransient() }
                    .testTag(if (isErr) "orb_error_pill" else "orb_completed_pill"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (isErr) OrbColors.Danger else OrbColors.Success))
                    Text(
                        text,
                        fontSize = 12.sp,
                        color = OrbColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 280.dp),
                    )
                }
            }
        }
    }

    // 8. Busy conflict dialog (Stop & Replace vs Wait)
    busyConflictPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = onDismissBusyConflict,
            containerColor = OrbColors.SurfaceElevated,
            title = { Text("Agent is already running", color = OrbColors.TextPrimary) },
            text = { Text("Stop the current task and run \"$prompt\", or wait for it to finish?", color = OrbColors.TextSecondary, fontSize = 13.sp) },
            confirmButton = {
                Button(
                    onClick = { onSubmitPrompt(prompt, true) },
                    colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                ) {
                    Text("Stop & Replace")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissBusyConflict) { Text("Wait") }
            },
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(label.uppercase(), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = OrbColors.TextSecondary)
        Text(value, fontSize = 13.sp, color = OrbColors.TextPrimary)
    }
}
