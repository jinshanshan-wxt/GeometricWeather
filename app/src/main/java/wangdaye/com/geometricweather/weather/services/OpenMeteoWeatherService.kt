package wangdaye.com.geometricweather.weather.services

import android.content.Context
import com.google.gson.JsonObject
import io.reactivex.Observable
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.schedulers.Schedulers
import wangdaye.com.geometricweather.common.basic.models.Location
import wangdaye.com.geometricweather.common.basic.models.options.provider.WeatherSource
import wangdaye.com.geometricweather.common.rxjava.BaseObserver
import wangdaye.com.geometricweather.common.rxjava.ObserverContainer
import wangdaye.com.geometricweather.common.rxjava.SchedulerTransformer
import wangdaye.com.geometricweather.settings.SettingsManager
import wangdaye.com.geometricweather.weather.apis.OpenMeteoApi
import wangdaye.com.geometricweather.weather.converters.OpenMeteoResultConverter
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class OpenMeteoWeatherService @Inject constructor(
    private val api: OpenMeteoApi
) : WeatherService() {

    private val requests = CompositeDisposable()

    override fun requestWeather(context: Context, location: Location, callback: RequestWeatherCallback) {
        if (!location.isUsable || !validCoordinates(location.latitude, location.longitude)) {
            callback.requestWeatherFailed(location)
            return
        }

        val latitude = if (location.isCurrentPosition) toWeatherGrid(location.latitude) else location.latitude
        val longitude = if (location.isCurrentPosition) toWeatherGrid(location.longitude) else location.longitude
        Observable.zip(
            api.forecast(latitude, longitude),
            api.airQuality(latitude, longitude)
                .subscribeOn(Schedulers.io())
                .timeout(6, TimeUnit.SECONDS)
                .onErrorReturnItem(JsonObject())
        ) { forecast, airQuality ->
            OpenMeteoResultConverter.convert(context, location, forecast, airQuality)
        }
            .compose(SchedulerTransformer.create())
            .subscribe(ObserverContainer(requests, object : BaseObserver<Location>() {
                override fun onSucceed(result: Location) = callback.requestWeatherSuccess(result)
                override fun onFailed() = callback.requestWeatherFailed(location)
            }))
    }

    override fun requestLocation(context: Context, query: String): List<Location> {
        val language = SettingsManager.getInstance(context).language.locale.language
        val response = try {
            api.search(query.trim(), language).execute().body()
        } catch (_: IOException) {
            null
        } ?: return emptyList()

        return response.get("results")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { entry ->
            val result = entry.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = result.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: return@mapNotNull null
            val latitude = result.get("latitude")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asFloat ?: return@mapNotNull null
            val longitude = result.get("longitude")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asFloat ?: return@mapNotNull null
            if (!validCoordinates(latitude, longitude)) return@mapNotNull null
            val name = result.text("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val countryCode = result.text("country_code")
            Location(
                cityId = "geonames:$id", latitude = latitude, longitude = longitude,
                timeZone = result.text("timezone").takeIf { it.isNotEmpty() }
                    ?.let { TimeZone.getTimeZone(it) } ?: TimeZone.getDefault(),
                country = result.text("country").ifEmpty { countryCode },
                province = result.text("admin1"), city = name, district = "",
                weatherSource = WeatherSource.OPEN_METEO,
                isCurrentPosition = false, isResidentPosition = false, isChina = countryCode == "CN"
            )
        }.orEmpty()
    }

    override fun requestLocation(context: Context, location: Location, callback: RequestLocationCallback) {
        if (!validCoordinates(location.latitude, location.longitude)) {
            callback.requestLocationFailed("")
            return
        }

        // A roughly 5 km grid is sufficient for local weather.
        val latitude = toWeatherGrid(location.latitude)
        val longitude = toWeatherGrid(location.longitude)
        val query = "$latitude,$longitude"
        val localPosition = Location(
            cityId = "gps:$query", latitude = latitude, longitude = longitude,
            timeZone = location.timeZone, country = "", province = "", city = "", district = "",
            weatherSource = WeatherSource.OPEN_METEO,
            isCurrentPosition = location.isCurrentPosition, isResidentPosition = location.isResidentPosition,
            isChina = false
        )
        callback.requestLocationSuccess(query, listOf(localPosition))
    }

    override fun cancel() = requests.clear()

    private fun JsonObject.text(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()

    private fun toWeatherGrid(coordinate: Float): Float = kotlin.math.round(coordinate * 20f) / 20f

    private fun validCoordinates(latitude: Float, longitude: Float): Boolean =
        latitude in -90f..90f && longitude in -180f..180f
}
