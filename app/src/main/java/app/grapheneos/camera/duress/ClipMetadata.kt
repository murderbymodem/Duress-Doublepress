package app.grapheneos.camera.duress

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Where the phone was at [timeMs], in milliseconds since 1970. */
data class Fix(
    val timeMs: Long,
    val latitude: Double,
    val longitude: Double,
    /** Radius in metres that it's likely to be right within. */
    val accuracy: Float?,
    val altitude: Double? = null,
    /** Metres per second. */
    val speed: Float? = null,
    /** Degrees clockwise from north. */
    val bearing: Float? = null,
)

/** What to write in a clip about how it was made. Free of Android types, for unit tests. */
object ClipMetadata {
    private const val STALE_MS = 30_000L
    private const val ROUGH_METRES = 50f
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)

    /**
     * The better place to give for a clip that began at [startMs]. That's where it began, so a later
     * fix only replaces one that's out of date or rough.
     */
    fun better(current: Fix?, candidate: Fix, startMs: Long): Fix {
        if (current == null) return candidate
        if (current.timeMs < startMs - STALE_MS) {
            return if (candidate.timeMs > current.timeMs) candidate else current
        }
        val now = current.accuracy ?: Float.MAX_VALUE
        val then = candidate.accuracy ?: Float.MAX_VALUE
        return if (now > ROUGH_METRES && then < now / 2) candidate else current
    }

    /** Local time with its offset from UTC. The MP4 header itself only has room for UTC. */
    fun date(ms: Long, zone: ZoneId): String = DATE.format(Instant.ofEpochMilli(ms).atZone(zone))

    /** ISO 6709, the way QuickTime writes it. */
    fun position(fix: Fix): String =
        String.format(Locale.US, "%+010.6f%+011.6f", fix.latitude, fix.longitude) +
            (fix.altitude?.let { String.format(Locale.US, "%+08.3f", it) } ?: "") + "/"

    /** By key, in the names that ExifTool, ffprobe and most photo software know. */
    fun recording(
        startMs: Long, zone: ZoneId, camera: String,
        manufacturer: String, model: String, android: String, app: String,
    ) = mapOf(
        "com.apple.quicktime.creationdate" to date(startMs, zone),
        "com.apple.quicktime.make" to manufacturer,
        "com.apple.quicktime.model" to model,
        "com.apple.quicktime.software" to app,
        "com.apple.quicktime.description" to camera,
        "com.android.manufacturer" to manufacturer,
        "com.android.model" to model,
        "com.android.version" to android,
    )

    fun location(fix: Fix, zone: ZoneId): Map<String, String> = listOfNotNull(
        "com.apple.quicktime.location.ISO6709" to position(fix),
        "com.apple.quicktime.location.date" to date(fix.timeMs, zone),
        fix.accuracy?.let { "com.apple.quicktime.location.accuracy.horizontal" to number(it) },
        fix.speed?.let { "app.duressdoublepress.location.speed" to "${number(it)} m/s" },
        fix.bearing?.let { "app.duressdoublepress.location.bearing" to "${number(it)} degrees" },
    ).toMap()

    private fun number(value: Float) = String.format(Locale.US, "%.1f", value)
}
