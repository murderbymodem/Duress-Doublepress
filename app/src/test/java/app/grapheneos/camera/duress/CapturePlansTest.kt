package app.grapheneos.camera.duress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePlansTest {
    private val all = CapturePlans.SIZES
    private val uhd = VideoSize(3840, 2160)
    private val qhd = VideoSize(1920, 1440)

    @Test
    fun startsWithFullResolutionFromBothCameras() {
        val plans = CapturePlans.candidates(all, all, 0)
        assertEquals(CapturePlan(uhd, uhd, true), plans[0])
        // The viewfinder goes before any resolution does
        assertEquals(CapturePlan(uhd, uhd, false), plans[1])
        // Then the rear camera keeps 4K in preference to the front one
        assertEquals(CapturePlan(uhd, qhd, true), plans[2])
    }

    @Test
    fun neverDropsACameraThatIsAvailable() {
        for (level in CapturePlans.LEVEL_LIMITS.indices) {
            val plans = CapturePlans.candidates(all, all, level)
            assertTrue(plans.isNotEmpty())
            assertTrue(plans.all { it.rear != null && it.front != null })
        }
    }

    @Test
    fun steppingDownLandsOnWhatAndroidGuarantees() {
        val plans = CapturePlans.candidates(all, all, 1)
        assertEquals(CapturePlan(qhd, qhd, true), plans[0])
        assertTrue(plans.all(CapturePlans::isGuaranteed))
    }

    @Test
    fun oneCameraAloneStillGetsFullResolution() {
        assertEquals(CapturePlan(uhd, null, true), CapturePlans.candidates(all, null, 0)[0])
        assertEquals(CapturePlan(null, uhd, true), CapturePlans.candidates(null, all, 0)[0])
        assertTrue(CapturePlans.candidates(null, null, 0).isEmpty())
    }

    @Test
    fun hevcTakesLittleMoreThanHalfTheSpace() {
        assertEquals(26_400_000, VideoFormat.HEVC.bitRate(uhd))
        assertEquals(48_000_000, VideoFormat.H264.bitRate(uhd))
    }
}
