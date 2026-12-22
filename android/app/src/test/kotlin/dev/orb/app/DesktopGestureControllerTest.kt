package dev.orb.app

import dev.orb.gliff.DesktopTransform
import dev.orb.gliff.GliffCborCodec
import dev.orb.gliff.GliffKeyMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopGestureControllerTest {
    private class Harness(
        var live: Boolean = true,
        var trackpad: Boolean = false,
        var allowTouch: Boolean = true,
    ) {
        var transform = DesktopTransform(1000f, 1000f, 1904, 1072, 992)
        val motions = mutableListOf<Pair<Double, Double>>()
        val buttons = mutableListOf<Pair<Long, Boolean>>()
        val axes = mutableListOf<Pair<GliffCborCodec.Axis, Double>>()
        var userClicks = 0
        var drags = mutableListOf<Boolean>()

        val controller = DesktopGestureController(
            getTransform = { transform },
            setTransform = { transform = it },
            isLive = { live },
            isTrackpadMode = { trackpad },
            onUserDesktopTouch = { allowTouch },
            onPointerMotion = { x, y -> motions.add(x to y) },
            onPointerButton = { b, p -> buttons.add(b to p) },
            onPointerAxis = { a, v, _ -> axes.add(a to v) },
            onDesktopUserClick = { userClicks++ },
            onDragStateChanged = { drags.add(it) },
        )
    }

    @Test
    fun singleTapAndDoubleTapEmitExactClicksInsideVideo() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cx = vr.left + vr.width / 2f
        val cy = vr.top + vr.height / 2f

        // Tap 1
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, cx, cy)), 100)
        h.controller.onGestureEnd(150)
        // Tap 2 (within 300 ms)
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, cx + 2f, cy + 2f)), 240)
        h.controller.onGestureEnd(290)

        assertEquals(2, h.userClicks)
        assertEquals(
            listOf(
                GliffKeyMapper.BTN_LEFT to true,
                GliffKeyMapper.BTN_LEFT to false,
                GliffKeyMapper.BTN_LEFT to true,
                GliffKeyMapper.BTN_LEFT to false,
            ),
            h.buttons,
        )
    }

    @Test
    fun tapOutsideVideoRectAndStaleFrameAreBlocked() {
        val h = Harness()
        // Outside video rect (letterbox area near y=10)
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, 500f, 10f)), 100)
        h.controller.onGestureEnd(140)
        assertTrue(h.buttons.isEmpty())
        assertTrue(h.motions.isEmpty())

        // Stale frame
        h.live = false
        val vr = h.transform.videoRect
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, vr.left + 100f, vr.top + 100f)), 200)
        h.controller.onGestureEnd(240)
        assertTrue(h.buttons.isEmpty())
    }

    @Test
    fun takeoverGateBlocksForwarding() {
        val h = Harness(allowTouch = false)
        val vr = h.transform.videoRect
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, vr.left + 100f, vr.top + 100f)), 100)
        h.controller.onGestureEnd(150)
        assertTrue(h.buttons.isEmpty())
        assertTrue(h.motions.isEmpty())
    }

    @Test
    fun twoFingerTapEmitsRightClick() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f
        val ptrs = listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 600f, cy))
        h.controller.onGestureStart(ptrs, 100)
        h.controller.onGestureEnd(160)

        assertEquals(listOf(GliffKeyMapper.BTN_RIGHT to true, GliffKeyMapper.BTN_RIGHT to false), h.buttons)
        assertTrue(h.axes.isEmpty())
    }

    @Test
    fun pinchZoomLatchesAndSuppressesScrollAndClicks() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f
        h.controller.onGestureStart(
            listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 500f, cy)),
            100,
        )
        // Spread widens by 100 px AND midpoint shifts down by 20 px
        h.controller.onGestureMove(
            listOf(DesktopGestureController.Ptr(1, 350f, cy + 20f), DesktopGestureController.Ptr(2, 550f, cy + 20f)),
            140,
        )
        assertEquals(DesktopGestureController.TwoFingerLatch.PINCH_ZOOM, h.controller.currentLatch())
        assertTrue("Expected zoom > 1.0, got ${h.transform.zoom}", h.transform.zoom > 1.0f)

        h.controller.onGestureEnd(180)
        assertTrue("Pinch must NOT emit scroll axis events", h.axes.isEmpty())
        assertTrue("Pinch must NOT emit click events", h.buttons.isEmpty())
    }

    @Test
    fun twoFingerScrollEmitsAxisWhenNotPinching() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f
        h.controller.onGestureStart(
            listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 500f, cy)),
            100,
        )
        // Parallel move down by 50 px (zero spread change)
        h.controller.onGestureMove(
            listOf(DesktopGestureController.Ptr(1, 400f, cy + 50f), DesktopGestureController.Ptr(2, 500f, cy + 50f)),
            150,
        )
        assertEquals(DesktopGestureController.TwoFingerLatch.SCROLL, h.controller.currentLatch())
        assertTrue(h.axes.isNotEmpty())
        assertEquals(GliffCborCodec.Axis.VERTICAL, h.axes[0].first)
        h.controller.onGestureEnd(200)
        assertTrue(h.buttons.isEmpty())
    }

    @Test
    fun longPressAndMovePerformsLeftDrag() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, 300f, cy)), 100)
        h.controller.onLongPressTick(600)
        assertTrue(h.controller.isDragActive())
        h.controller.onGestureMove(listOf(DesktopGestureController.Ptr(1, 450f, cy + 10f)), 650)
        h.controller.onGestureEnd(700)

        assertEquals(listOf(GliffKeyMapper.BTN_LEFT to true, GliffKeyMapper.BTN_LEFT to false), h.buttons)
        assertTrue(h.motions.size >= 2)
        assertEquals(listOf(true, false), h.drags)
    }

    @Test
    fun trackpadModeMovesCursorRelatively() {
        val h = Harness(trackpad = true)
        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, 200f, 200f)), 100)
        val x0 = h.controller.trackpadX
        h.controller.onGestureMove(listOf(DesktopGestureController.Ptr(1, 260f, 220f)), 140)
        assertTrue(h.controller.trackpadX > x0)
        assertTrue(h.motions.isNotEmpty())
    }
}
