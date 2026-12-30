package app.grapheneos.camera.backup

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * Google Drive, through its resumable upload API and the drive.file scope: the app can only see
 * files that it created itself.
 */
class DriveTarget(
    private val tokens: Tokens,
    private val folder: FolderStore,
    private val base: String = "https://www.googleapis.com",
    private val chunkSize: Long = 8L * 1024 * 1024, // must be a multiple of 256 KiB
) : CloudTarget {

    interface Tokens {
        /** @throws NeedsAttention if the user has to sign in again */
        fun get(): String
        fun invalidate(token: String)
    }

    interface FolderStore {
        /** By its name within the app's folder, which itself is the empty name. */
        fun getFolder(name: String): String?
        fun setFolder(name: String, id: String)
        fun forgetFolders()
    }

    private class SessionExpired : IOException()

    override fun upload(clip: ClipSource, session: UploadSession, isStopped: () -> Boolean) {
        try {
            uploadOnce(clip, session, isStopped)
        } catch (e: SessionExpired) {
            // Drive forgets unfinished uploads after a week
            session.url = null
            uploadOnce(clip, session, isStopped)
        }
    }

    private fun uploadOnce(clip: ClipSource, session: UploadSession, isStopped: () -> Boolean) {
        val resumed = session.url != null
        val url = session.url ?: begin(clip).also { session.url = it }
        var offset = if (resumed) put(url, clip, 0, 0, isStopped) else 0
        while (offset < clip.size) {
            if (isStopped()) throw Interrupted()
            offset = put(url, clip, offset, minOf(chunkSize, clip.size - offset), isStopped)
        }
    }

    /** Opens a resumable upload and returns its URL. */
    private fun begin(clip: ClipSource): String {
        repeat(2) {
            val metadata = JSONObject().put("name", clip.name).put("parents", JSONArray().put(folderId(clip.folder)))
            authorized(
                Request.Builder().url("$base/upload/drive/v3/files?uploadType=resumable")
                    .header("X-Upload-Content-Type", "video/mp4")
                    .header("X-Upload-Content-Length", clip.size.toString())
                    .post(metadata.toString().toRequestBody(JSON))
            ).use { response ->
                if (response.code == 404) {
                    // The user deleted the folder
                    folder.forgetFolders()
                } else {
                    check(response)
                    return response.header("Location") ?: throw IOException("Drive sent no upload URL")
                }
            }
        }
        throw IOException("Drive refuses the upload folder")
    }

    /**
     * Sends a chunk, or with a [length] of 0 only asks how much Drive has.
     * Returns the next offset to send, which is [ClipSource.size] once Drive has the whole file.
     */
    private fun put(url: String, clip: ClipSource, offset: Long, length: Long, isStopped: () -> Boolean): Long {
        // The upload URL is itself the credential
        val request = Request.Builder().url(url)
        if (length == 0L) {
            request.header("Content-Range", "bytes */${clip.size}").put(ByteArray(0).toRequestBody())
        } else {
            request.header("Content-Range", "bytes $offset-${offset + length - 1}/${clip.size}")
                // Drive may have kept part of a failed chunk, so ask it before sending more
                .put(ClipBody(clip, offset, length, isStopped, repeatable = false))
        }
        http.newCall(request.build()).execute().use { response ->
            return when (response.code) {
                200, 201 -> clip.size
                308 -> response.header("Range")?.substringAfterLast('-')?.toLong()?.plus(1) ?: 0
                404, 410 -> throw SessionExpired()
                else -> throw failure(response)
            }
        }
    }

    private fun folderId(name: String): String {
        folder.getFolder(name)?.let { return it }
        val parent = if (name.isEmpty()) null else folderId("")
        val title = name.ifEmpty { FOLDER }
        // Reinstalling the app loses the id, not the folder
        val search = "$base/drive/v3/files".toHttpUrl().newBuilder()
            .addQueryParameter(
                "q", "name = '$title' and mimeType = '$FOLDER_TYPE' and trashed = false" +
                    (parent?.let { " and '$it' in parents" } ?: "")
            )
            .addQueryParameter("fields", "files(id)")
            .build()
        val found = json(authorized(Request.Builder().url(search)))
            .getJSONArray("files").optJSONObject(0)?.getString("id")
        val metadata = JSONObject().put("name", title).put("mimeType", FOLDER_TYPE)
        if (parent != null) metadata.put("parents", JSONArray().put(parent))
        val id = found ?: json(
            authorized(
                Request.Builder().url("$base/drive/v3/files?fields=id").post(metadata.toString().toRequestBody(JSON))
            )
        ).getString("id")
        folder.setFolder(name, id)
        return id
    }

    private fun json(response: Response) = response.use {
        check(it)
        JSONObject(it.body!!.string())
    }

    /** Performs a request, once more with a new token if Drive doesn't accept the current one. */
    private fun authorized(request: Request.Builder): Response {
        fun attempt(token: String) =
            http.newCall(request.header("Authorization", "Bearer $token").build()).execute()

        val token = tokens.get()
        val first = attempt(token)
        if (first.code != 401) return first
        first.close()
        tokens.invalidate(token)
        return attempt(tokens.get())
    }

    private fun check(response: Response) {
        if (!response.isSuccessful) throw failure(response)
    }

    private fun failure(response: Response): IOException {
        val code = response.code
        val text = response.shortText()
        return when {
            code == 403 && "storageQuotaExceeded" in text -> NeedsAttention("Google Drive is full")
            code == 401 -> NeedsAttention("Google Drive needs you to sign in again")
            code == 403 && ("insufficient" in text.lowercase() || "accessNotConfigured" in text) ->
                NeedsAttention("Google Drive access isn't set up correctly")
            else -> IOException("Drive answered $code: ${text.take(300)}")
        }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val FOLDER = "Duress recordings"
        private val JSON = "application/json; charset=UTF-8".toMediaType()
        private const val FOLDER_TYPE = "application/vnd.google-apps.folder"
    }
}
