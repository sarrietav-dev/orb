package dev.orb.gliff

/**
 * Pure coordinate transformer between Android viewport pixels and Gliff logical output space.
 * Accounts for aspect-ratio fit, letterboxing, local pinch zoom/pan, and remote `scaleMilli`
 * (e.g. `1904x1072` stream with `scaleMilli = 992` mapping to `1920x1080` logical space).
 */
data class DesktopTransform(
    val viewportWidth: Float,
    val viewportHeight: Float,
    val streamWidth: Int,
    val streamHeight: Int,
    val scaleMilli: Int = 1000,
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    val logicalWidth: Float get() = if (scaleMilli > 0) streamWidth / (scaleMilli / 1000f) else streamWidth.toFloat()
    val logicalHeight: Float get() = if (scaleMilli > 0) streamHeight / (scaleMilli / 1000f) else streamHeight.toFloat()

    /** Base fit rectangle (zoom=1, pan=0) centered in viewport with aspect ratio preserved. */
    val baseFitRect: RectFData
        get() {
            if (viewportWidth <= 0f || viewportHeight <= 0f || streamWidth <= 0 || streamHeight <= 0) {
                return RectFData(0f, 0f, 0f, 0f)
            }
            val srcAspect = streamWidth.toFloat() / streamHeight.toFloat()
            val dstAspect = viewportWidth / viewportHeight
            return if (dstAspect > srcAspect) {
                val h = viewportHeight
                val w = h * srcAspect
                val left = (viewportWidth - w) / 2f
                RectFData(left, 0f, left + w, h)
            } else {
                val w = viewportWidth
                val h = w / srcAspect
                val top = (viewportHeight - h) / 2f
                RectFData(0f, top, w, top + h)
            }
        }

    /** Current drawn video rectangle after applying zoom and pan. */
    val videoRect: RectFData
        get() {
            val base = baseFitRect
            val z = zoom.coerceIn(1f, 5f)
            val cx = viewportWidth / 2f
            val cy = viewportHeight / 2f
            val w = base.width * z
            val h = base.height * z
            val left = cx + (base.left - cx) * z + panX
            val top = cy + (base.top - cy) * z + panY
            return RectFData(left, top, left + w, top + h)
        }

    fun withZoomPan(newZoom: Float, newPanX: Float, newPanY: Float): DesktopTransform {
        val z = newZoom.coerceIn(1f, 5f)
        val base = baseFitRect
        val maxPanX = ((base.width * z - viewportWidth).coerceAtLeast(0f)) / 2f
        val maxPanY = ((base.height * z - viewportHeight).coerceAtLeast(0f)) / 2f
        return copy(
            zoom = z,
            panX = newPanX.coerceIn(-maxPanX, maxPanX),
            panY = newPanY.coerceIn(-maxPanY, maxPanY),
        )
    }

    /** Zooms around a screen-space focal point (e.g. pinch midpoint) while applying midpoint drag. */
    fun withZoomAround(
        newZoom: Float,
        focusX: Float,
        focusY: Float,
        dPanX: Float = 0f,
        dPanY: Float = 0f,
    ): DesktopTransform {
        val oldZ = zoom.coerceIn(1f, 5f)
        val z = newZoom.coerceIn(1f, 5f)
        val ratio = z / oldZ
        val cx = viewportWidth / 2f
        val cy = viewportHeight / 2f
        val relX = focusX - cx
        val relY = focusY - cy
        val nextPanX = (relX + dPanX) - (relX - panX) * ratio
        val nextPanY = (relY + dPanY) - (relY - panY) * ratio
        return withZoomPan(z, nextPanX, nextPanY)
    }

    fun reset(): DesktopTransform = copy(zoom = 1f, panX = 0f, panY = 0f)

    /** Maps a touch point in viewport pixels to Gliff logical output coordinates, or null if outside video. */
    fun screenToLogical(sx: Float, sy: Float): Pair<Double, Double>? {
        val r = videoRect
        if (r.width <= 0f || r.height <= 0f) return null
        if (sx < r.left || sx > r.right || sy < r.top || sy > r.bottom) return null
        val nx = (sx - r.left) / r.width
        val ny = (sy - r.top) / r.height
        return (nx * logicalWidth).toDouble() to (ny * logicalHeight).toDouble()
    }

    /** Maps Gliff logical output coordinates (e.g. CursorPos) to viewport pixels. */
    fun logicalToScreen(lx: Double, ly: Double): Pair<Float, Float>? {
        val r = videoRect
        if (logicalWidth <= 0f || logicalHeight <= 0f || r.width <= 0f || r.height <= 0f) return null
        val nx = (lx / logicalWidth).toFloat()
        val ny = (ly / logicalHeight).toFloat()
        return (r.left + nx * r.width) to (r.top + ny * r.height)
    }

    data class RectFData(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }
}
