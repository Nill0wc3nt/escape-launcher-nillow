package com.geecee.escapelauncher.feature.weather

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import jakarta.inject.Inject
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Weather without Google Play Services: the location comes from Android's own LocationManager
 * (works on GrapheneOS and other de-Googled systems), the weather from Open-Meteo.
 *
 * Callers check the location permission first (see WeatherViewModel).
 */
class WeatherImpl @Inject constructor() : WeatherProxy {
    private val executor = Executors.newSingleThreadExecutor()

    @SuppressLint("MissingPermission")
    override fun getWeather(context: Context, useFarenheit: Boolean, callback: (String) -> Unit) {
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (locationManager == null) {
            callback("unavailable")
            return
        }

        val recent = recentLastKnownLocation(locationManager)
        if (recent != null) {
            executor.execute { fetchWeather(recent, useFarenheit, callback) }
            return
        }

        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { locationManager.isProviderEnabled(it) }
        if (provider == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.e("Weather", "No usable location provider")
            callback("unavailable")
            return
        }

        try {
            locationManager.getCurrentLocation(provider, null, executor) { location ->
                if (location == null) {
                    callback("unavailable")
                } else {
                    fetchWeather(location, useFarenheit, callback)
                }
            }
        } catch (e: Exception) {
            // SecurityException when only coarse location is granted and the provider is GPS
            Log.e("Weather", "Failed to get location", e)
            callback("unavailable")
        }
    }

    /** Newest cached location from any enabled provider that is less than [MAX_LOCATION_AGE_NANOS] old */
    @SuppressLint("MissingPermission")
    private fun recentLastKnownLocation(locationManager: LocationManager): Location? {
        val now = SystemClock.elapsedRealtimeNanos()
        return locationManager.getProviders(true)
            .mapNotNull { provider ->
                try {
                    locationManager.getLastKnownLocation(provider)
                } catch (_: Exception) {
                    null
                }
            }
            .filter { now - it.elapsedRealtimeNanos < MAX_LOCATION_AGE_NANOS }
            .maxByOrNull { it.elapsedRealtimeNanos }
    }

    /** Blocking; runs on [executor] */
    private fun fetchWeather(location: Location, useFarenheit: Boolean, callback: (String) -> Unit) {
        val unitParam = if (useFarenheit) "&temperature_unit=fahrenheit" else ""
        val unitSymbol = if (useFarenheit) "°F" else "°C"
        val url = URL(
            "https://api.open-meteo.com/v1/forecast?" +
                    "latitude=${location.latitude}&longitude=${location.longitude}&current_weather=true" +
                    unitParam
        )

        var connection: HttpURLConnection? = null
        try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
            }
            val json = connection.inputStream.bufferedReader().use { it.readText() }
            val temp = JSONObject(json).optJSONObject("current_weather")
                ?.optDouble("temperature", Double.NaN) ?: Double.NaN

            if (temp.isNaN()) {
                Log.e("Weather", "Weather data missing in response: $json")
                callback("~~")
            } else {
                callback("${temp.roundToInt()}$unitSymbol")
            }
        } catch (e: Exception) {
            Log.e("Weather", "Network request failed", e)
            callback("~~")
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000
        const val MAX_LOCATION_AGE_NANOS = 30L * 60 * 1_000_000_000 // 30 min, same as the refresh interval
    }
}
