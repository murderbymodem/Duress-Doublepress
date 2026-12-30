package app.grapheneos.camera.duress

/** A video size, free of Android types so that the choice of sizes can be unit tested. */
data class VideoSize(val width: Int, val height: Int) {
    val pixels get() = width * height
    val label
        get() = when {
            width >= 3840 -> "4K"
            else -> "${height}p"
        }

    /** H.264 bit rate at 30 fps. See [VideoFormat] for the others. */
    val bitRate
        get() = when {
            pixels >= 3840 * 2160 -> 48_000_000
            pixels >= 1920 * 1440 -> 24_000_000
            pixels >= 1920 * 1080 -> 17_000_000
            pixels >= 1280 * 720 -> 10_000_000
            else -> 4_000_000
        }
}

enum class VideoFormat {
    /** Much smaller at the same quality, which both storage and backups need. */
    HEVC,

    /** Plays everywhere and encodes everywhere, for when HEVC doesn't work out. */
    H264;

    fun bitRate(size: VideoSize) = if (this == HEVC) size.bitRate / 100 * 55 else size.bitRate
}

/** What to record from each camera that opened, and whether there's also a viewfinder. */
data class CapturePlan(val rear: VideoSize?, val front: VideoSize?, val preview: Boolean)

object CapturePlans {
    /** Best first. */
    val SIZES = listOf(
        VideoSize(3840, 2160),
        // The most Android guarantees when two cameras run at once, and the whole sensor's view
        VideoSize(1920, 1440),
        VideoSize(1920, 1080),
        VideoSize(1280, 720),
        VideoSize(640, 480),
    )

    /** How far to step down after a plan the phone claimed to support has failed. */
    val LEVEL_LIMITS = intArrayOf(Int.MAX_VALUE, 1920 * 1440, 1280 * 720)

    /**
     * Every plan worth trying, best first. Total resolution decides, then the rear camera's, and a
     * viewfinder is only given up when keeping it would cost resolution.
     *
     * @param rear sizes the rear camera and an encoder support, or null if it isn't available
     */
    fun candidates(rear: List<VideoSize>?, front: List<VideoSize>?, level: Int): List<CapturePlan> {
        val limit = LEVEL_LIMITS[level.coerceIn(LEVEL_LIMITS.indices)]
        fun options(sizes: List<VideoSize>?): List<VideoSize?> =
            sizes?.filter { it.pixels <= limit } ?: listOf(null)

        return options(rear)
            .flatMap { r -> options(front).map { f -> r to f } }
            .filter { (r, f) -> r != null || f != null }
            .sortedWith(
                compareByDescending<Pair<VideoSize?, VideoSize?>> { (r, f) ->
                    (r?.pixels ?: 0) + (f?.pixels ?: 0)
                }.thenByDescending { (r, _) -> r?.pixels ?: 0 }
            )
            .flatMap { (r, f) -> listOf(CapturePlan(r, f, true), CapturePlan(r, f, false)) }
    }

    /** Whether Android requires every phone with concurrent cameras to support this. */
    fun isGuaranteed(plan: CapturePlan): Boolean =
        listOfNotNull(plan.rear, plan.front).all { it.width <= 1920 && it.height <= 1440 }
}
