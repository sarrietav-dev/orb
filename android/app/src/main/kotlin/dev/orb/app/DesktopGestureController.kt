package dev.orb.app

import dev.orb.gliff.DesktopTransform
import dev.orb.gliff.GliffCborCodec
import dev.orb.gliff.GliffKeyMapper
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure, JVM-testable manual pointer/gesture state machine supporting:
 * - Direct-touch mode (default):
 *   - Single tap -> left click at exact transformed logical coordinates
 *   - Double tap -> exact 2 left clicks (never swallowed by zoom reset)
 *   - Two-finger tap -> right click
 *   - Long press (stationary) -> right click; long press + move -> left drag
 *   - Two-finger drag -> smooth scroll OR pinch zoom with gesture latching
 *     (once pinch crosses scale/spread threshold, scroll & click are suppressed until all pointers lift)
 *   - Single-finger drag when zoomed > 1.0f -> pan viewport
 * - Precision trackpad mode (optional toggle in edge menu):
 *   - Single-finger drag -> relative cursor movement
 *   - Tap -> left click at virtual cursor
 *   - Two-finger tap -> right click; two-finger drag -> scroll
 * - Safety invariants:
 *   - Blocks all pointer emission when stream is not live (stale frame)
 *   - Blocks direct-touch emission outside `videoRect`
 *   - Calls `onUserDesktopTouch()` before forwarding; returning false blocks emission (takeover gate)
 */
class DesktopGestureController(
    private val getTransform: () -> DesktopTransform,
    private val setTransform: (DesktopTransform) -> Unit,
    private val isLive: () -> Boolean,
    private val isTrackpadMode: () -> Boolean,
    private val onUserDesktopTouch: () -> Boolean = { true },
    private val onPointerMotion: (x: Double, y: Double) -> Unit,
    private val onPointerButton: (button: Long, pressed: Boolean) -> Unit,
    private val onPointerAxis: (axis: GliffCborCodec.Axis, value: Double, discrete: Int?, stop: Boolean) -> Unit,
    private val onDesktopUserClick: () -> Unit = {},
    private val onDragStateChanged: (Boolean) -> Unit = {},
    private val touchSlopPx: Float = 16f,
    private val pinchSpreadThresholdPx: Float = 18f,
    private val pinchScaleThreshold: Float = 0.08f,
    private val doubleTapTimeoutMs: Long = 300L,
    private val longPressTimeoutMs: Long = 480L,
    private val trackpadSensitivity: Double = 1.4,
    private val scrollGain: Double = 0.85,
    private val isKeyboardVisible: () -> Boolean = { false },
    private val onShowKeyboard: () -> Unit = {},
    private val twoFingerSwipeUpThresholdPx: Float = 56f,
) {
    enum class TwoFingerLatch { NONE, SCROLL, PINCH_ZOOM, SHOW_KEYBOARD }

    data class Ptr(val id: Long, val x: Float, val y: Float)

    private var activePointers = emptyList<Ptr>()
    private var primaryDownX = 0f
    private var primaryDownY = 0f
    private var primaryDownTime = 0L
    private var movedBeyondSlop = false
    private var isDraggingLeft = false
    private var longPressFired = false
    private var hadMultiTouch = false
    private var twoFingerLatch = TwoFingerLatch.NONE
    private var initialSpread = 0f
    private var prevSpread = 0f
    private var initialMidX = 0f
    private var initialMidY = 0f
    private var prevMidX = 0f
    private var prevMidY = 0f
    private var prevSingleX = 0f
    private var prevSingleY = 0f
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var twoFingerMoved = false
    private var isSingleFingerScrolling = false
    private var scrollCursorPositioned = false
    private var gestureBlockedByGate = false

    // Virtual cursor position in logical coordinates (used in trackpad mode)
    var trackpadX: Double = 0.0
        private set
    var trackpadY: Double = 0.0
        private set
    private var trackpadInitialized = false

    fun currentLatch(): TwoFingerLatch = twoFingerLatch

    fun isDragActive(): Boolean = isDraggingLeft

    fun onGestureStart(pointers: List<Ptr>, nowMs: Long) {
        if (!isLive()) {
            gestureBlockedByGate = true
            return
        }
        if (!onUserDesktopTouch()) {
            gestureBlockedByGate = true
            return
        }
        gestureBlockedByGate = false
        activePointers = pointers
        if (pointers.size == 1) {
            val p = pointers[0]
            primaryDownX = p.x
            primaryDownY = p.y
            prevSingleX = p.x
            prevSingleY = p.y
            primaryDownTime = nowMs
            movedBeyondSlop = false
            isDraggingLeft = false
            longPressFired = false
            hadMultiTouch = false
            twoFingerLatch = TwoFingerLatch.NONE
            twoFingerMoved = false
            isSingleFingerScrolling = false
            scrollCursorPositioned = false
            ensureTrackpadInit()
        } else if (pointers.size >= 2) {
            enterMultiTouch(pointers)
        }
    }

    fun onGestureMove(pointers: List<Ptr>, nowMs: Long) {
        if (gestureBlockedByGate || !isLive()) return
        val prevCount = activePointers.size
        activePointers = pointers

        if (pointers.size >= 2) {
            if (prevCount < 2) {
                enterMultiTouch(pointers)
                return
            }
            val (p0, p1) = pointers[0] to pointers[1]
            val spread = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
            val midX = (p0.x + p1.x) / 2f
            val midY = (p0.y + p1.y) / 2f
            val dMidX = midX - prevMidX
            val dMidY = midY - prevMidY
            val cumMidX = midX - initialMidX
            val cumMidY = midY - initialMidY
            val cumMidDist = hypot(cumMidX.toDouble(), cumMidY.toDouble()).toFloat()
            val spreadDelta = abs(spread - initialSpread)
            val scaleRatio = if (initialSpread > 1f) spread / initialSpread else 1f

            if (cumMidDist > touchSlopPx / 2f || spreadDelta > touchSlopPx / 2f) {
                twoFingerMoved = true
            }

            if (twoFingerLatch == TwoFingerLatch.NONE) {
                val isUpwardSwipe = !isKeyboardVisible() && cumMidY < 0f && abs(cumMidY) > abs(cumMidX) * 1.35f
                if (spreadDelta >= pinchSpreadThresholdPx && (spreadDelta > cumMidDist * 0.6f || abs(scaleRatio - 1f) >= pinchScaleThreshold)) {
                    twoFingerLatch = TwoFingerLatch.PINCH_ZOOM
                } else if (isUpwardSwipe) {
                    if (-cumMidY >= twoFingerSwipeUpThresholdPx) {
                        twoFingerLatch = TwoFingerLatch.SHOW_KEYBOARD
                        onShowKeyboard()
                    }
                } else if (cumMidDist >= touchSlopPx) {
                    twoFingerLatch = TwoFingerLatch.SCROLL
                }
            }

            when (twoFingerLatch) {
                TwoFingerLatch.PINCH_ZOOM -> {
                    val t = getTransform()
                    val stepZoom = if (prevSpread > 1f) (spread / prevSpread).coerceIn(0.5f, 2.0f) else 1f
                    setTransform(t.withZoomAround(t.zoom * stepZoom, prevMidX, prevMidY, dMidX, dMidY))
                }
                TwoFingerLatch.SCROLL -> {
                    if (!scrollCursorPositioned) {
                        if (isTrackpadMode()) {
                            onPointerMotion(trackpadX, trackpadY)
                        } else {
                            val logical = getTransform().screenToLogical(initialMidX, initialMidY)
                            if (logical != null) {
                                onPointerMotion(logical.first, logical.second)
                            }
                        }
                        scrollCursorPositioned = true
                    }
                    if (abs(dMidY) > 0.5f) {
                        val value = (-dMidY * scrollGain).toDouble()
                        onPointerAxis(GliffCborCodec.Axis.VERTICAL, value, null, false)
                    }
                    if (abs(dMidX) > 0.5f) {
                        val value = (-dMidX * scrollGain).toDouble()
                        onPointerAxis(GliffCborCodec.Axis.HORIZONTAL, value, null, false)
                    }
                }
                TwoFingerLatch.SHOW_KEYBOARD,
                TwoFingerLatch.NONE -> Unit
            }

            prevSpread = spread
            prevMidX = midX
            prevMidY = midY
            return
        }

        if (pointers.size == 1 && !hadMultiTouch) {
            val p = pointers[0]
            val dx = p.x - prevSingleX
            val dy = p.y - prevSingleY
            prevSingleX = p.x
            prevSingleY = p.y
            val dist = hypot((p.x - primaryDownX).toDouble(), (p.y - primaryDownY).toDouble()).toFloat()
            if (dist > touchSlopPx) movedBeyondSlop = true

            if (isDraggingLeft) {
                movePointerDirect(p.x, p.y)
            } else if (isTrackpadMode()) {
                if (movedBeyondSlop) {
                    moveTrackpadRelative(dx, dy)
                }
            } else if (getTransform().zoom > 1.01f && movedBeyondSlop) {
                val t = getTransform()
                setTransform(t.withZoomPan(t.zoom, t.panX + dx, t.panY + dy))
            } else if (movedBeyondSlop) {
                val startLogical = getTransform().screenToLogical(primaryDownX, primaryDownY)
                if (!isSingleFingerScrolling && startLogical != null) {
                    onPointerMotion(startLogical.first, startLogical.second)
                    isSingleFingerScrolling = true
                }
                if (isSingleFingerScrolling) {
                    if (abs(dy) > 0.5f) {
                        onPointerAxis(GliffCborCodec.Axis.VERTICAL, (-dy * scrollGain).toDouble(), null, false)
                    }
                    if (abs(dx) > 0.5f) {
                        onPointerAxis(GliffCborCodec.Axis.HORIZONTAL, (-dx * scrollGain).toDouble(), null, false)
                    }
                }
            }
        }
    }

    /** Called by timer when single stationary finger reaches long-press threshold. */
    fun onLongPressTick(nowMs: Long) {
        if (gestureBlockedByGate || !isLive()) return
        if (activePointers.size != 1 || hadMultiTouch || movedBeyondSlop || longPressFired) return
        if (nowMs - primaryDownTime < longPressTimeoutMs) return
        if (!isTrackpadMode() && getTransform().screenToLogical(primaryDownX, primaryDownY) == null) return

        longPressFired = true
        if (isTrackpadMode()) {
            onPointerMotion(trackpadX, trackpadY)
        } else {
            val logical = getTransform().screenToLogical(primaryDownX, primaryDownY) ?: return
            onPointerMotion(logical.first, logical.second)
        }
        onPointerButton(GliffKeyMapper.BTN_LEFT, true)
        isDraggingLeft = true
        onDragStateChanged(true)
    }

    fun onGestureEnd(nowMs: Long) {
        if (gestureBlockedByGate || !isLive()) {
            resetInternal()
            return
        }

        if (isDraggingLeft) {
            onPointerButton(GliffKeyMapper.BTN_LEFT, false)
            isDraggingLeft = false
            onDragStateChanged(false)
            resetInternal()
            return
        }

        if (isSingleFingerScrolling) {
            emitScrollStop()
            resetInternal()
            return
        }

        if (hadMultiTouch) {
            if (twoFingerLatch == TwoFingerLatch.SCROLL) {
                emitScrollStop()
            } else if (twoFingerLatch == TwoFingerLatch.NONE && !twoFingerMoved) {
                // Two-finger tap -> right click ONLY if pinch never latched and fingers stayed still.
                if (isTrackpadMode()) {
                    onPointerMotion(trackpadX, trackpadY)
                    emitClick(GliffKeyMapper.BTN_RIGHT)
                } else {
                    val logical = getTransform().screenToLogical(prevMidX, prevMidY)
                    if (logical != null) {
                        onPointerMotion(logical.first, logical.second)
                        emitClick(GliffKeyMapper.BTN_RIGHT)
                    }
                }
            }
            resetInternal()
            return
        }

        if (!movedBeyondSlop && !longPressFired && activePointers.size == 1) {
            val isDouble = (nowMs - lastTapUpTime) <= doubleTapTimeoutMs &&
                hypot((primaryDownX - lastTapX).toDouble(), (primaryDownY - lastTapY).toDouble()) < touchSlopPx * 3f
            if (isTrackpadMode()) {
                onPointerMotion(trackpadX, trackpadY)
                emitClick(GliffKeyMapper.BTN_LEFT)
                onDesktopUserClick()
            } else {
                val logical = getTransform().screenToLogical(primaryDownX, primaryDownY)
                if (logical != null) {
                    onPointerMotion(logical.first, logical.second)
                    emitClick(GliffKeyMapper.BTN_LEFT)
                    onDesktopUserClick()
                }
            }
            lastTapUpTime = if (isDouble) 0L else nowMs
            lastTapX = primaryDownX
            lastTapY = primaryDownY
        }

        resetInternal()
    }

    /** If a long-press occurred and ended without moving, upgrade to right-click semantics helper. */
    fun cancelActiveDrag() {
        if (isDraggingLeft) {
            onPointerButton(GliffKeyMapper.BTN_LEFT, false)
            isDraggingLeft = false
            onDragStateChanged(false)
        }
        if (isSingleFingerScrolling || twoFingerLatch == TwoFingerLatch.SCROLL) {
            emitScrollStop()
        }
        resetInternal()
    }

    private fun enterMultiTouch(pointers: List<Ptr>) {
        if (isDraggingLeft) {
            onPointerButton(GliffKeyMapper.BTN_LEFT, false)
            isDraggingLeft = false
            onDragStateChanged(false)
        }
        if (isSingleFingerScrolling) {
            emitScrollStop()
            isSingleFingerScrolling = false
        }
        hadMultiTouch = true
        twoFingerLatch = TwoFingerLatch.NONE
        twoFingerMoved = false
        scrollCursorPositioned = false
        val p0 = pointers[0]
        val p1 = pointers[1]
        initialSpread = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
        prevSpread = initialSpread
        initialMidX = (p0.x + p1.x) / 2f
        initialMidY = (p0.y + p1.y) / 2f
        prevMidX = initialMidX
        prevMidY = initialMidY
    }

    private fun movePointerDirect(sx: Float, sy: Float) {
        val logical = getTransform().screenToLogical(sx, sy) ?: return
        onPointerMotion(logical.first, logical.second)
    }

    private fun moveTrackpadRelative(dx: Float, dy: Float) {
        ensureTrackpadInit()
        val t = getTransform()
        val maxX = t.logicalWidth.toDouble().coerceAtLeast(1.0)
        val maxY = t.logicalHeight.toDouble().coerceAtLeast(1.0)
        trackpadX = (trackpadX + dx * trackpadSensitivity).coerceIn(0.0, maxX - 1.0)
        trackpadY = (trackpadY + dy * trackpadSensitivity).coerceIn(0.0, maxY - 1.0)
        onPointerMotion(trackpadX, trackpadY)
    }

    private fun ensureTrackpadInit() {
        if (!trackpadInitialized) {
            val t = getTransform()
            trackpadX = t.logicalWidth / 2.0
            trackpadY = t.logicalHeight / 2.0
            trackpadInitialized = true
        }
    }

    private fun emitClick(button: Long) {
        onPointerButton(button, true)
        onPointerButton(button, false)
    }

    private fun emitScrollStop() {
        onPointerAxis(GliffCborCodec.Axis.VERTICAL, 0.0, null, true)
        onPointerAxis(GliffCborCodec.Axis.HORIZONTAL, 0.0, null, true)
    }

    private fun resetInternal() {
        activePointers = emptyList()
        movedBeyondSlop = false
        longPressFired = false
        hadMultiTouch = false
        twoFingerLatch = TwoFingerLatch.NONE
        twoFingerMoved = false
        isSingleFingerScrolling = false
        scrollCursorPositioned = false
        gestureBlockedByGate = false
    }
}
