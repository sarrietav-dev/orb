package dev.orb.gliff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DesktopTransformTest {
    @Test
    fun portraitLetterboxesAndRejectsOutOfVideoTaps() {
        val tf = DesktopTransform(
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            streamWidth = 1904,
            streamHeight = 1072,
            scaleMilli = 992,
        )
        // Top letterbox bar should be rejected
        assertNull(tf.screenToLogical(540f, 100f))
        // Bottom letterbox bar should be rejected
        assertNull(tf.screenToLogical(540f, 2300f))
        // Center should map to ~center of 1920x1080 logical space
        val center = tf.screenToLogical(540f, 1200f)
        assertNotNull(center)
        assertEquals(959.6, center!!.first, 2.0)
        assertEquals(540.3, center.second, 2.0)
    }

    @Test
    fun landscapeFitsAndRoundTripsLogicalCursor() {
        val tf = DesktopTransform(
            viewportWidth = 2400f,
            viewportHeight = 1080f,
            streamWidth = 1904,
            streamHeight = 1072,
            scaleMilli = 992,
        )
        val screen = tf.logicalToScreen(400.0, 250.0)!!
        val back = tf.screenToLogical(screen.first, screen.second)!!
        assertEquals(400.0, back.first, 1.0)
        assertEquals(250.0, back.second, 1.0)
    }

    @Test
    fun zoomClampsPanAndPreservesMapping() {
        val tf = DesktopTransform(1080f, 2400f, 1920, 1080, 1000)
            .withZoomPan(2.5f, 99999f, -99999f)
        assertEquals(2.5f, tf.zoom, 0.001f)
        val reset = tf.reset()
        assertEquals(1f, reset.zoom, 0.001f)
        assertEquals(0f, reset.panX, 0.001f)
    }

    @Test
    fun focalPointZoomKeepsTargetUnderFingersAndPreservesAspectRatio() {
        val base = DesktopTransform(
            viewportWidth = 2400f,
            viewportHeight = 1080f,
            streamWidth = 1904,
            streamHeight = 1072,
            scaleMilli = 992,
        )
        val expectedAspect = 1904f / 1072f
        for (z in listOf(1.0f, 1.5f, 2.5f, 4.0f)) {
            val zoomed = base.withZoomPan(z, 0f, 0f)
            val aspect = zoomed.videoRect.width / zoomed.videoRect.height
            assertEquals("Aspect ratio warped at zoom=$z", expectedAspect, aspect, 0.001f)
        }

        val focusX = 950f
        val focusY = 480f
        val before = base.screenToLogical(focusX, focusY)!!
        val afterTf = base.withZoomAround(2.0f, focusX, focusY)
        val after = afterTf.screenToLogical(focusX, focusY)!!
        assertEquals(before.first, after.first, 1.0)
        assertEquals(before.second, after.second, 1.0)
    }
}
