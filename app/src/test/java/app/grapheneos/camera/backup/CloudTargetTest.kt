package app.grapheneos.camera.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CloudTargetTest {
    private val server = MockWebServer()
    private val bytes = Random(1).nextBytes(1_000_000)
    private val clip = object : ClipSource {
        override val name = "VID_20261229_220300_REAR.mp4"
        override val size = bytes.size.toLong()
        override fun open(offset: Long) =
            ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }
    private val session = object : UploadSession {
        override var url: String? = null
    }
    private val folder = object : DriveTarget.FolderStore {
        val ids = HashMap<String, String>()
        override fun getFolder(name: String) = ids[name]
        override fun setFolder(name: String, id: String) {
            ids[name] = id
        }
        override fun forgetFolders() = ids.clear()
    }
    private var token = "good"
    private val tokens = object : DriveTarget.Tokens {
        override fun get() = token
        override fun invalidate(token: String) {
            this@CloudTargetTest.token = "good"
        }
    }

    /** Behaves as Drive's documentation says the resumable upload API does. */
    private inner class FakeDrive : Dispatcher() {
        val stored = ByteArrayOutputStream()
        var sessions = 0
        var foldersCreated = 0
        val folderBodies = ArrayList<String>()
        var expireSession = false
        var quotaExceeded = false
        var knownFolder = "folder1"

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path!!
            if (!path.startsWith("/session/") && request.getHeader("Authorization") != "Bearer good") {
                return MockResponse().setResponseCode(401)
            }
            return when {
                path.startsWith("/drive/v3/files?q=") -> MockResponse().setBody("""{"files":[]}""")
                path.startsWith("/drive/v3/files") -> {
                    foldersCreated++
                    val body = request.body.readUtf8()
                    folderBodies.add(body)
                    MockResponse().setBody("""{"id":"${if ("parents" in body) "session1" else "folder1"}"}""")
                }
                path.startsWith("/upload/") -> when {
                    quotaExceeded -> MockResponse().setResponseCode(403)
                        .setBody("""{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")
                    knownFolder !in request.body.readUtf8() -> MockResponse().setResponseCode(404)
                    else -> {
                        sessions++
                        stored.reset()
                        MockResponse().setHeader("Location", server.url("/session/$sessions").toString())
                    }
                }
                expireSession -> {
                    expireSession = false
                    MockResponse().setResponseCode(404)
                }
                else -> {
                    val range = request.getHeader("Content-Range")!!
                    val (first, last) = Regex("bytes (\\d+)-(\\d+)/").find(range)?.destructured
                        ?.let { (a, b) -> a.toLong() to b.toLong() } ?: (0L to -1L)
                    // A chunk that was broken off may only get here once the client has moved on
                    if (last >= 0 && request.bodySize == last - first + 1) {
                        assertEquals(stored.size().toString(), range.removePrefix("bytes ").substringBefore('-'))
                        stored.write(request.body.readByteArray())
                    }
                    when (stored.size()) {
                        bytes.size -> MockResponse().setBody("""{"id":"file"}""")
                        0 -> MockResponse().setResponseCode(308)
                        else -> MockResponse().setResponseCode(308)
                            .setHeader("Range", "bytes=0-${stored.size() - 1}")
                    }
                }
            }
        }
    }

    private val drive = FakeDrive()
    private fun driveTarget() =
        DriveTarget(tokens, folder, server.url("/").toString().trimEnd('/'), chunkSize = 256 * 1024)

    @Before
    fun setUp() {
        server.dispatcher = drive
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun driveReceivesTheWholeClip() {
        driveTarget().upload(clip, session) { false }
        assertArrayEquals(bytes, drive.stored.toByteArray())
        assertEquals("folder1", folder.ids[""])
    }

    @Test
    fun driveUploadResumesWhereItStopped() {
        var checks = 0
        assertThrows(Interrupted::class.java) {
            driveTarget().upload(clip, session) { drive.stored.size() > 0 && checks++ > 2 }
        }
        val before = drive.stored.size()
        assertTrue(before in 1 until bytes.size)

        driveTarget().upload(clip, session) { false }
        assertArrayEquals(bytes, drive.stored.toByteArray())
        assertEquals("the same upload must be continued", 1, drive.sessions)
    }

    @Test
    fun driveIsNotSentAClipItAlreadyHas() {
        driveTarget().upload(clip, session) { false }
        // The app was killed before it could note that the upload had finished
        driveTarget().upload(clip, session) { false }
        assertEquals(1, drive.sessions)
        assertArrayEquals(bytes, drive.stored.toByteArray())
    }

    @Test
    fun driveStartsOverWhenTheSessionExpired() {
        session.url = server.url("/session/old").toString()
        drive.expireSession = true
        driveTarget().upload(clip, session) { false }
        assertArrayEquals(bytes, drive.stored.toByteArray())
    }

    @Test
    fun driveRefreshesAnExpiredToken() {
        token = "stale"
        driveTarget().upload(clip, session) { false }
        assertArrayEquals(bytes, drive.stored.toByteArray())
    }

    @Test
    fun driveFolderIsRecreatedIfDeleted() {
        folder.ids[""] = "deleted"
        driveTarget().upload(clip, session) { false }
        assertEquals(1, drive.foldersCreated)
        assertEquals("folder1", folder.ids[""])
    }

    @Test
    fun driveKeepsEachRecordingInItsOwnFolder() {
        drive.knownFolder = "session1"
        val piece = object : ClipSource by clip {
            override val folder = "2026-12-30_10-00-00"
        }
        driveTarget().upload(piece, session) { false }
        session.url = null
        driveTarget().upload(piece, session) { false }
        assertArrayEquals(bytes, drive.stored.toByteArray())
        assertEquals("both only once", 2, drive.foldersCreated)
        assertTrue(drive.folderBodies[1], "2026-12-30_10-00-00" in drive.folderBodies[1] && "folder1" in drive.folderBodies[1])

        // Deleted along with everything in it
        folder.ids["2026-12-30_10-00-00"] = "deleted"
        session.url = null
        driveTarget().upload(piece, session) { false }
        assertEquals("session1", folder.ids["2026-12-30_10-00-00"])
    }

    @Test
    fun webDavKeepsEachRecordingInItsOwnFolder() {
        val requests = ArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add("${request.method} ${request.path}")
                return MockResponse().setResponseCode(201)
            }
        }
        val piece = object : ClipSource by clip {
            override val folder = "now"
        }
        WebDavTarget(server.url("/dav").toString(), "u", "p").upload(piece, session) { false }
        val base = "/dav/DuressRecordings"
        assertEquals(listOf("MKCOL $base", "MKCOL $base/now", "PUT $base/now/${clip.name}"), requests)
    }

    @Test
    fun fullDriveIsReportedToTheUser() {
        drive.quotaExceeded = true
        val e = assertThrows(NeedsAttention::class.java) { driveTarget().upload(clip, session) { false } }
        assertEquals("Google Drive is full", e.message)
        assertNull(session.url)
    }

    @Test
    fun webDavCreatesTheFolderAndUploads() {
        val requests = ArrayList<Pair<String, String>>()
        var received = ByteArray(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request.method!! to request.path!!)
                if (request.getHeader("Authorization") != "Basic dTpw") return MockResponse().setResponseCode(401)
                if (request.method == "MKCOL") return MockResponse().setResponseCode(405)
                received = request.body.readByteArray()
                return MockResponse().setResponseCode(201)
            }
        }
        val url = server.url("/dav/").toString()
        WebDavTarget(url, "u", "p").upload(clip, session) { false }
        assertEquals(
            listOf("MKCOL" to "/dav/DuressRecordings", "PUT" to "/dav/DuressRecordings/${clip.name}"), requests
        )
        assertArrayEquals(bytes, received)
        assertThrows(NeedsAttention::class.java) { WebDavTarget(url, "u", "wrong").prepare() }
    }

    @Test
    fun webDavSurvivesAServerThatDropsIdleConnections() {
        var received = ByteArray(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "MKCOL") {
                    // Closes the connection without saying so
                    return MockResponse().setResponseCode(405).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }
                received = request.body.readByteArray()
                return MockResponse().setResponseCode(201)
            }
        }
        WebDavTarget(server.url("/dav").toString(), "u", "p").upload(clip, session) { false }
        assertArrayEquals(bytes, received)
    }

    @Test
    fun webDavPasswordsOnlyTravelOverHttps() {
        assertTrue(WebDavTarget.isAcceptable("https://cloud.example.com/remote.php/dav/files/me"))
        assertFalse(WebDavTarget.isAcceptable("http://cloud.example.com/dav"))
        assertFalse(WebDavTarget.isAcceptable("https://"))
    }
}
