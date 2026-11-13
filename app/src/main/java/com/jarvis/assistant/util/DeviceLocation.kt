package com.jarvis.assistant.util

import android.annotation.SuppressLint
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val provider: String,
    val ageSeconds: Long,
    val isFresh: Boolean
)

data class PlaceInfo(
    val summary: String,
    val area: String?,
    val city: String?,
    val state: String?,
    val country: String?
)

/**
 * Real device location.
 *
 * Uses ONLY the phone's own location radios (GPS / fused / network-Wi-Fi-cell) through
 * [LocationManager]. It never uses the IP address, so a VPN or proxy cannot change the result.
 *
 * Works with "precise" and "approximate only" permission grants (Android 12+), and every call
 * is time-limited so the UI / voice tool can never hang waiting for a fix.
 */
object DeviceLocation {

    private const val TAG = "DeviceLocation"

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    fun hasFinePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (e: Exception) {
            false
        }
    }

    private fun providerEnabled(lm: LocationManager, provider: String): Boolean =
        try {
            lm.isProviderEnabled(provider)
        } catch (e: Exception) {
            false
        }

    /** One fresh fix from a single provider, cancellable and time-limited. */
    @SuppressLint("MissingPermission")
    private suspend fun freshFromProvider(
        context: Context,
        lm: LocationManager,
        provider: String,
        timeoutMs: Long
    ): Location? {
        if (timeoutMs <= 0L) return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Location?> { cont ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val signal = CancellationSignal()
                        cont.invokeOnCancellation {
                            try {
                                signal.cancel()
                            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceLocation", e) }
                        }
                        lm.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(context)) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    } else {
                        val request = LocationRequestCompat.Builder(1000L)
                            .setQuality(
                                if (provider == LocationManager.GPS_PROVIDER)
                                    LocationRequestCompat.QUALITY_HIGH_ACCURACY
                                else
                                    LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY
                            )
                            .setMaxUpdates(1)
                            .build()
                        val listener = object : LocationListenerCompat {
                            override fun onLocationChanged(location: Location) {
                                try {
                                    LocationManagerCompat.removeUpdates(lm, this)
                                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceLocation", e) }
                                if (cont.isActive) cont.resume(location)
                            }
                        }
                        cont.invokeOnCancellation {
                            try {
                                LocationManagerCompat.removeUpdates(lm, listener)
                            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceLocation", e) }
                        }
                        LocationManagerCompat.requestLocationUpdates(
                            lm, provider, request, listener, Looper.getMainLooper()
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Provider $provider failed: ${e.message}")
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        val providers = try {
            lm.getProviders(true)
        } catch (e: Exception) {
            emptyList<String>()
        }
        for (p in providers) {
            val l = try {
                lm.getLastKnownLocation(p)
            } catch (e: Exception) {
                null
            }
            if (l != null && (best == null || l.time > best.time)) best = l
        }
        return best
    }

    private fun toFix(loc: Location, fresh: Boolean): LocationFix {
        val ageMs = ((SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L)
            .coerceAtLeast(0L)
        return LocationFix(
            latitude = loc.latitude,
            longitude = loc.longitude,
            accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else null,
            provider = loc.provider ?: "unknown",
            ageSeconds = ageMs / 1000L,
            isFresh = fresh
        )
    }

    /**
     * @param preferGps true for "where am I" (real GPS first), false for weather (fast network/fused first)
     * @param budgetMs total time allowed to get a fresh fix
     * @param allowStale fall back to the newest last-known location when no fresh fix arrives
     */
    @SuppressLint("MissingPermission")
    suspend fun getFix(
        context: Context,
        preferGps: Boolean,
        budgetMs: Long,
        allowStale: Boolean
    ): LocationFix? {
        val app = context.applicationContext
        if (!PermissionHelper.hasLocationPermission(app)) return null
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        if (!isLocationEnabled(app)) return null

        val gpsOk = hasFinePermission(app) && providerEnabled(lm, LocationManager.GPS_PROVIDER)
        val netOk = providerEnabled(lm, LocationManager.NETWORK_PROVIDER)
        val fusedOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            providerEnabled(lm, LocationManager.FUSED_PROVIDER)

        // (provider, slot in ms)
        val plan = mutableListOf<Pair<String, Long>>()
        if (preferGps) {
            if (gpsOk) plan.add(LocationManager.GPS_PROVIDER to 9_000L)
            if (fusedOk) plan.add(LocationManager.FUSED_PROVIDER to 4_000L)
            if (netOk) plan.add(LocationManager.NETWORK_PROVIDER to 4_000L)
        } else {
            if (fusedOk) plan.add(LocationManager.FUSED_PROVIDER to 5_000L)
            if (netOk) plan.add(LocationManager.NETWORK_PROVIDER to 5_000L)
            if (gpsOk) plan.add(LocationManager.GPS_PROVIDER to 8_000L)
        }

        val deadline = SystemClock.elapsedRealtime() + budgetMs
        for ((provider, slot) in plan) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            val loc = freshFromProvider(app, lm, provider, minOf(slot, remaining))
            if (loc != null) return toFix(loc, fresh = true)
        }

        if (!allowStale) return null
        val last = bestLastKnown(lm) ?: return null
        return toFix(last, fresh = false)
    }

    // ---------------------------------------------------------------- reverse geocoding

    suspend fun reverseGeocode(
        context: Context,
        lat: Double,
        lon: Double,
        allowOnlineFallback: Boolean
    ): PlaceInfo? {
        val local = withTimeoutOrNull(4_000L) { geocoderLookup(context.applicationContext, lat, lon) }
        if (local != null) return local
        if (!allowOnlineFallback) return null
        return withTimeoutOrNull(6_000L) { withContext(Dispatchers.IO) { nominatimLookup(lat, lon) } }
    }

    private suspend fun geocoderLookup(context: Context, lat: Double, lon: Double): PlaceInfo? {
        return try {
            if (!Geocoder.isPresent()) return null
            val geocoder = Geocoder(context, Locale.getDefault())
            val list: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine<List<Address>?> { cont ->
                    try {
                        geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses)
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resume(null)
                            }
                        })
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    try {
                        @Suppress("DEPRECATION")
                        geocoder.getFromLocation(lat, lon, 1)
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            val a = list?.firstOrNull() ?: return null
            val line = a.getAddressLine(0)?.takeIf { it.isNotBlank() }
            val area = a.subLocality ?: a.thoroughfare
            val city = a.locality ?: a.subAdminArea
            val summary = line ?: listOfNotNull(area, city, a.adminArea, a.countryName).joinToString(", ")
            if (summary.isBlank()) null else PlaceInfo(summary, area, city, a.adminArea, a.countryName)
        } catch (e: Exception) {
            Log.w(TAG, "Geocoder failed: ${e.message}")
            null
        }
    }

    private fun nominatimLookup(lat: Double, lon: Double): PlaceInfo? {
        val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&addressdetails=1&zoom=18" +
            "&lat=" + String.format(Locale.US, "%.6f", lat) +
            "&lon=" + String.format(Locale.US, "%.6f", lon)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ARKITAK-Android/2.0 (personal voice assistant)")
            .header("Accept-Language", Locale.getDefault().toLanguageTag())
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val json = JSONObject(body)
                val addr = json.optJSONObject("address")
                val area = addr?.let {
                    listOf("suburb", "neighbourhood", "quarter", "village", "hamlet")
                        .map { k -> it.optString(k, "") }.firstOrNull { v -> v.isNotBlank() }
                }
                val city = addr?.let {
                    listOf("city", "town", "municipality", "county", "state_district")
                        .map { k -> it.optString(k, "") }.firstOrNull { v -> v.isNotBlank() }
                }
                val state = addr?.optString("state", "")?.takeIf { it.isNotBlank() }
                val country = addr?.optString("country", "")?.takeIf { it.isNotBlank() }
                val display = json.optString("display_name", "")
                val summary = if (display.isNotBlank()) display
                else listOfNotNull(area, city, state, country).joinToString(", ")
                if (summary.isBlank()) null else PlaceInfo(summary, area, city, state, country)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reverse geocode (online) failed: ${e.message}")
            null
        }
    }

    // ---------------------------------------------------------------- voice tool

    /** Result for the `get_current_location` Gemini tool. Never opens a map or any app. */
    suspend fun currentLocationReport(context: Context): JSONObject {
        val app = context.applicationContext
        val out = JSONObject()
        out.put("maps_opened", false)
        out.put("source", "phone GPS/network radios (not IP address; VPN or proxy does not affect it)")

        if (!PermissionHelper.hasLocationPermission(app)) {
            out.put("success", false)
            out.put("message", "Location permission is not granted. Tell the user to allow Location for ARKITAK in the app permissions, then ask again.")
            return out
        }
        if (!isLocationEnabled(app) && RootShell.hasRootAccess()) {
            // Rooted phone: switch Location on silently in the background.
            DeviceControl.apply(app, "location", true)
        }
        if (!isLocationEnabled(app)) {
            out.put("success", false)
            out.put("message", "The phone's Location (GPS) switch is OFF. Tell the user to turn on Location from quick settings, then ask again.")
            return out
        }

        val fix = getFix(app, preferGps = true, budgetMs = 12_000L, allowStale = true)
        if (fix == null) {
            out.put("success", false)
            out.put("message", "No GPS or network location fix is available right now (probably indoors or GPS still starting). Tell the user to move near a window or outdoors and ask again in a few seconds.")
            return out
        }

        out.put("success", true)
        out.put("latitude", fix.latitude)
        out.put("longitude", fix.longitude)
        fix.accuracyMeters?.let { out.put("accuracy_meters", Math.round(it)) }
        out.put("provider", fix.provider)
        out.put("fix_age_seconds", fix.ageSeconds)
        out.put("is_fresh", fix.isFresh)

        val place = reverseGeocode(app, fix.latitude, fix.longitude, allowOnlineFallback = true)
        if (place != null) {
            out.put("address", place.summary)
            place.area?.let { out.put("area", it) }
            place.city?.let { out.put("city", it) }
            place.state?.let { out.put("state", it) }
            place.country?.let { out.put("country", it) }
            out.put(
                "message",
                "Speak the current location from 'address' (area, city, state) in one or two short sentences. Do not open any map."
            )
        } else {
            out.put(
                "message",
                "Address lookup is unavailable, but the GPS coordinates are valid. Tell the user their latitude and longitude briefly and say the street name could not be looked up. Do not open any map."
            )
        }
        if (!fix.isFresh) {
            out.put(
                "freshness_note",
                "This is the last known location from ${fix.ageSeconds} seconds ago, not a new GPS fix. Say so."
            )
        }
        return out
    }
}
