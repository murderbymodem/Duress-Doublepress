package app.grapheneos.camera.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * The clips that still have to be backed up, one small file each.
 *
 * A clip is noted when it opens rather than when it's finished, so that one cut short by the app or
 * the phone dying is still backed up, once something starts the app again.
 */
object BackupQueue {
    private const val TAG = "BackupQueue"
    private const val WORK = "backup"
    private const val WORK_AFTER_CRASH = "backup-after-crash"
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor()

    class Entry(private val file: File, private val json: JSONObject) : UploadSession {
        val name: String get() = file.name
        val uri: Uri get() = json.getString("uri").toUri()
        val ready get() = json.optBoolean("ready")

        override var url: String?
            get() = json.optString("session").ifEmpty { null }
            set(value) {
                json.put("session", value)
                save()
            }

        fun markReady() {
            json.put("ready", true)
            save()
        }

        fun remove() = synchronized(lock) { file.delete() }

        fun save() = synchronized(lock) {
            val temporary = File(file.parentFile, ".${file.name}")
            temporary.writeText(json.toString())
            temporary.renameTo(file)
        }
    }

    private fun directory(context: Context) = File(context.filesDir, "backup").apply { mkdirs() }

    fun entries(context: Context): List<Entry> = synchronized(lock) {
        directory(context).listFiles().orEmpty()
            .filter { !it.name.startsWith(".") }
            .sortedBy { it.name }
            .mapNotNull { file ->
                runCatching { Entry(file, JSONObject(file.readText())) }
                    .onFailure { Log.e(TAG, "bad entry ${file.name}", it) }.getOrNull()
            }
    }

    /** Call when the process starts: whatever was being recorded before no longer is. */
    fun recover(context: Context) {
        entries(context).filter { !it.ready }.forEach { it.markReady() }
    }

    fun onClipOpened(context: Context, uri: Uri, name: String) {
        if (BackupSettings(context).provider == Provider.NONE) return
        Entry(File(directory(context), name), JSONObject().put("uri", uri.toString())).save()
        // Brings the app back if it gets killed mid-clip
        worker.execute {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_AFTER_CRASH, ExistingWorkPolicy.REPLACE,
                request(context).setInitialDelay(5, TimeUnit.MINUTES).build()
            )
        }
    }

    fun onClipFinished(context: Context, name: String) {
        entries(context).find { it.name == name }?.let {
            it.markReady()
            start(context)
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
        entries(context).filter { it.ready && it.url != null }.forEach { it.url = null }
    }

    fun clear(context: Context) {
        entries(context).forEach { it.remove() }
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
