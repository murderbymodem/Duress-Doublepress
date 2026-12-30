package app.grapheneos.camera.duress

import androidx.camera.core.ZoomState

/**
 * The rear camera's zoom, in the form the zoom slider takes. CameraX only provides this for cameras
 * it runs itself.
 */
data class Zoom(private val ratio: Float, private val min: Float, private val max: Float) : ZoomState {
    override fun getZoomRatio() = ratio
    override fun getMinZoomRatio() = min
    override fun getMaxZoomRatio() = max

    /** As CameraX has it: the width of the view changes evenly, rather than the ratio. */
    override fun getLinearZoom() = if (max == min) 0f else (1 / min - 1 / ratio) / (1 / min - 1 / max)

    fun at(ratio: Float) = copy(ratio = ratio.coerceIn(min, max))

    fun atLinear(linear: Float) = at(1 / (1 / min - linear.coerceIn(0f, 1f) * (1 / min - 1 / max)))
}
