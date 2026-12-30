package app.grapheneos.camera.duress

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomTest {
    private val zoom = Zoom(1f, 0.5f, 8f)

    @Test
    fun staysWithinWhatTheCameraCanDo() {
        assertEquals(8f, zoom.at(20f).zoomRatio)
        assertEquals(0.5f, zoom.at(0.1f).zoomRatio)
    }

    @Test
    fun sliderCoversTheWholeRange() {
        assertEquals(0.5f, zoom.atLinear(0f).zoomRatio, 0.001f)
        assertEquals(8f, zoom.atLinear(1f).zoomRatio, 0.001f)
        assertEquals(0.4f, zoom.atLinear(0.4f).linearZoom, 0.001f)
    }

    @Test
    fun aCameraWithoutZoomIsFine() {
        assertEquals(0f, Zoom(1f, 1f, 1f).linearZoom)
        assertEquals(1f, Zoom(1f, 1f, 1f).atLinear(0.7f).zoomRatio)
    }
}
