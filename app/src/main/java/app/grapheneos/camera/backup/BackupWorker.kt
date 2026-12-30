package app.grapheneos.camera.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.grapheneos.camera.R
import app.grapheneos.camera.duress.SetupActivity
import app.grapheneos.camera.duress.Mp4
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.TimeUnit

/** Uploads finished pieces until none are left. */
class BackupWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    private val settings = BackupSettings(context)
    private val notifications = context.getSystemService(NotificationManager::class.java)

    override fun doWork(): Result = synchronized(BackupWorker) {
        if (next() == null) return Result.success()
        createChannels()
        try {
            // Lifts the ten minute limit on background work. Not always allowed from the
            // background, in which case the upload continues over several runs.
            setForegroundAsync(progressInfo()).get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.i(TAG, "uploading without the foreground: $e")
        }
        try {
            val target = settings.target() ?: return Result.success()
            while (true) {
                if (isStopped) return Result.retry()
                val entry = next() ?: break
                try {
                    target.upload(Source(entry), entry) { isStopped }
                    Log.i(TAG, "backed up ${entry.name}")
                    entry.remove()
                } catch (e: FileNotFoundException) {
                    Log.w(TAG, "${entry.name} was deleted before it was backed up")
                    entry.remove()
                }
            }
            settings.problem = null
            notifications.cancel(PROBLEM)
            Result.success()
        } catch (e: NeedsAttention) {
            Log.w(TAG, "backup needs attention: ${e.message}")
            if (settings.problem != e.message) {
                settings.problem = e.message
                notifyProblem(e.message!!)
            }
            Result.retry()
        } catch (e: IOException) {
            Log.w(TAG, "backup will be retried", e)
            Result.retry()
        }
    }

    private fun next() = BackupQueue.next(applicationContext)

    private inner class Source(private val entry: BackupQueue.Entry) : ClipSource {
        private fun descriptor() = BackupQueue.openFile(applicationContext, entry.uri, "r")

        override val name get() = entry.name
        override val folder get() = entry.folder
        private val header: ByteArray
        private val end: Long
        override val size get() = header.size + end - entry.start

        init {
            descriptor().use {
                end = if (entry.end < 0) it.statSize else entry.end
                // Opened, but cut short before anything was written, or no longer the same file
                if (end <= entry.start || end > it.statSize) throw FileNotFoundException(entry.name)
                header = if (entry.end < 0) ByteArray(0) else {
                    Mp4.pieceHeader(FileInputStream(it.fileDescriptor).channel, entry.start, end, entry.header)
                }
            }
        }

        override fun open(offset: Long): InputStream {
            val descriptor = descriptor()
            val file = object : FileInputStream(descriptor.fileDescriptor) {
                override fun close() {
                    super.close()
                    descriptor.close()
                }
            }
            val inFile = offset - header.size
            file.channel.position(entry.start + maxOf(inFile, 0))
            if (inFile >= 0) return file
            return SequenceInputStream(ByteArrayInputStream(header, offset.toInt(), -inFile.toInt()), file)
        }
    }

    private fun createChannels() {
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROGRESS, applicationContext.getString(R.string.backup_channel_progress),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROBLEM, applicationContext.getString(R.string.backup_channel_problem),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private fun progressInfo() = ForegroundInfo(
        PROGRESS,
        Notification.Builder(applicationContext, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.storage)
            .setContentTitle(applicationContext.getString(R.string.backup_in_progress))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setOngoing(true)
            .build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    )

    private fun notifyProblem(message: String) {
        notifications.notify(
            PROBLEM,
            Notification.Builder(applicationContext, CHANNEL_PROBLEM)
                .setSmallIcon(R.drawable.storage)
                .setContentTitle(applicationContext.getString(R.string.backup_paused))
                .setContentText(message)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        applicationContext, 1, Intent(applicationContext, SetupActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
        )
    }

    /** Also the lock that keeps two workers from uploading the same clip. */
    companion object {
        private const val TAG = "BackupWorker"
        private const val CHANNEL_PROGRESS = "backup"
        private const val CHANNEL_PROBLEM = "backup-problem"
        private const val PROGRESS = 2
        private const val PROBLEM = 3
    }
}
