package app.grapheneos.camera.duress

import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.muxer.AnnexBToAvccConverter
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.VIDEO_NAME_PREFIX
import app.grapheneos.camera.backup.Piece
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Writes one camera's recording into a single file, however long it takes.
 *
 * Two properties matter more here than they do in an ordinary camera:
 *  - The file is playable at all times, because it grows by a complete fragment about once a second
 *    (see [Mp4]). It's never marked pending in MediaStore either, so it survives the app being killed
 *    or the battery dying.
 *  - Every [PIECE_US] of it is handed out while recording continues, so that it can be backed up. A
 *    piece is a place in the file, not a copy.
 */
@OptIn(UnstableApi::class)
class ClipWriter(
    private val context: Context,
    private val suffix: String,
    /** What the cloud folder is called, the same for both cameras. */
    private val session: String,
    private val expectAudio: Boolean,
    private val orientation: () -> Int,
    private val location: () -> Fix?,
    private val callback: Callback,
) {
    /** Called on the writer's own thread. */
    interface Callback {
        fun onPieceOpened(piece: Piece)
        /** More pictures are in the file. */
        fun onFrameWritten()
        fun onPieceFinished(piece: Piece)
        fun onStorageFull()
        fun onWriteFailed(e: Exception)
    }

    private class Sample(val video: Boolean, val data: ByteBuffer, val ptsUs: Long, val key: Boolean)

    private class Clip(
        val uri: Uri, val name: String, val pfd: ParcelFileDescriptor, val file: FragmentWriter,
        val tracks: List<MediaFormat>, val startUs: Long, val startMs: Long, var fix: Fix?,
    ) {
        lateinit var piece: Piece
        var pieces = 0
        var pieceStartUs = startUs
        var pieceFix: Fix? = null
        val hasAudio get() = tracks.size > 1
        fun timeMs(us: Long) = startMs + (us - startUs) / 1000
    }

    private val thread = HandlerThread("clip$suffix").apply { start() }
    private val handler = Handler(thread.looper)

    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private val waiting = ArrayDeque<Sample>()
    private var clip: Clip? = null
    private var lastSyncUs = 0L
    /** How the phone was held when the file began, which can't change halfway. */
    private var rotation = 0
    private var failed = false

    fun setVideoFormat(format: MediaFormat) = post { videoFormat = format }
    /** If sound only becomes available once a file is under way, the next key frame starts another. */
    fun setAudioFormat(format: MediaFormat) = post { audioFormat = format }

    fun writeVideo(data: ByteBuffer, ptsUs: Long, key: Boolean) = submit(Sample(true, copy(data), ptsUs, key))
    fun writeAudio(data: ByteBuffer, ptsUs: Long) = submit(Sample(false, copy(data), ptsUs, true))

    /** Finishes the file and waits for it to reach storage. */
    fun close() {
        val done = CountDownLatch(1)
        handler.post {
            try {
                if (!failed) {
                    waiting.forEach(::write)
                    waiting.clear()
                }
                finishClip()
            } catch (e: Exception) {
                fail(e)
            } finally {
                done.countDown()
            }
        }
        thread.quitSafely()
        if (!done.await(10, TimeUnit.SECONDS)) {
            Log.e(TAG, "timed out finishing the $suffix file")
        }
    }

    private fun copy(data: ByteBuffer): ByteBuffer =
        ByteBuffer.allocateDirect(data.remaining()).apply {
            put(data)
            flip()
        }

    private fun post(block: () -> Unit) {
        handler.post {
            if (!failed) {
                try {
                    block()
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }
    }

    private fun submit(sample: Sample) = post {
        if (clip == null) {
            // Tracks are declared when a clip opens, so hold samples until the formats are known.
            // Sound that never comes must not hold up the picture.
            waiting.addLast(sample)
            val firstVideo = waiting.firstOrNull { it.video }
            val ready = videoFormat != null && firstVideo != null &&
                (!expectAudio || audioFormat != null || sample.ptsUs - firstVideo.ptsUs > 1_000_000)
            if (!ready) {
                return@post
            }
            while (true) {
                write(waiting.removeFirstOrNull() ?: break)
            }
        } else {
            write(sample)
        }
    }

    private fun write(sample: Sample) {
        val current = clip
        if (sample.video && sample.key && (current == null || !current.hasAudio && audioFormat != null)) {
            finishClip()
            openClip(sample.ptsUs)
        }
        val clip = clip ?: return
        val ptsUs = sample.ptsUs - clip.startUs
        if (ptsUs < 0 || !sample.video && !clip.hasAudio) {
            return
        }
        val data = if (sample.video) AnnexBToAvccConverter.DEFAULT.process(sample.data) else sample.data
        val atKey = clip.file.write(if (sample.video) 0 else 1, data, ptsUs, sample.key)
        if (atKey && sample.ptsUs - clip.pieceStartUs >= PIECE_US) {
            finishPiece(clip)
            openPiece(clip, sample.ptsUs)
        }

        if (sample.ptsUs - lastSyncUs >= SYNC_US) {
            lastSyncUs = sample.ptsUs
            locate(clip)
            // Survive the phone losing power, not only the app being killed
            Os.fdatasync(clip.pfd.fileDescriptor)
            val stat = Os.fstatvfs(clip.pfd.fileDescriptor)
            if (stat.f_bavail * stat.f_frsize < MIN_FREE_BYTES) {
                callback.onStorageFull()
            }
        }
    }

    private fun openClip(startUs: Long) {
        val now = System.currentTimeMillis()
        val name = VIDEO_NAME_PREFIX +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now)) + "_$suffix.mp4"
        val tracks = listOfNotNull(videoFormat!!, audioFormat)
        val fix = location()
        rotation = orientation()
        val header = header(tracks, now, fix)
        // The usual way, through the resolver, ties this process to Android's media storage for as long
        // as the file is open: if that crashes, Android kills the app, and with it the recording
        val storage = context.contentResolver.acquireUnstableContentProviderClient(MediaStore.AUTHORITY)
            ?: error("MediaStore isn't available")
        val (uri, pfd) = storage.use { createFile(it, name, now) }
        val file = FragmentWriter(
            FileInputStream(pfd.fileDescriptor).channel, FileOutputStream(pfd.fileDescriptor).channel,
            header, callback::onFrameWritten
        )
        val clip = Clip(uri, name, pfd, file, tracks, startUs, now, fix)
        openPiece(clip, startUs)
        this.clip = clip
    }

    private fun openPiece(clip: Clip, startUs: Long) {
        clip.pieceStartUs = startUs
        clip.pieceFix = location()
        val number = clip.pieces++ + 1
        clip.piece = Piece(
            clip.uri, clip.name, session, number, clip.file.position,
            header = header(clip.tracks, clip.timeMs(startUs), clip.pieceFix)
        )
        callback.onPieceOpened(clip.piece)
    }

    private fun finishPiece(clip: Clip) {
        // What's handed out has to still be there if the phone goes off
        runCatching { Os.fdatasync(clip.pfd.fileDescriptor) }
        location()?.let { clip.pieceFix = ClipMetadata.better(clip.pieceFix, it, clip.timeMs(clip.pieceStartUs)) }
        callback.onPieceFinished(
            clip.piece.copy(
                end = clip.file.position,
                header = header(clip.tracks, clip.timeMs(clip.pieceStartUs), clip.pieceFix)
            )
        )
    }

    /** The head of an MP4 with these tracks, and everything there is to say about how it was made. */
    private fun header(tracks: List<MediaFormat>, startMs: Long, fix: Fix?): ByteArray {
        val bytes = ByteArrayOutputStream()
        // Writes the header before the first sample, and is then abandoned
        val muxer = FragmentedMp4Muxer.Builder(Channels.newChannel(bytes)).build()
        muxer.addMetadataEntry(Mp4OrientationData(rotation))
        val seconds = Mp4TimestampData.unixTimeToMp4TimeSeconds(startMs)
        muxer.addMetadataEntry(Mp4TimestampData(seconds, seconds))
        val zone = ZoneId.systemDefault()
        val details = ClipMetadata.recording(
            startMs, zone, camera = suffix.lowercase().replaceFirstChar { it.uppercase() } + " camera",
            manufacturer = Build.MANUFACTURER, model = Build.MODEL, android = Build.VERSION.RELEASE,
            app = "duress-doublepress ${BuildConfig.VERSION_NAME}"
        ) + (fix?.let { ClipMetadata.location(it, zone) } ?: emptyMap())
        details.forEach { (key, value) ->
            muxer.addMetadataEntry(
                MdtaMetadataEntry(key, value.toByteArray(), MdtaMetadataEntry.TYPE_INDICATOR_STRING)
            )
        }
        fix?.let { muxer.addMetadataEntry(Mp4LocationData(it.latitude.toFloat(), it.longitude.toFloat())) }
        val ids = tracks.map { muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(it)) }
        muxer.writeSampleData(ids[0], ByteBuffer.allocateDirect(8), BufferInfo(0, 8, C.BUFFER_FLAG_KEY_FRAME))
        return Mp4.moovIn(bytes.toByteArray())
    }

    private fun createFile(storage: ContentProviderClient, name: String, now: Long): Pair<Uri, ParcelFileDescriptor> {
        val uri = storage.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
                put(MediaStore.MediaColumns.DATE_TAKEN, now)
            }
        ) ?: error("MediaStore refused $name")
        return uri to (storage.openFile(uri, "rw") ?: error("unable to open $uri"))
    }

    /** Gives the file a position as soon as there is one, so that it's there if the app is killed. */
    private fun locate(clip: Clip) {
        val best = ClipMetadata.better(clip.fix, location() ?: return, clip.startMs)
        if (best != clip.fix) {
            clip.fix = best
            clip.file.replaceHeader(header(clip.tracks, clip.startMs, best))
        }
    }

    private fun finishClip() {
        val clip = clip ?: return
        this.clip = null
        try {
            locate(clip)
            clip.file.finish()
        } finally {
            finishPiece(clip)
            clip.pfd.close()
        }
    }

    private fun fail(e: Exception) {
        Log.e(TAG, "$suffix writer failed", e)
        if (failed) return
        failed = true
        waiting.clear()
        try {
            // What has been written so far is still worth keeping
            finishClip()
        } catch (e2: Exception) {
            Log.e(TAG, "unable to finish the $suffix file", e2)
        }
        callback.onWriteFailed(e)
    }

    companion object {
        private const val TAG = "ClipWriter"
        const val FOLDER = "Duress"
        const val PIECE_US = 30 * 1_000_000L
        private const val SYNC_US = 2_000_000L
        private const val MIN_FREE_BYTES = 300_000_000L
    }
}
