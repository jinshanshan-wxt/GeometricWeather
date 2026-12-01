package wangdaye.com.geometricweather.location.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit

private const val FIX_TIMEOUT_MILLIS = 20_000L
private const val FOREGROUND_FIX_TIMEOUT_MILLIS = 15_000L
private const val FOREGROUND_FIX_INTERVAL_MILLIS = 1_000L
private val MAX_CACHED_AGE_NANOS = TimeUnit.HOURS.toNanos(48)

@SuppressLint("MissingPermission")
open class AndroidLocationService : LocationService() {

    private val handler = Handler(Looper.getMainLooper())
    private var activeRequest: FixRequest? = null

    override fun requestLocation(context: Context, callback: LocationCallback) =
        requestLocation(context, false, callback)

    override fun requestLocation(context: Context, background: Boolean, callback: LocationCallback) = onMain {
        cancelActiveRequest()
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager == null || !hasPermissions(context)) {
            callback.onCompleted(null)
            return@onMain
        }

        val providers = try {
            manager.getProviders(true).filter { it == LocationManager.GPS_PROVIDER }
        } catch (e: SecurityException) {
            Log.w("GeoWeatherLocation", "Cannot enumerate location providers", e)
            emptyList()
        }

        if (providers.isEmpty()) {
            callback.onCompleted(null)
            return@onMain
        }

        val request = FixRequest(manager, callback, requireFreshFix = !background)
        activeRequest = request
        val registered = providers.filter { provider ->
            try {
                if (!background && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // Breezy Weather uses a one-second balanced request. Use the GPS
                    // provider explicitly to keep positioning independent of Play services.
                    val locationRequest = LocationRequest.Builder(FOREGROUND_FIX_INTERVAL_MILLIS)
                        .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                        .build()
                    Log.d("GeoWeatherLocation", "Requesting GPS updates every second")
                    manager.requestLocationUpdates(provider, locationRequest, context.mainExecutor, request)
                } else {
                    val interval = if (background) 0L else FOREGROUND_FIX_INTERVAL_MILLIS
                    manager.requestLocationUpdates(provider, interval, 0f, request, handler.looper)
                }
                true
            } catch (e: SecurityException) {
                Log.d("GeoWeatherLocation", "Location permission unavailable for " + provider, e)
                false
            } catch (e: IllegalArgumentException) {
                Log.d("GeoWeatherLocation", "Location provider unavailable: " + provider, e)
                false
            }
        }

        if (registered.isEmpty()) {
            request.complete(if (background) lastKnownLocation(manager, providers) else null)
            return@onMain
        }

        val timeout = if (background) FIX_TIMEOUT_MILLIS else FOREGROUND_FIX_TIMEOUT_MILLIS
        request.scheduleTimeout(timeout) {
            request.complete(if (background) lastKnownLocation(manager, providers) else null)
        }
    }

    private fun lastKnownLocation(manager: LocationManager, providers: List<String>): Location? {
        val now = SystemClock.elapsedRealtimeNanos()
        val latest = providers.mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }.filter { now - it.elapsedRealtimeNanos in 0..MAX_CACHED_AGE_NANOS }
            .maxByOrNull { it.elapsedRealtimeNanos }

        if (latest == null) {
            Log.d("GeoWeatherLocation", "No fresh fix or usable cached position")
        } else {
            val ageMinutes = TimeUnit.NANOSECONDS.toMinutes(now - latest.elapsedRealtimeNanos)
            Log.d("GeoWeatherLocation", "Using cached position from " + latest.provider + ", age=" + ageMinutes + " min")
        }
        return latest
    }

    override fun cancel() = onMain { cancelActiveRequest() }

    override val permissions: Array<String>
        get() = arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == handler.looper) action() else handler.post { action() }
    }

    private fun cancelActiveRequest() {
        val request = activeRequest ?: return
        activeRequest = null
        request.timeout?.let { handler.removeCallbacks(it) }
        try {
            request.manager.removeUpdates(request)
        } catch (e: SecurityException) {
            Log.d("GeoWeatherLocation", "Location permission changed before cancellation", e)
        }
    }

    private inner class FixRequest(
        val manager: LocationManager,
        private val callback: LocationCallback,
        private val requireFreshFix: Boolean
    ) : LocationListener {
        private val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        var timeout: Runnable? = null
            private set

        fun scheduleTimeout(delayMillis: Long, action: () -> Unit) {
            val task = Runnable { if (activeRequest === this) action() }
            timeout = task
            handler.postDelayed(task, delayMillis)
        }

        fun complete(location: Location?) {
            if (activeRequest !== this) return
            if (requireFreshFix && location == null) {
                Log.d("GeoWeatherLocation", "No fresh position received for foreground request")
            }
            cancelActiveRequest()
            callback.onCompleted(location?.let { Result(it.latitude.toFloat(), it.longitude.toFloat()) })
        }

        override fun onLocationChanged(location: Location) {
            if (requireFreshFix && location.elapsedRealtimeNanos < startedAtNanos) return
            Log.d("GeoWeatherLocation", "Received position from " + location.provider)
            complete(location)
        }
        override fun onStatusChanged(provider: String, status: Int, extras: Bundle) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }
}
