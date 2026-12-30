package app.grapheneos.camera.duress

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipMetadataTest {
    private val start = 1_798_600_000_000L
    private fun fix(time: Long, accuracy: Float?) = Fix(time, 37.5, -122.25, accuracy)

    @Test
    fun keepsWhereTheClipBegan() {
        val first = fix(start - 1000, 8f)
        assertEquals(first, ClipMetadata.better(first, fix(start + 60_000, 3f), start))
    }

    @Test
    fun replacesARoughOrOldPosition() {
        val good = fix(start + 4000, 6f)
        assertEquals(good, ClipMetadata.better(null, good, start))
        assertEquals(good, ClipMetadata.better(fix(start, 900f), good, start))
        assertEquals(good, ClipMetadata.better(fix(start, null), good, start))
        assertEquals(good, ClipMetadata.better(fix(start - 200_000, 5f), good, start))
    }

    @Test
    fun writesPositionsInIso6709() {
        assertEquals("+37.500000-122.250000/", ClipMetadata.position(fix(start, 5f)))
        assertEquals(
            "-07.050000+005.000000+012.500/",
            ClipMetadata.position(Fix(start, -7.05, 5.0, 5f, altitude = 12.5))
        )
    }

    @Test
    fun datesCarryTheirOffset() {
        assertEquals("2026-12-29T19:06:40-0800", ClipMetadata.date(start, ZoneId.of("America/Los_Angeles")))
    }
}
