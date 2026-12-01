package wangdaye.com.geometricweather.location.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit

private const val FIX_TIMEOUT_MILLIS = 20_000L
private const val FOREGROUND_FIX_TIMEOUT_MILLIS = 12_000L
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
        if (!background && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            request.scheduleTimeout(FOREGROUND_FIX_TIMEOUT_MILLIS) { request.complete(null) }
            request.requestCurrentGpsFix(context)
            return@onMain
        }

        val registered = providers.filter { provider ->
            try {
                manager.requestLocationUpdates(provider, 0L, 0f, request, Looper.getMainLooper())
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
        request.cancellation.cancel()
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
        val cancellation = CancellationSignal()
        private val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        var timeout: Runnable? = null
            private set

        @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
        fun requestCurrentGpsFix(context: Context) {
            try {
                Log.d("GeoWeatherLocation", "Requesting a single fix from GPS_PROVIDER")
                manager.getCurrentLocation(LocationManager.GPS_PROVIDER, cancellation, context.mainExecutor) { location ->
                    if (activeRequest !== this) return@getCurrentLocation
                    if (location == null) {
                        Log.d("GeoWeatherLocation", "Single GPS request returned no position")
                        complete(null)
                    } else if (location.elapsedRealtimeNanos >= startedAtNanos) {
                        onLocationChanged(location)
                    } else {
                        // A recent cached result can be returned by getCurrentLocation.
                        // Keep listening for a fresh fix within the original time budget.
                        startFreshGpsListener()
                    }
                }
            } catch (e: SecurityException) {
                Log.d("GeoWeatherLocation", "Single GPS request was denied", e)
                complete(null)
            } catch (e: IllegalArgumentException) {
                Log.d("GeoWeatherLocation", "GPS provider unavailable for single request", e)
                complete(null)
            }
        }

        private fun startFreshGpsListener() {
            try {
                Log.d("GeoWeatherLocation", "Single GPS request returned an old fix; waiting for a fresh fix")
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, this, handler.looper)
            } catch (e: SecurityException) {
                Log.d("GeoWeatherLocation", "Fresh GPS listener was denied", e)
                complete(null)
            } catch (e: IllegalArgumentException) {
                Log.d("GeoWeatherLocation", "GPS provider unavailable for fresh listener", e)
                complete(null)
            }
        }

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
