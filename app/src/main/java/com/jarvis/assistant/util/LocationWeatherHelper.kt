package com.jarvis.assistant.util

import android.content.Context
import android.util.Log
import com.jarvis.assistant.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WeatherData(
    val temperature: String,
    val condition: String,
    val details: String,
    val iconResId: Int,
    val cityName: String
)

object LocationWeatherHelper {

    private const val TAG = "LocationWeatherHelper"
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /**
     * Weather for the phone's real position (GPS / network radios, never IP-based, so VPN or
     * proxy does not matter). Time-limited: returns null instead of hanging.
     */
    suspend fun fetchWeather(context: Context): WeatherData? = withContext(Dispatchers.IO) {
        if (!PermissionHelper.hasLocationPermission(context)) {
            Log.w(TAG, "Location permission not granted")
            return@withContext null
        }

        val fix = DeviceLocation.getFix(context, preferGps = false, budgetMs = 14_000L, allowStale = true)
        if (fix == null) {
            Log.w(TAG, "No device location available (location off, indoors, or no provider)")
            return@withContext null
        }

        // City name from the platform geocoder only (no extra online lookup for weather).
        val place = DeviceLocation.reverseGeocode(context, fix.latitude, fix.longitude, allowOnlineFallback = false)
        val cityName = place?.city ?: place?.area ?: "My Location"
        fetchOpenMeteoWeather(fix.latitude, fix.longitude, cityName)
    }

    private fun fetchOpenMeteoWeather(lat: Double, lon: Double, cityName: String): WeatherData? {
        val latStr = String.format(Locale.US, "%.4f", lat)
        val lonStr = String.format(Locale.US, "%.4f", lon)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$latStr&longitude=$lonStr&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code&daily=temperature_2m_max,temperature_2m_min&timezone=auto"
        val request = Request.Builder().url(url).build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val json = JSONObject(body)

                val current = json.getJSONObject("current")
                val temp = current.getDouble("temperature_2m")
                val feelsLike = current.getDouble("apparent_temperature")
                val humidity = Math.round(current.getDouble("relative_humidity_2m")).toInt()
                val code = Math.round(current.getDouble("weather_code")).toInt()

                val daily = json.optJSONObject("daily")
                val maxTemp = daily?.optJSONArray("temperature_2m_max")?.optDouble(0, temp) ?: temp
                val minTemp = daily?.optJSONArray("temperature_2m_min")?.optDouble(0, temp) ?: temp

                val (condText, iconRes) = getWeatherCondition(code)

                val tempStr = "${Math.round(temp)}°C"
                val conditionStr = "$condText • $cityName"
                val detailsStr = "Feels ${Math.round(feelsLike)}° • H ${Math.round(maxTemp)}° L ${Math.round(minTemp)}° • $humidity% humidity"

                WeatherData(
                    temperature = tempStr,
                    condition = conditionStr,
                    details = detailsStr,
                    iconResId = iconRes,
                    cityName = cityName
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch weather from Open-Meteo: ${e.message}")
            null
        }
    }

    private fun getWeatherCondition(code: Int): Pair<String, Int> {
        return when (code) {
            0 -> "Clear Sky" to R.drawable.ic_weather_sun
            1 -> "Mainly Clear" to R.drawable.ic_weather_sun
            2 -> "Partly Cloudy" to R.drawable.ic_weather_cloud
            3 -> "Overcast" to R.drawable.ic_weather_cloud
            45, 48 -> "Foggy" to R.drawable.ic_weather_cloud
            51, 53, 55 -> "Drizzle" to R.drawable.ic_weather_rain
            56, 57 -> "Freezing Drizzle" to R.drawable.ic_weather_rain
            61, 63, 65 -> "Rain" to R.drawable.ic_weather_rain
            66, 67 -> "Freezing Rain" to R.drawable.ic_weather_rain
            71, 73, 75, 77 -> "Snow" to R.drawable.ic_weather_cloud
            80, 81, 82 -> "Rain Showers" to R.drawable.ic_weather_rain
            85, 86 -> "Snow Showers" to R.drawable.ic_weather_cloud
            95, 96, 99 -> "Thunderstorm" to R.drawable.ic_weather_thunder
            else -> "Clear" to R.drawable.ic_weather_sun
        }
    }
}
