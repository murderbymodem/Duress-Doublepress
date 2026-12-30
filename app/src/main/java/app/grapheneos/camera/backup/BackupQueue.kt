package app.grapheneos.camera.backup

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Base64
import android.util.Log
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.grapheneos.camera.duress.Mp4
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

/** A stretch of a recording, made up of whole fragments. */
data class Piece(
    val uri: Uri,
    /** Of the file on the phone. */
    val name: String,
    /** What the recording's folder is called in the cloud. */
    val session: String,
    val number: Int,
    val start: Long,
    val end: Long = -1,
    /** For [Mp4.pieceHeader]. */
    val header: ByteArray,
)

/**
 * The pieces that still have to be backed up, one small file each.
 *
 * A piece is noted when it opens rather than when it's finished, even without backup: if the app or
 * the phone dies, that tells which recording to finish, and what of it wasn't backed up yet.
 */
object BackupQueue {
    private const val TAG = "BackupQueue"
    private const val WORK = "backup"
    private const val WORK_AFTER_CRASH = "backup-after-crash"
    private const val OPEN = ".open"
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor()

    class Entry(private val file: File, private val json: JSONObject) : UploadSession {
        /** Starts with the folder that it goes in. Older versions of the app had none. */
        val name: String get() = file.name.substringAfter(' ')
        val folder: String get() = file.name.substringBefore(' ', "")
        val uri: Uri get() = json.getString("uri").toUri()
        val start get() = json.optLong("start")
        /** -1 for the whole file, as older versions of the app queued them. */
        val end get() = json.optLong("end", -1)
        val header: ByteArray get() = Base64.decode(json.getString("header"), Base64.NO_WRAP)

        override var url: String?
            get() = json.optString("session").ifEmpty { null }
            set(value) {
                json.put("session", value)
                save()
            }

        fun remove() = synchronized(lock) { file.delete() }

        fun save() = synchronized(lock) {
            val temporary = File(file.parentFile, ".${file.name}")
            temporary.writeText(json.toString())
            temporary.renameTo(file)
        }

        /** Queues it, up to [end] in the file. */
        fun finish(end: Long, header: ByteArray?) {
            json.put("end", end)
            if (header != null) json.put("header", Base64.encodeToString(header, Base64.NO_WRAP))
            if (end > start) Entry(File(file.parentFile, file.name.removeSuffix(OPEN)), json).save()
            remove()
        }
    }

    private fun directory(context: Context) = File(context.filesDir, "backup").apply { mkdirs() }

    private fun files(context: Context) = directory(context).listFiles().orEmpty().filter { !it.name.startsWith(".") }

    private fun read(file: File): Entry? = try {
        Entry(file, JSONObject(file.readText()))
    } catch (e: Exception) {
        Log.e(TAG, "bad entry ${file.name}", e)
        null
    }

    /** How many there are to upload, including those still being recorded. */
    fun size(context: Context) = files(context).size

    /** The most useful one to upload now. */
    fun next(context: Context): Entry? = synchronized(lock) {
        val order = Comparator<File> { a, b -> UPLOAD_ORDER.compare(a.name, b.name) }
        files(context).filter { !it.name.endsWith(OPEN) }.sortedWith(order).firstNotNullOfOrNull(::read)
    }

    /**
     * The latest recording before older ones, as that's the emergency. Then the rear camera, so that on
     * a slow connection at least one view keeps up. Then in the order they were recorded.
     */
    internal val UPLOAD_ORDER: Comparator<String> =
        compareByDescending<String> { it.substringBefore(' ', "") }.thenBy { "_REAR" !in it }.thenBy { it }

    private fun entryName(piece: Piece) =
        "${piece.session} ${piece.name.removeSuffix(".mp4")}_${"%04d".format(Locale.US, piece.number)}.mp4"

    /** Call when the process starts: whatever was being recorded before no longer is. */
    fun recover(context: Context) {
        val cutOff = files(context).filter { it.name.endsWith(OPEN) }
        if (cutOff.isEmpty()) return
        // Not at the expense of a recording that may be starting right now
        thread(name = "recover", priority = Thread.MIN_PRIORITY) {
            for (file in cutOff) {
                val entry = read(file)
                if (entry == null) {
                    file.delete()
                    continue
                }
                try {
                    val end = openFile(context, entry.uri, "rw").use {
                        Mp4.finish(FileInputStream(it.fileDescriptor).channel, FileOutputStream(it.fileDescriptor).channel)
                    }
                    Log.i(TAG, "finished ${entry.name}, which was cut off")
                    if (isOn(context)) entry.finish(end, null) else entry.remove()
                } catch (e: FileNotFoundException) {
                    entry.remove()
                } catch (e: Exception) {
                    // It's playable without, and there's another chance next time
                    Log.e(TAG, "unable to finish ${entry.name}", e)
                }
            }
            if (isOn(context)) start(context)
        }
    }

    /** Without tying this process to Android's media storage: if that crashes, so would a recording. */
    fun openFile(context: Context, uri: Uri, mode: String): ParcelFileDescriptor {
        val storage = context.contentResolver.acquireUnstableContentProviderClient(uri)
            ?: throw IOException("MediaStore isn't available")
        return try {
            storage.use { it.openFile(uri, mode) } ?: throw FileNotFoundException("$uri")
        } catch (e: RemoteException) {
            throw IOException(e)
        }
    }

    private fun isOn(context: Context) = BackupSettings(context).provider != Provider.NONE

    fun onPieceOpened(context: Context, piece: Piece) {
        val json = JSONObject().put("uri", piece.uri.toString()).put("start", piece.start)
            .put("header", Base64.encodeToString(piece.header, Base64.NO_WRAP))
        Entry(File(directory(context), entryName(piece) + OPEN), json).save()
        if (!isOn(context)) return
        // Brings the app back if it gets killed halfway
        worker.execute {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_AFTER_CRASH, ExistingWorkPolicy.REPLACE,
                request(context).setInitialDelay(5, TimeUnit.MINUTES).build()
            )
        }
    }

    fun onPieceFinished(context: Context, piece: Piece) {
        val entry = read(File(directory(context), entryName(piece) + OPEN)) ?: return
        if (isOn(context)) {
            entry.finish(piece.end, piece.header)
            start(context)
        } else {
            entry.remove()
        }
    }

    /** Starts uploading now, even if an earlier failure had it waiting. */
    fun start(context: Context) {
        worker.execute {
            val manager = WorkManager.getInstance(context)
            val running = manager.getWorkInfosForUniqueWork(WORK).get().any { it.state == WorkInfo.State.RUNNING }
            manager.enqueueUniqueWork(
                WORK,
                if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                request(context).build()
            )
        }
    }

    /** Forgets half finished uploads, which mean nothing to a different service. */
    fun forgetSessions(context: Context) {
        synchronized(lock) {
            files(context).filter { !it.name.endsWith(OPEN) }.mapNotNull(::read)
                .filter { it.url != null }.forEach { it.url = null }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) { files(context).filter { !it.name.endsWith(OPEN) }.forEach { it.delete() } }
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
        WorkManager.getInstance(context).cancelUniqueWork(WORK_AFTER_CRASH)
    }

    private fun request(context: Context) = OneTimeWorkRequest.Builder(BackupWorker::class.java)
        .setConstraints(
            Constraints.Builder().setRequiredNetworkType(
                if (BackupSettings(context).wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            ).build()
        )
        .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
}
