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
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.VIDEO_NAME_PREFIX
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Writes one camera's recording as a run of short clips.
 *
 * Two properties matter more here than they do in an ordinary camera:
 *  - A clip is a playable file at all times. The muxer refreshes the index at the head of the file
 *    about once a second, and the file is never marked pending in MediaStore, so it survives the
 *    app being killed or the battery dying. The muxer reserves 400 kB for that index and stops
 *    refreshing it so often once it outgrows that, which takes well over [CLIP_US].
 *  - Finished clips are handed out while recording continues, so that they can be backed up.
 */
@OptIn(UnstableApi::class)
class ClipWriter(
    private val context: Context,
    private val suffix: String,
    private val expectAudio: Boolean,
    private val orientation: () -> Int,
    private val location: () -> Fix?,
    private val callback: Callback,
) {
    /** Called on the writer's own thread. */
    interface Callback {
        fun onClipOpened(uri: Uri, name: String)
        /** Another picture is in the file. */
        fun onFrameWritten()
        fun onClipFinished(uri: Uri, name: String)
        fun onStorageFull()
        fun onWriteFailed(e: Exception)
    }

    private class Sample(val video: Boolean, val data: ByteBuffer, val ptsUs: Long, val key: Boolean)

    private class Clip(
        val uri: Uri, val name: String, val pfd: ParcelFileDescriptor, val muxer: Mp4Muxer,
        val videoTrack: Int, var audioTrack: Int?, val startUs: Long, val startMs: Long,
    ) {
        var fix: Fix? = null
    }

    private val thread = HandlerThread("clip$suffix").apply { start() }
    private val handler = Handler(thread.looper)

    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private val waiting = ArrayDeque<Sample>()
    private var clip: Clip? = null
    private var lastSyncUs = 0L
    private var failed = false

    fun setVideoFormat(format: MediaFormat) = post { videoFormat = format }
    fun setAudioFormat(format: MediaFormat) = post {
        audioFormat = format
        // The microphone may only become available once a clip is under way
        clip?.let { if (it.audioTrack == null) it.audioTrack = it.muxer.addTrack(toTrackFormat(format)) }
    }

    fun writeVideo(data: ByteBuffer, ptsUs: Long, key: Boolean) = submit(Sample(true, copy(data), ptsUs, key))
    fun writeAudio(data: ByteBuffer, ptsUs: Long) = submit(Sample(false, copy(data), ptsUs, true))

    /** Finishes the current clip and waits for it to reach storage. */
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
            Log.e(TAG, "timed out finishing the $suffix clip")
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
        if (sample.video && sample.key && clip.let { it == null || sample.ptsUs - it.startUs >= CLIP_US }) {
            finishClip()
            openClip(sample.ptsUs)
        }
        val clip = clip ?: return
        val track = (if (sample.video) clip.videoTrack else clip.audioTrack) ?: return
        val ptsUs = sample.ptsUs - clip.startUs
        if (ptsUs < 0) {
            return
        }
        val flags = if (sample.key) C.BUFFER_FLAG_KEY_FRAME else 0
        clip.muxer.writeSampleData(track, sample.data, BufferInfo(ptsUs, sample.data.remaining(), flags))
        if (sample.video) callback.onFrameWritten()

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
        // The usual way, through the resolver, ties this process to Android's media storage for as long
        // as the file is open: if that crashes, Android kills the app, and with it the recording
        val storage = context.contentResolver.acquireUnstableContentProviderClient(MediaStore.AUTHORITY)
            ?: error("MediaStore isn't available")
        val (uri, pfd) = storage.use { createFile(it, name, now) }
        // Batching writes a second of samples at a time, which keeps the index small enough to stay
        // in its reserved space for the whole clip. The samples are already copies of our own.
        val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(FileOutputStream(pfd.fileDescriptor)))
            .setSampleBatchingEnabled(true)
            .build()
        muxer.addMetadataEntry(Mp4OrientationData(orientation()))
        // Unless told, the muxer gives the time it last wrote the index: the end, not the start
        val seconds = Mp4TimestampData.unixTimeToMp4TimeSeconds(now)
        muxer.addMetadataEntry(Mp4TimestampData(seconds, seconds))
        describe(
            muxer, ClipMetadata.recording(
                now, ZoneId.systemDefault(), camera = suffix.lowercase().replaceFirstChar { it.uppercase() } + " camera",
                manufacturer = Build.MANUFACTURER, model = Build.MODEL, android = Build.VERSION.RELEASE,
                app = "duress-doublepress ${BuildConfig.VERSION_NAME}"
            )
        )
        val videoTrack = muxer.addTrack(toTrackFormat(videoFormat!!))
        val audioTrack = audioFormat?.let { muxer.addTrack(toTrackFormat(it)) }
        clip = Clip(uri, name, pfd, muxer, videoTrack, audioTrack, startUs, now).also(::locate)
        callback.onClipOpened(uri, name)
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

    /** Gives the clip a position as soon as there is one, so that it's there if the app is killed. */
    private fun locate(clip: Clip) {
        val best = ClipMetadata.better(clip.fix, location() ?: return, clip.startMs)
        if (best != clip.fix) {
            clip.fix = best
            clip.muxer.addMetadataEntry(Mp4LocationData(best.latitude.toFloat(), best.longitude.toFloat()))
        }
    }

    private fun describe(muxer: Mp4Muxer, values: Map<String, String>) = values.forEach { (key, value) ->
        muxer.addMetadataEntry(
            MdtaMetadataEntry(key, value.toByteArray(), MdtaMetadataEntry.TYPE_INDICATOR_STRING)
        )
    }

    private fun toTrackFormat(format: MediaFormat) = MediaFormatUtil.createFormatFromMediaFormat(format)

    private fun finishClip() {
        val clip = clip ?: return
        this.clip = null
        try {
            locate(clip)
            // The details can't be replaced once written, so they wait until the position is final
            clip.fix?.let { describe(clip.muxer, ClipMetadata.location(it, ZoneId.systemDefault())) }
            clip.muxer.close()
        } finally {
            clip.pfd.close()
            callback.onClipFinished(clip.uri, clip.name)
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
            Log.e(TAG, "unable to finish the $suffix clip", e2)
        }
        callback.onWriteFailed(e)
    }

    companion object {
        private const val TAG = "ClipWriter"
        const val FOLDER = "Duress"
        const val CLIP_US = 2 * 60 * 1_000_000L
        private const val SYNC_US = 2_000_000L
        private const val MIN_FREE_BYTES = 300_000_000L
    }
}
