package app.grapheneos.camera.duress

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import app.grapheneos.camera.R

/** Keeps the process, the cameras and the microphone available once the app is off screen. */
class DuressService : Service() {
    private val listener = { status: RecorderStatus, _: Map<Side, Preview> ->
        if (!status.active && !status.finishing) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.duress_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.recording)
            .setContentTitle(getString(R.string.duress_recording))
            // Not shown on the lock screen, where others may see it
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, DuressActivity::class.java)
                        .putExtra(DuressActivity.EXTRA_VIEW_ONLY, true), PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            try {
                // So that clips still get a position once the screen is off
                val location = if (LocationTracker.isAllowed(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
                startForeground(NOTIFICATION, notification, types or location)
            } catch (e: Exception) {
                Log.w("DuressService", "trying without location", e)
                startForeground(NOTIFICATION, notification, types)
            }
        } catch (e: Exception) {
            // The recording itself carries on for as long as the app is on screen
            Log.e("DuressService", "unable to enter the foreground", e)
        }
        DuressRecorder.removeListener(listener)
        DuressRecorder.addListener(listener)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        DuressRecorder.removeListener(listener)
    }

    companion object {
        private const val CHANNEL = "duress"
        private const val NOTIFICATION = 1

        fun start(context: Context) {
            try {
                // Not startForegroundService(): that crashes the app, and with it the recording, if
                // Android then refuses the foreground. Callers are on screen, where this is allowed.
                context.startService(Intent(context, DuressService::class.java))
            } catch (e: Exception) {
                Log.e("DuressService", "unable to start", e)
            }
        }
    }
}
