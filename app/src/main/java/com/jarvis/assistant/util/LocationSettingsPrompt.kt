package com.jarvis.assistant.util

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority

/**
 * Same pop-up Google Maps shows: "For a better experience, turn on device location" with one
 * button that switches Location on. Falls back to the normal location settings page when Google
 * Play services is not available.
 */
object LocationSettingsPrompt {

    fun ensureLocationOn(activity: Activity, launcher: ActivityResultLauncher<IntentSenderRequest>) {
        if (DeviceLocation.isLocationEnabled(activity)) return
        try {
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 10_000L).build()
            val settings = LocationSettingsRequest.Builder()
                .addLocationRequest(request)
                .setAlwaysShow(true)
                .build()
            LocationServices.getSettingsClient(activity).checkLocationSettings(settings)
                .addOnFailureListener { e ->
                    if (e is ResolvableApiException) {
                        try {
                            launcher.launch(IntentSenderRequest.Builder(e.resolution).build())
                        } catch (_: Exception) {
                            openLocationSettings(activity)
                        }
                    } else {
                        openLocationSettings(activity)
                    }
                }
        } catch (_: Exception) {
            openLocationSettings(activity)
        }
    }

    private fun openLocationSettings(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LocationSettingsPrompt", e) }
    }
}
