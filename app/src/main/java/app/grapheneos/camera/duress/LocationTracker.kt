package app.grapheneos.camera.duress

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executor

/** Follows the phone's position while recording. Never something that recording waits for. */
class LocationTracker(
    private val context: Context,
    private val executor: Executor,
    private val onFound: () -> Unit,
) {
    private val manager = context.getSystemService(LocationManager::class.java)

    @Volatile var latest: Fix? = null
        private set

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            accept(location)
            onFound()
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    /** @return whether there's any prospect of a position */
    @SuppressLint("MissingPermission") // checked, and refusals are caught
    fun start(): Boolean {
        if (!isAllowed(context) || manager == null || !manager.isLocationEnabled) return false
        val request = LocationRequest.Builder(INTERVAL).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build()
        // Satellites as well, because the fused provider is only as good as what the phone comes with
        return listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { it in manager.allProviders }
            .count { provider ->
                try {
                    manager.getLastKnownLocation(provider)?.let { if (ageMs(it) < MAX_LAST_KNOWN) accept(it) }
                    manager.requestLocationUpdates(provider, request, executor, listener)
                    true
                } catch (e: Exception) {
                    // An approximate permission rules out some of them
                    Log.w(TAG, "$provider isn't available", e)
                    false
                }
            } > 0
    }

    fun stop() {
        manager?.removeUpdates(listener)
    }

    private fun ageMs(location: Location) = SystemClock.elapsedRealtime() - location.elapsedRealtimeMillis

    private fun accept(location: Location) {
        // By the phone's clock, like everything else in the file
        val timeMs = System.currentTimeMillis() - ageMs(location)
        val fix = Fix(
            timeMs, location.latitude, location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy else null,
            altitude = if (location.hasAltitude()) location.altitude else null,
            speed = if (location.hasSpeed()) location.speed else null,
            bearing = if (location.hasBearing()) location.bearing else null,
        )
        val last = latest
        if (last == null || timeMs - last.timeMs > OUTDATED ||
            (timeMs >= last.timeMs && (fix.accuracy ?: Float.MAX_VALUE) <= (last.accuracy ?: Float.MAX_VALUE))
        ) {
            latest = fix
        }
    }

    companion object {
        private const val TAG = "LocationTracker"
        private const val INTERVAL = 1000L
        private const val OUTDATED = 5000L
        private const val MAX_LAST_KNOWN = 5 * 60 * 1000L

        val PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
        )

        fun isAllowed(context: Context) = PERMISSIONS.any {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

        fun isPrecise(context: Context) =
            context.checkSelfPermission(PERMISSIONS[0]) == PackageManager.PERMISSION_GRANTED
    }
}
