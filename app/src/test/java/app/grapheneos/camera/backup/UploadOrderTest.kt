package app.grapheneos.camera.backup

import org.junit.Assert.assertEquals
import org.junit.Test

class UploadOrderTest {
    @Test
    fun latestRecordingFirstAndTheRearCameraBeforeTheFront() {
        val expected = listOf(
            "2026-12-30_10-00-00 VID_20261230_100001_REAR_0001.mp4",
            "2026-12-30_10-00-00 VID_20261230_100001_REAR_0002.mp4",
            "2026-12-30_10-00-00 VID_20261230_100000_FRONT_0001.mp4",
            "2026-12-29_10-00-00 VID_20261229_100000_REAR_0001.mp4",
            "VID_20261231_100000_REAR.mp4",
        )
        assertEquals(expected, expected.shuffled().sortedWith(BackupQueue.UPLOAD_ORDER))
    }
}
