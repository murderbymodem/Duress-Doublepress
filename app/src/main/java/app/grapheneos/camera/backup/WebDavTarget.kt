package app.grapheneos.camera.backup

import java.io.IOException
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

/** Any WebDAV server, such as Nextcloud or ownCloud. */
class WebDavTarget(url: String, user: String, password: String) : CloudTarget {
    private val folder = url.trimEnd('/') + "/" + FOLDER
    private val authorization = Credentials.basic(user, password, Charsets.UTF_8)

    private fun request(url: String) = Request.Builder().url(url).header("Authorization", authorization)

    /** Creates the folder, which also proves that the address and password work. */
    @Throws(IOException::class)
    fun prepare() = create(folder)

    private fun create(url: String) {
        http.newCall(request(url).method("MKCOL", null).build()).execute().use {
            // 405 means it already exists
            if (it.code != 201 && it.code != 405) throw failure(it)
        }
    }

    override fun upload(clip: ClipSource, session: UploadSession, isStopped: () -> Boolean) {
        prepare()
        val folder = if (clip.folder.isEmpty()) folder else "$folder/${clip.folder}".also(::create)
        // WebDAV can't resume, but servers discard an incomplete PUT, so what's there is complete
        http.newCall(
            request("$folder/${clip.name}").put(ClipBody(clip, 0, clip.size, isStopped, repeatable = true)).build()
        ).execute().use {
            if (!it.isSuccessful) throw failure(it)
        }
    }

    private fun failure(response: Response): IOException = when (val code = response.code) {
        401, 403 -> NeedsAttention("The WebDAV server refused the user name or password")
        507 -> NeedsAttention("The WebDAV server is full")
        in 300..399 -> NeedsAttention("The WebDAV address redirects elsewhere. Check it")
        else -> IOException("WebDAV server answered $code: ${response.shortText().take(300)}")
    }

    companion object {
        const val FOLDER = "DuressRecordings"

        /** The password goes with every request, so nothing but HTTPS will do. */
        fun isAcceptable(url: String): Boolean = url.toHttpUrlOrNull()?.isHttps == true
    }
}
