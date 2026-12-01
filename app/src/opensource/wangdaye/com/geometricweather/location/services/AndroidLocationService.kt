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
import android.util.Log

private const val FOREGROUND_FIX_TIMEOUT_MILLIS = 15_000L
private const val FOREGROUND_FIX_INTERVAL_MILLIS = 1_000L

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

        if (!androidx.core.location.LocationManagerCompat.isLocationEnabled(manager)) {
            callback.onCompleted(null)
            return@onMain
        }

        val providers = listOfNotNull(
            LocationManager.FUSED_PROVIDER.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S },
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        val bestProvider = providers.firstOrNull { it in manager.allProviders } ?: LocationManager.PASSIVE_PROVIDER
        val request = FixRequest(manager, callback)
        activeRequest = request
        try {
            Log.d("GeoWeatherLocation", "Requesting Android location from " + bestProvider)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val locationRequest = LocationRequest.Builder(FOREGROUND_FIX_INTERVAL_MILLIS)
                    .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                    .build()
                manager.requestLocationUpdates(bestProvider, locationRequest, context.mainExecutor, request)
            } else {
                manager.requestLocationUpdates(bestProvider, FOREGROUND_FIX_INTERVAL_MILLIS, 0f, request, handler.looper)
            }
        } catch (e: SecurityException) {
            Log.d("GeoWeatherLocation", "Location permission unavailable", e)
            request.complete(null)
            return@onMain
        } catch (e: IllegalArgumentException) {
            Log.d("GeoWeatherLocation", "Location provider unavailable", e)
            request.complete(null)
            return@onMain
        }

        request.scheduleTimeout(FOREGROUND_FIX_TIMEOUT_MILLIS) {
            val cached = providers.asSequence().mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }.firstOrNull()
            if (cached != null) Log.d("GeoWeatherLocation", "Using last known position from " + cached.provider)
            request.complete(cached)
        }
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
        private val callback: LocationCallback
    ) : LocationListener {
        var timeout: Runnable? = null
            private set

        fun scheduleTimeout(delayMillis: Long, action: () -> Unit) {
            val task = Runnable { if (activeRequest === this) action() }
            timeout = task
            handler.postDelayed(task, delayMillis)
        }

        fun complete(location: Location?) {
            if (activeRequest !== this) return
            if (location == null) Log.d("GeoWeatherLocation", "No position from Android providers")
            cancelActiveRequest()
            callback.onCompleted(location?.let { Result(it.latitude.toFloat(), it.longitude.toFloat()) })
        }

        override fun onLocationChanged(location: Location) {
            Log.d("GeoWeatherLocation", "Received position from " + location.provider)
            complete(location)
        }
        override fun onStatusChanged(provider: String, status: Int, extras: Bundle) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }
}
