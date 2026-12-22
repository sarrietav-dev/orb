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
        var keyboardVisible: Boolean = false,
    ) {
        var transform = DesktopTransform(1000f, 1000f, 1904, 1072, 992)
        val motions = mutableListOf<Pair<Double, Double>>()
        val buttons = mutableListOf<Pair<Long, Boolean>>()
        val axes = mutableListOf<Triple<GliffCborCodec.Axis, Double, Boolean>>()
        var userClicks = 0
        var drags = mutableListOf<Boolean>()
        var showKeyboardCalls = 0

        val controller = DesktopGestureController(
            getTransform = { transform },
            setTransform = { transform = it },
            isLive = { live },
            isTrackpadMode = { trackpad },
            onUserDesktopTouch = { allowTouch },
            onPointerMotion = { x, y -> motions.add(x to y) },
            onPointerButton = { b, p -> buttons.add(b to p) },
            onPointerAxis = { a, v, _, stop -> axes.add(Triple(a, v, stop)) },
            onDesktopUserClick = { userClicks++ },
            onDragStateChanged = { drags.add(it) },
            isKeyboardVisible = { keyboardVisible },
            onShowKeyboard = { showKeyboardCalls++ },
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

    @Test
    fun singleFingerSwipeUnzoomedScrollsDesktopAndSendsAxisStop() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cx = vr.left + vr.width / 2f
        val cy = vr.top + vr.height / 2f

        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, cx, cy)), 100)
        // Swipe up (dy negative -> positive vertical axis scroll down)
        h.controller.onGestureMove(listOf(DesktopGestureController.Ptr(1, cx, cy - 40f)), 120)
        h.controller.onGestureMove(listOf(DesktopGestureController.Ptr(1, cx, cy - 80f)), 140)
        h.controller.onGestureEnd(160)

        assertTrue("Expected cursor positioned inside video before scroll", h.motions.isNotEmpty())
        assertTrue("Expected no clicks on swipe", h.buttons.isEmpty())
        val scrollEvents = h.axes.filter { !it.third && it.first == GliffCborCodec.Axis.VERTICAL }
        assertTrue("Expected vertical scroll events", scrollEvents.isNotEmpty())
        assertTrue("Expected positive vertical delta when swiping up", scrollEvents.all { it.second > 0.0 })
        assertTrue("Expected axis stop=true for vertical", h.axes.any { it.first == GliffCborCodec.Axis.VERTICAL && it.third })
        assertTrue("Expected axis stop=true for horizontal", h.axes.any { it.first == GliffCborCodec.Axis.HORIZONTAL && it.third })
    }

    @Test
    fun singleFingerSwipeWhenZoomedPansViewportWithoutScrolling() {
        val h = Harness()
        h.transform = h.transform.withZoomPan(2.0f, 0f, 0f)
        val vr = h.transform.videoRect
        val cx = vr.left + vr.width / 2f
        val cy = vr.top + vr.height / 2f

        h.controller.onGestureStart(listOf(DesktopGestureController.Ptr(1, cx, cy)), 100)
        h.controller.onGestureMove(listOf(DesktopGestureController.Ptr(1, cx + 40f, cy + 30f)), 120)
        h.controller.onGestureEnd(150)

        assertTrue("Expected viewport panX updated", h.transform.panX != 0f)
        assertTrue("Expected no scroll events when zoomed", h.axes.isEmpty())
        assertTrue("Expected no clicks when panning", h.buttons.isEmpty())
    }

    @Test
    fun twoFingerSlow120HzScrollLatchesCumulativelyAndSendsAxisStop() {
        val h = Harness()
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f

        h.controller.onGestureStart(
            listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 500f, cy)),
            100,
        )
        // 10 small 4px frames simulating a 120Hz screen
        for (i in 1..10) {
            val y = cy + i * 4f
            h.controller.onGestureMove(
                listOf(DesktopGestureController.Ptr(1, 400f, y), DesktopGestureController.Ptr(2, 500f, y)),
                100L + i * 8L,
            )
        }
        assertEquals(DesktopGestureController.TwoFingerLatch.SCROLL, h.controller.currentLatch())
        assertTrue("Expected cursor positioned before two-finger scroll", h.motions.isNotEmpty())
        assertTrue("Expected vertical scroll events", h.axes.any { it.first == GliffCborCodec.Axis.VERTICAL && !it.third })

        h.controller.onGestureEnd(200)
        assertTrue("Expected axis stop=true for vertical", h.axes.any { it.first == GliffCborCodec.Axis.VERTICAL && it.third })
        assertTrue("Expected no clicks on two-finger scroll", h.buttons.isEmpty())
    }

    @Test
    fun twoFingerSwipeUpShowsKeyboardWithoutScrollingOrClicking() {
        val h = Harness(keyboardVisible = false)
        val vr = h.transform.videoRect
        val cy = vr.top + vr.height / 2f

        h.controller.onGestureStart(
            listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 500f, cy)),
            100,
        )
        for (i in 1..10) {
            val y = cy - i * 8f
            h.controller.onGestureMove(
                listOf(DesktopGestureController.Ptr(1, 400f, y), DesktopGestureController.Ptr(2, 500f, y)),
                100L + i * 8L,
            )
        }
        assertEquals(DesktopGestureController.TwoFingerLatch.SHOW_KEYBOARD, h.controller.currentLatch())
        assertEquals(1, h.showKeyboardCalls)
        h.controller.onGestureEnd(200)
        assertTrue("Expected no scroll events when showing keyboard", h.axes.isEmpty())
        assertTrue("Expected no clicks when showing keyboard", h.buttons.isEmpty())

        // Once keyboard is visible, a two-finger upward swipe scrolls normally instead of re-triggering.
        h.keyboardVisible = true
        h.controller.onGestureStart(
            listOf(DesktopGestureController.Ptr(1, 400f, cy), DesktopGestureController.Ptr(2, 500f, cy)),
            300,
        )
        for (i in 1..10) {
            val y = cy - i * 8f
            h.controller.onGestureMove(
                listOf(DesktopGestureController.Ptr(1, 400f, y), DesktopGestureController.Ptr(2, 500f, y)),
                300L + i * 8L,
            )
        }
        assertEquals(DesktopGestureController.TwoFingerLatch.SCROLL, h.controller.currentLatch())
        assertEquals(1, h.showKeyboardCalls)
        h.controller.onGestureEnd(400)
        assertTrue("Expected scroll events when keyboard already visible", h.axes.any { !it.third })
    }
}
