package com.kaios.runner.services

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LocationService(private val context: Context) {

    private val TAG = "LocationService"
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
    }

    /**
     * Returns the last known location if available, otherwise null.
     */
    fun getLastLocation(): Location? {
        if (!hasPermission() || locationManager == null) return null
        return try {
            val gps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val network = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            gps ?: network
        } catch (e: SecurityException) {
            null
        }
    }

    /**
     * Actively requests a fresh location fix from the best available provider.
     * Blocks the calling thread for up to [timeoutMs] milliseconds.
     * Falls back to [getLastLocation] if the active request times out.
     */
    fun requestCurrentLocation(timeoutMs: Long = 5000L): Location? {
        if (!hasPermission() || locationManager == null) return null

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Location?>(null)

        // Pick best enabled provider
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            else -> null
        }

        if (provider == null) {
            Log.w(TAG, "No location provider enabled")
            return getLastLocation()
        }

        // Held outside the try so it can be unregistered on every exit path, not just the
        // one where a fix actually arrives. Previously a timeout or a disabled provider left
        // the listener registered against the main looper for the life of the process.
        var singleUpdateListener: LocationListener? = null
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                // API 30+: use getCurrentLocation
                locationManager.getCurrentLocation(
                    provider,
                    null, // CancellationSignal
                    context.mainExecutor
                ) { location ->
                    resultRef.set(location)
                    latch.countDown()
                }
            } else {
                // API 26-29: use requestSingleUpdate
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        resultRef.set(location)
                        latch.countDown()
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {
                        latch.countDown()
                    }
                }
                singleUpdateListener = listener
                locationManager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }

            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: SecurityException) {
            Log.e(TAG, "Location permission denied", e)
        } catch (e: Exception) {
            Log.e(TAG, "requestCurrentLocation failed", e)
        } finally {
            singleUpdateListener?.let {
                runCatching { locationManager?.removeUpdates(it) }
            }
        }

        return resultRef.get() ?: getLastLocation()
    }
}
