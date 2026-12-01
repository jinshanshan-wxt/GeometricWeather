package wangdaye.com.geometricweather.location.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Bundle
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
        if (!background && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            request.listenForSatelliteOutput()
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

    private fun parseSatelliteFix(message: String): Location? {
        val sentence = message.trim()
        val checksumStart = sentence.indexOf('*')
        if (!sentence.startsWith('$') || checksumStart < 1 || checksumStart + 3 != sentence.length) return null
        val payload = sentence.substring(1, checksumStart)
        val checksum = sentence.substring(checksumStart + 1).toIntOrNull(16)
        if (payload.fold(0) { sum, character -> sum xor character.toInt() } != checksum) return null
        val fields = payload.split(',')
        if (fields.size < 8 || !fields[0].endsWith("GGA")) return null
        if (fields[6].toIntOrNull() !in setOf(1, 2, 4, 5) || (fields[7].toIntOrNull() ?: 0) < 4) return null

        val latitude = nmeaCoordinate(fields[2], fields[3], 'N', 'S', 90) ?: return null
        val longitude = nmeaCoordinate(fields[4], fields[5], 'E', 'W', 180) ?: return null
        return Location(LocationManager.GPS_PROVIDER).apply {
            this.latitude = latitude
            this.longitude = longitude
        }
    }

    private fun nmeaCoordinate(value: String, hemisphere: String, positive: Char, negative: Char, limit: Int): Double? {
        val direction = hemisphere.singleOrNull()
        if (direction != positive && direction != negative) return null
        val packed = value.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return null
        val degrees = (packed / 100).toInt()
        val minutes = packed % 100
        val coordinate = degrees + minutes / 60
        if (minutes >= 60 || coordinate > limit) return null
        return if (direction == negative) -coordinate else coordinate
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                request.nmeaListener?.let { request.manager.removeNmeaListener(it) }
            }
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
        var nmeaListener: OnNmeaMessageListener? = null
            private set
        private val startedAtMillis = System.currentTimeMillis()
        private var sawNmea = false
        private val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        var timeout: Runnable? = null
            private set

        @androidx.annotation.RequiresApi(Build.VERSION_CODES.N)
        fun listenForSatelliteOutput() {
            val listener = OnNmeaMessageListener { message, timestamp ->
                if (activeRequest === this) {
                    if (!sawNmea) {
                        sawNmea = true
                        Log.d("GeoWeatherLocation", "Received satellite receiver output")
                    }
                    if (timestamp >= startedAtMillis) parseSatelliteFix(message)?.let {
                        Log.d("GeoWeatherLocation", "Received a valid NMEA satellite fix")
                        complete(it)
                    }
                }
            }
            try {
                if (manager.addNmeaListener(listener, handler)) {
                    nmeaListener = listener
                    Log.d("GeoWeatherLocation", "Listening for NMEA satellite fixes")
                }
            } catch (e: SecurityException) {
                Log.d("GeoWeatherLocation", "Satellite output listener was denied", e)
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
