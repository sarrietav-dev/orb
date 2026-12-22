package dev.orb.app

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.orb.gliff.DesktopTransform
import dev.orb.gliff.GliffCborCodec
import dev.orb.gliff.GliffKeyMapper
import dev.orb.gliff.GliffSessionClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

enum class OrbCorner { BottomEnd, BottomStart, TopEnd, TopStart }

@Composable
fun DesktopViewerScreen(
    hostLabel: String,
    streamState: GliffSessionClient.StreamState,
    cursor: GliffSessionClient.CursorSnapshot?,
    stats: GliffSessionClient.StreamStats?,
    outputs: List<String>,
    selectedOutput: String,
    activeAgent: String,
    sensitiveFocus: Boolean,
    keyboardVisible: Boolean,
    noticeMessage: String?,
    modifierStates: Map<ModifierKey, StickyKeyState>,
    orbState: OrbStateMachine.State,
    busyConflictPrompt: String?,
    reviewBeforeSend: Boolean,
    sendLogsToHost: Boolean,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectOutput: (String) -> Unit,
    onOrbClick: () -> Unit,
    onSwitchHost: () -> Unit,
    onPointerMotion: (Double, Double) -> Unit,
    onPointerButton: (Long, Boolean) -> Unit,
    onPointerAxis: (GliffCborCodec.Axis, Double, Int?, Boolean) -> Unit,
    onUserDesktopClick: () -> Unit,
    onUserDesktopTouch: () -> Boolean,
    onSetKeyboardVisible: (Boolean) -> Unit,
    onCommitText: (String) -> Unit,
    onKeyTap: (Long) -> Unit,
    onToggleModifier: (ModifierKey) -> Unit,
    onSendChord: (List<Long>, Long) -> Unit,
    onClearNotice: () -> Unit,
    onOpenTypedTask: () -> Unit,
    onToggleReviewBeforeSend: (Boolean) -> Unit,
    onToggleSendLogsToHost: (Boolean) -> Unit,
    onCancelListening: () -> Unit,
    onSubmitPrompt: (String, Boolean) -> Unit,
    onCancelReview: () -> Unit,
    onStopTask: () -> Unit,
    onResumeTask: () -> Unit,
    onApproveAction: (String, String, Boolean) -> Unit,
    onAnswerClarification: (String, String) -> Unit,
    onDismissTransientOrb: () -> Unit,
    onDismissBusyConflict: () -> Unit,
) {
    val ctx = LocalContext.current
    val config = LocalConfiguration.current
    val scope = rememberCoroutineScope()
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val cornerKey = if (isLandscape) "orb_corner_land" else "orb_corner_port"
    val prefs = remember { ctx.getSharedPreferences("orb_ui_prefs", Context.MODE_PRIVATE) }

    var corner by remember(cornerKey) {
        val saved = prefs.getString(cornerKey, OrbCorner.BottomEnd.name)
        mutableStateOf(runCatching { OrbCorner.valueOf(saved ?: "") }.getOrDefault(OrbCorner.BottomEnd))
    }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    var showMenu by remember { mutableStateOf(false) }
    var showDebugStats by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(prefs.getBoolean("trackpad_mode", false)) }
    var showTransientPill by remember { mutableStateOf(true) }
    var dragActive by remember { mutableStateOf(false) }
    var transform by remember {
        mutableStateOf(DesktopTransform(1080f, 1920f, 1904, 1072, 992))
    }
    var imeProxyRef by remember { mutableStateOf<RemoteImeProxyView?>(null) }

    val latestStreamState = remember { mutableStateOf(streamState) }
    latestStreamState.value = streamState
    val latestTrackpad = remember { mutableStateOf(trackpadMode) }
    latestTrackpad.value = trackpadMode
    val latestKeyboardVisible = remember { mutableStateOf(keyboardVisible) }
    latestKeyboardVisible.value = keyboardVisible
    val latestTransform = remember { mutableStateOf(transform) }
    latestTransform.value = transform

    val gestureController = remember {
        DesktopGestureController(
            getTransform = { latestTransform.value },
            setTransform = { next ->
                latestTransform.value = next
                transform = next
            },
            isLive = { latestStreamState.value is GliffSessionClient.StreamState.Live },
            isTrackpadMode = { latestTrackpad.value },
            onUserDesktopTouch = onUserDesktopTouch,
            onPointerMotion = onPointerMotion,
            onPointerButton = onPointerButton,
            onPointerAxis = onPointerAxis,
            onDesktopUserClick = onUserDesktopClick,
            onDragStateChanged = { dragActive = it },
            isKeyboardVisible = { latestKeyboardVisible.value },
            onShowKeyboard = { onSetKeyboardVisible(true) },
        )
    }

    LaunchedEffect(streamState) {
        showTransientPill = true
        if (streamState is GliffSessionClient.StreamState.Live) {
            transform = transform.copy(
                streamWidth = streamState.width,
                streamHeight = streamState.height,
                scaleMilli = streamState.scaleMilli,
            )
            delay(2500)
            showTransientPill = false
        } else {
            gestureController.cancelActiveDrag()
        }
    }

    // Show or hide soft keyboard cleanly through the app-owned RemoteImeProxyView
    LaunchedEffect(keyboardVisible, imeProxyRef) {
        val proxy = imeProxyRef ?: return@LaunchedEffect
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return@LaunchedEffect
        if (keyboardVisible) {
            proxy.requestFocus()
            imm.showSoftInput(proxy, InputMethodManager.SHOW_IMPLICIT)
        } else {
            imm.hideSoftInputFromWindow(proxy.windowToken, 0)
        }
    }

    LaunchedEffect(noticeMessage) {
        if (noticeMessage != null) {
            delay(4000)
            onClearNotice()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val density = LocalDensity.current
        val vwPx = with(density) { maxWidth.toPx() }
        val vhPx = with(density) { maxHeight.toPx() }

        // Hidden focusable IME proxy anchored inside the activity hierarchy (never an OS IME service)
        AndroidView(
            modifier = Modifier
                .size(1.dp)
                .testTag("remote_ime_proxy"),
            factory = { context ->
                RemoteImeProxyView(context).apply {
                    onTextCommitted = { text -> onCommitText(text) }
                    onDeleteBackward = { count -> repeat(count) { onKeyTap(GliffKeyMapper.KEY_BACKSPACE) } }
                    onEditorEnter = { onKeyTap(GliffKeyMapper.KEY_ENTER) }
                }.also { imeProxyRef = it }
            },
            update = { view ->
                view.sensitiveContext = sensitiveFocus
            },
        )

        // Interactive desktop video surface + manual gesture layer inside safeDrawing bounds
        // (keeps desktop top bar/tabs away from system bars and camera cutouts; never squished by IME).
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .clipToBounds(),
        ) {
            val videoVpW = with(density) { maxWidth.toPx() }
            val videoVpH = with(density) { maxHeight.toPx() }
            val effectiveTransform = if (
                transform.viewportWidth != videoVpW || transform.viewportHeight != videoVpH
            ) {
                val orientationChanged = transform.viewportWidth > 0f && transform.viewportHeight > 0f &&
                    ((transform.viewportWidth > transform.viewportHeight) != (videoVpW > videoVpH))
                val resized = transform.copy(viewportWidth = videoVpW, viewportHeight = videoVpH)
                if (orientationChanged) resized.reset() else resized.withZoomPan(resized.zoom, resized.panX, resized.panY)
            } else {
                transform
            }
            latestTransform.value = effectiveTransform
            LaunchedEffect(videoVpW, videoVpH) {
                if (transform != effectiveTransform) {
                    transform = effectiveTransform
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                    var longPressJob: Job? = null
                    var gestureActive = false
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            val now = SystemClock.uptimeMillis()
                            val ptrs = pressed.map {
                                DesktopGestureController.Ptr(it.id.value, it.position.x, it.position.y)
                            }
                            when {
                                !gestureActive && pressed.isNotEmpty() -> {
                                    gestureActive = true
                                    gestureController.onGestureStart(ptrs, now)
                                    longPressJob?.cancel()
                                    if (pressed.size == 1) {
                                        longPressJob = scope.launch {
                                            delay(490)
                                            gestureController.onLongPressTick(SystemClock.uptimeMillis())
                                        }
                                    }
                                }
                                pressed.isNotEmpty() -> {
                                    if (pressed.size >= 2) longPressJob?.cancel()
                                    gestureController.onGestureMove(ptrs, now)
                                }
                                gestureActive -> {
                                    gestureActive = false
                                    longPressJob?.cancel()
                                    gestureController.onGestureEnd(now)
                                }
                            }
                            event.changes.forEach { it.consume() }
                        }
                    }
                },
        ) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("desktop_surface"),
                factory = { context ->
                    TextureView(context).apply {
                        isOpaque = false
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var surface: Surface? = null

                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                surface?.release()
                                val s = Surface(st)
                                surface = s
                                applyTextureTransform(this@apply, latestTransform.value)
                                onSurfaceReady(s)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                applyTextureTransform(this@apply, latestTransform.value)
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                onSurfaceDestroyed()
                                surface?.release()
                                surface = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                update = { tv ->
                    applyTextureTransform(tv, effectiveTransform)
                },
            )

            // Lightweight separate remote cursor overlay
            val cursorSnap = cursor
            val cursorBmp = cursorSnap?.bitmap
            if (streamState is GliffSessionClient.StreamState.Live && cursorSnap != null && cursorSnap.visible && cursorBmp != null) {
                val pos = effectiveTransform.logicalToScreen(cursorSnap.x, cursorSnap.y)
                if (pos != null) {
                    Image(
                        bitmap = cursorBmp.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.offset {
                            IntOffset((pos.first - cursorSnap.hotX).roundToInt(), (pos.second - cursorSnap.hotY).roundToInt())
                        },
                    )
                }
            }
            }
        }

        // Subtle drag-active pill when holding left button via long-press+drag
        AnimatedVisibility(
            visible = dragActive,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 42.dp),
        ) {
            Surface(shape = RoundedCornerShape(999.dp), color = OrbColors.Accent) {
                Text(
                    "Dragging — release to drop",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF0B0D12),
                )
            }
        }

        // Transient notice pill (e.g. XWayland non-ASCII warning)
        AnimatedVisibility(
            visible = noticeMessage != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 44.dp),
        ) {
            Surface(shape = RoundedCornerShape(10.dp), color = Color(0xEE2B1E14)) {
                Text(
                    noticeMessage ?: "",
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    fontSize = 11.sp,
                    color = OrbColors.Warning,
                )
            }
        }

        // Clearly marked offline / stale frame banner (never looks live when disconnected!)
        if (streamState is GliffSessionClient.StreamState.Disconnected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xAA0A0C10))
                    .testTag("stale_overlay"),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = OrbColors.Surface,
                    tonalElevation = 4.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("DISCONNECTED — STALE FRAME", color = OrbColors.Danger, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(streamState.reason, color = OrbColors.TextSecondary, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!streamState.fatal) {
                                Button(
                                    onClick = onReconnect,
                                    colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text(" Reconnect")
                                }
                            }
                            TextButton(onClick = onSwitchHost) {
                                Text("Change Host")
                            }
                        }
                    }
                }
            }
        }

        // Transient minimal connection pill (auto-hides when idle)
        AnimatedVisibility(
            visible = showTransientPill || streamState is GliffSessionClient.StreamState.Connecting,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 8.dp),
        ) {
            val (dot, label) = when (streamState) {
                is GliffSessionClient.StreamState.Connecting -> OrbColors.Warning to "Connecting to $hostLabel…"
                is GliffSessionClient.StreamState.Live -> OrbColors.Success to "$hostLabel · ${streamState.output} · ${streamState.width}×${streamState.height}"
                is GliffSessionClient.StreamState.Disconnected -> OrbColors.Danger to "Offline"
            }
            Surface(shape = RoundedCornerShape(999.dp), color = Color(0xCC171A21)) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                    Text(label, fontSize = 11.sp, color = OrbColors.TextPrimary)
                }
            }
        }

        // Optional on-demand debug stats overlay (off by default)
        if (showDebugStats && stats != null) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(10.dp),
                shape = RoundedCornerShape(8.dp),
                color = Color(0xCC0E1015),
            ) {
                Text(
                    "fps=${stats.fps} frames=${stats.framesDecoded} pipe=${stats.pipeline}\n${stats.width}x${stats.height} scale=${stats.scaleMilli} zoom=${"%.2f".format(transform.zoom)}",
                    modifier = Modifier.padding(8.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = OrbColors.Success,
                )
            }
        }

        // Dismiss scrim behind hamburger button and menu card so tapping outside closes the menu
        if (showMenu) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { showMenu = false },
                    )
                    .testTag("edge_menu_scrim"),
            )
        }

        // Edge menu trigger (minimal icon in top-end safe area)
        IconButton(
            onClick = { showMenu = !showMenu },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(6.dp)
                .size(40.dp)
                .clip(CircleShape)
                .background(Color(0x99171A21))
                .testTag("edge_menu_btn"),
        ) {
            Icon(Icons.Default.Menu, contentDescription = "Menu", tint = OrbColors.TextPrimary)
        }

        // Collapsible edge menu
        AnimatedVisibility(
            visible = showMenu,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 52.dp, end = 10.dp, bottom = 12.dp),
        ) {
            Surface(
                modifier = Modifier.width(240.dp),
                shape = RoundedCornerShape(14.dp),
                color = OrbColors.Surface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(hostLabel, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = OrbColors.TextPrimary)
                    if (activeAgent.isNotBlank()) {
                        Text("Agent: $activeAgent", fontSize = 11.sp, color = OrbColors.TextSecondary, fontFamily = FontFamily.Monospace)
                    }
                    TextButton(onClick = { showMenu = false; onOpenTypedTask() }) {
                        Text("Type Task for Orb", color = OrbColors.Accent)
                    }
                    TextButton(onClick = { showMenu = false; onSetKeyboardVisible(!keyboardVisible) }) {
                        Text(if (keyboardVisible) "Hide Keyboard" else "Show Keyboard", color = OrbColors.TextPrimary)
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Review Voice", fontSize = 12.sp, color = OrbColors.TextPrimary, modifier = Modifier.weight(1f))
                        Switch(checked = reviewBeforeSend, onCheckedChange = onToggleReviewBeforeSend)
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Trackpad Mode", fontSize = 12.sp, color = OrbColors.TextPrimary, modifier = Modifier.weight(1f))
                        Switch(
                            checked = trackpadMode,
                            onCheckedChange = {
                                trackpadMode = it
                                prefs.edit().putBoolean("trackpad_mode", it).apply()
                            },
                        )
                    }
                    if (outputs.isNotEmpty()) {
                        Text("Output", fontSize = 11.sp, color = OrbColors.TextSecondary, modifier = Modifier.padding(horizontal = 8.dp))
                        outputs.forEach { outName ->
                            TextButton(
                                onClick = { showMenu = false; onSelectOutput(outName) },
                                modifier = Modifier.padding(0.dp),
                            ) {
                                Text(
                                    if (outName == selectedOutput) "● $outName" else outName,
                                    color = if (outName == selectedOutput) OrbColors.Accent else OrbColors.TextPrimary,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                    TextButton(onClick = { transform = transform.reset(); showMenu = false }) {
                        Text("Fit / Reset Zoom", color = OrbColors.TextPrimary)
                    }
                    TextButton(onClick = {
                        val activity = ctx as? android.app.Activity
                        if (activity != null) {
                            activity.requestedOrientation = if (isLandscape) {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            }
                        }
                        showMenu = false
                    }) {
                        Text(if (isLandscape) "Switch to Portrait" else "Switch to Landscape", color = OrbColors.TextPrimary)
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Debug Stats", fontSize = 12.sp, color = OrbColors.TextPrimary, modifier = Modifier.weight(1f))
                        Switch(checked = showDebugStats, onCheckedChange = { showDebugStats = it })
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Send Logs to Host", fontSize = 12.sp, color = OrbColors.TextPrimary, modifier = Modifier.weight(1f))
                        Switch(checked = sendLogsToHost, onCheckedChange = onToggleSendLogsToHost)
                    }
                    TextButton(onClick = { showMenu = false; onSwitchHost() }) {
                        Text("Switch Host", color = OrbColors.TextPrimary)
                    }
                    TextButton(onClick = { showMenu = false; onDisconnect() }) {
                        Text("Disconnect", color = OrbColors.Danger)
                    }
                }
            }
        }

        // Keyboard accessory strip pinned above IME / safeDrawing when keyboard is active
        if (keyboardVisible) {
            KeyboardAccessoryStrip(
                modifierStates = modifierStates,
                onToggleModifier = onToggleModifier,
                onTapKey = onKeyTap,
                onSendChord = onSendChord,
                onHideKeyboard = { onSetKeyboardVisible(false) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                            .union(WindowInsets.ime),
                    ),
            )
        } else {
            // Persistent floating Orb (hidden while soft keyboard strip owns bottom edge; snaps to corners)
            val orbAlign = when (corner) {
                OrbCorner.BottomEnd -> Alignment.BottomEnd
                OrbCorner.BottomStart -> Alignment.BottomStart
                OrbCorner.TopEnd -> Alignment.TopEnd
                OrbCorner.TopStart -> Alignment.TopStart
            }
            Box(
                modifier = Modifier
                    .align(orbAlign)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(16.dp)
                    .offset { IntOffset(dragOffsetX.roundToInt(), dragOffsetY.roundToInt()) }
                    .size(56.dp)
                    .shadow(10.dp, CircleShape)
                    .clip(CircleShape)
                    .background(OrbColors.Accent)
                    .testTag("floating_orb")
                    .pointerInput(cornerKey) {
                        detectDragGestures(
                            onDragEnd = {
                                val cx = when (corner) {
                                    OrbCorner.BottomEnd, OrbCorner.TopEnd -> vwPx + dragOffsetX
                                    OrbCorner.BottomStart, OrbCorner.TopStart -> dragOffsetX
                                }
                                val cy = when (corner) {
                                    OrbCorner.BottomEnd, OrbCorner.BottomStart -> vhPx + dragOffsetY
                                    OrbCorner.TopEnd, OrbCorner.TopStart -> dragOffsetY
                                }
                                val isRight = cx > vwPx / 2f
                                val isBottom = cy > vhPx / 2f
                                corner = when {
                                    isBottom && isRight -> OrbCorner.BottomEnd
                                    isBottom && !isRight -> OrbCorner.BottomStart
                                    !isBottom && isRight -> OrbCorner.TopEnd
                                    else -> OrbCorner.TopStart
                                }
                                prefs.edit().putString(cornerKey, corner.name).apply()
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragOffsetX += dragAmount.x
                                dragOffsetY += dragAmount.y
                            },
                        )
                    }
                    .clickable { onOrbClick() },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(24.dp)) {
                    val ink = Color(0xFF0B0D12)
                    val sw = size.width * 0.095f
                    drawRoundRect(
                        color = ink,
                        topLeft = Offset(size.width * 0.34f, size.height * 0.14f),
                        size = Size(size.width * 0.32f, size.height * 0.44f),
                        cornerRadius = CornerRadius(size.width * 0.16f, size.width * 0.16f),
                    )
                    drawArc(
                        color = ink,
                        startAngle = 0f,
                        sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(size.width * 0.20f, size.height * 0.34f),
                        size = Size(size.width * 0.60f, size.height * 0.38f),
                        style = Stroke(width = sw, cap = StrokeCap.Round),
                    )
                    drawLine(ink, Offset(size.width * 0.50f, size.height * 0.72f), Offset(size.width * 0.50f, size.height * 0.87f), sw, cap = StrokeCap.Round)
                    drawLine(ink, Offset(size.width * 0.34f, size.height * 0.87f), Offset(size.width * 0.66f, size.height * 0.87f), sw, cap = StrokeCap.Round)
                }
            }
        }

        // Phase 3 Orb voice / task / approval / takeover overlays
        OrbStateOverlays(
            orbState = orbState,
            busyConflictPrompt = busyConflictPrompt,
            onCancelListening = onCancelListening,
            onSubmitPrompt = onSubmitPrompt,
            onCancelReview = onCancelReview,
            onStopTask = onStopTask,
            onResumeTask = onResumeTask,
            onApproveAction = onApproveAction,
            onAnswerClarification = onAnswerClarification,
            onDismissTransient = onDismissTransientOrb,
            onDismissBusyConflict = onDismissBusyConflict,
        )
    }
}

private fun applyTextureTransform(tv: TextureView, tf: DesktopTransform) {
    val vpW = tf.viewportWidth
    val vpH = tf.viewportHeight
    val r = tf.videoRect
    if (vpW <= 0f || vpH <= 0f || r.width <= 0f || r.height <= 0f) return
    val m = Matrix()
    m.setRectToRect(
        RectF(0f, 0f, vpW, vpH),
        RectF(r.left, r.top, r.right, r.bottom),
        Matrix.ScaleToFit.FILL,
    )
    tv.setTransform(m)
    tv.invalidate()
}
