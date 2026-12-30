package app.grapheneos.camera.backup

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** A finished clip, readable from any offset so that uploads can resume. */
interface ClipSource {
    val name: String
    /** Within the app's own folder, or empty to put it there directly. */
    val folder: String get() = ""
    val size: Long
    fun open(offset: Long): InputStream
}

/** Remembers how far one clip's upload got, across restarts of the app. */
interface UploadSession {
    var url: String?
}

/** The user has to do something before backups can continue. */
class NeedsAttention(message: String) : IOException(message)

/** The system wants the upload to pause. */
class Interrupted : IOException("interrupted")

/** A place to back up to. Add a service by implementing this and listing it in [BackupSettings]. */
interface CloudTarget {
    /** Returns once the service has confirmed that it holds all of [clip]. */
    @Throws(IOException::class)
    fun upload(clip: ClipSource, session: UploadSession, isStopped: () -> Boolean)
}

internal val http: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        // Drive answers 308 to mean "send more", which isn't a redirect
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}

/** [length] bytes of [clip] from [offset], as a request body that gives up when told to. */
internal class ClipBody(
    private val clip: ClipSource, private val offset: Long, private val length: Long,
    private val isStopped: () -> Boolean,
    /** Whether it's safe to send again when the server had closed the connection we reused. */
    private val repeatable: Boolean,
) : RequestBody() {
    override fun contentType() = "video/mp4".toMediaType()
    override fun contentLength() = length
    override fun isOneShot() = !repeatable

    override fun writeTo(sink: BufferedSink) {
        clip.open(offset).use { input ->
            val buffer = ByteArray(64 * 1024)
            var left = length
            while (left > 0) {
                if (isStopped()) throw Interrupted()
                val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) throw IOException("${clip.name} is shorter than expected")
                sink.write(buffer, 0, read)
                left -= read
            }
        }
    }
}

internal fun Response.shortText(): String = runCatching { peekBody(2000).string() }.getOrDefault("")
