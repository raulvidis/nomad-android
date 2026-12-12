package com.nomad.android.util

import android.annotation.SuppressLint
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.nomad.android.data.local.entity.LocationSnapshotEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit

interface LocationSnapshotDb {
    suspend fun saveSnapshot(snapshot: LocationSnapshotEntity)
}

class LocationTrackerService(
    private val context: Application,
    private val snapshotDb: LocationSnapshotDb? = null
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _currentLocation = MutableStateFlow<Location?>(null)
    val currentLocation: StateFlow<Location?> = _currentLocation.asStateFlow()

    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()

    @Volatile
    var activeRouteId: String? = null

    private var fusedClient: FusedLocationProviderClient? = null
    private var useFallback = false
    private var fallbackLocationManager: LocationManager? = null
    private var fallbackListener: LocationListener? = null

    // One-shot timeout plumbing: the one-shot listeners registered in
    // requestSingleUpdate / requestFallbackSingleUpdate unregister themselves
    // only when a location fix arrives. If no fix ever arrives (indoors,
    // location off, missing provider), the callback lives forever. A 20-second
    // timeout forces cleanup so the listener doesn't leak until process death.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var oneShotPlayServicesCallback: LocationCallback? = null
    private var oneShotFallbackListener: LocationListener? = null
    private var oneShotPlayServicesTimeout: Runnable? = null
    private var oneShotFallbackTimeout: Runnable? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { location ->
                _currentLocation.value = location
                if (_isTracking.value) {
                    saveSnapshot(location, isTracking = true)
                }
            }
        }
    }

    init {
        fallbackLocationManager =
            context.getSystemService(android.content.Context.LOCATION_SERVICE) as? LocationManager
        try {
            val available = GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
            if (available) {
                fusedClient = LocationServices.getFusedLocationProviderClient(context)
            } else {
                useFallback = true
            }
        } catch (e: Exception) {
            useFallback = true
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun switchToFallback() {
        useFallback = true
        if (_isTracking.value) startFallbackTracking()
    }

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (_isTracking.value) return
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission not granted; not tracking")
            return
        }
        _isTracking.value = true
        try {
            if (!useFallback && fusedClient != null) {
                val request = LocationRequest.Builder(
                    Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                    TimeUnit.SECONDS.toMillis(60)
                ).build()

                fusedClient!!.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Play Services updates failed; using LocationManager", e)
                        switchToFallback()
                    }
            } else {
                startFallbackTracking()
            }
            if (_isTracking.value) {
                try {
                    LocationForegroundService.start(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start foreground service; continuing tracking", e)
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Location permission revoked", e)
            stopTracking()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start tracking", e)
            stopTracking()
        }
    }

    fun stopTracking() {
        _isTracking.value = false
        try {
            LocationForegroundService.stop(context)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop foreground service", e)
        }
        fusedClient?.removeLocationUpdates(locationCallback)
        stopFallbackTracking()
    }

    @SuppressLint("MissingPermission")
    fun requestSingleUpdate() {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission not granted; ignoring single update")
            return
        }
        // Clean up any previous one-shot so repeated calls don't leak.
        cancelOneShots()
        if (!useFallback) {
            fusedClient?.let { client ->
                val request = LocationRequest.Builder(
                    Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                    TimeUnit.SECONDS.toMillis(10)
                ).setMaxUpdates(1).build()

                val callback = object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        result.lastLocation?.let { location ->
                            _currentLocation.value = location
                        }
                        client.removeLocationUpdates(this)
                        oneShotPlayServicesTimeout?.let { mainHandler.removeCallbacks(it) }
                        oneShotPlayServicesTimeout = null
                        if (oneShotPlayServicesCallback === this) oneShotPlayServicesCallback = null
                    }
                }
                oneShotPlayServicesCallback = callback
                try {
                    client.requestLocationUpdates(request, callback, Looper.getMainLooper())
                        .addOnFailureListener {
                            oneShotPlayServicesCallback = null
                            useFallback = true
                            requestFallbackSingleUpdate()
                        }
                } catch (e: SecurityException) {
                    Log.w(TAG, "Single update denied", e)
                    oneShotPlayServicesCallback = null
                    return
                }

                // Force-unregister if no fix arrives within 20 seconds.
                val timeout = Runnable {
                    if (oneShotPlayServicesCallback === callback) {
                        client.removeLocationUpdates(callback)
                        oneShotPlayServicesCallback = null
                    }
                    oneShotPlayServicesTimeout = null
                }
                oneShotPlayServicesTimeout = timeout
                mainHandler.postDelayed(timeout, TimeUnit.SECONDS.toMillis(20))
            }
        } else {
            requestFallbackSingleUpdate()
        }
    }

    private fun cancelOneShots() {
        oneShotPlayServicesTimeout?.let { mainHandler.removeCallbacks(it) }
        oneShotPlayServicesTimeout = null
        oneShotPlayServicesCallback?.let { fusedClient?.removeLocationUpdates(it) }
        oneShotPlayServicesCallback = null
        oneShotFallbackTimeout?.let { mainHandler.removeCallbacks(it) }
        oneShotFallbackTimeout = null
        oneShotFallbackListener?.let { fallbackLocationManager?.removeUpdates(it) }
        oneShotFallbackListener = null
    }

    private fun saveSnapshot(location: Location, isTracking: Boolean) {
        val snapshot = LocationSnapshotEntity(
            id = UUID.randomUUID().toString(),
            latitude = location.latitude,
            longitude = location.longitude,
            altitude = location.altitude,
            accuracy = location.accuracy,
            timestamp = System.currentTimeMillis(),
            isTracking = isTracking,
            routeId = activeRouteId
        )
        snapshotDb?.let { db ->
            scope.launch(Dispatchers.IO) {
                try {
                    db.saveSnapshot(snapshot)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("LocationTracker", "Failed to save location snapshot", e)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFallbackTracking() {
        fallbackLocationManager?.let { lm ->
            val provider = when {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                    LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                    LocationManager.NETWORK_PROVIDER
                else -> return
            }

            val listener = LocationListener { location ->
                _currentLocation.value = location
                if (_isTracking.value) {
                    saveSnapshot(location, isTracking = true)
                }
            }
            fallbackListener = listener

            try {
                lm.requestLocationUpdates(
                    provider,
                    60_000L,
                    0f,
                    listener,
                    Looper.getMainLooper()
                )
            } catch (e: SecurityException) {
                Log.w(TAG, "Fallback location permission denied", e)
                stopTracking()
            } catch (e: Exception) {
                Log.w(TAG, "Fallback location updates request failed", e)
            }
        }
    }

    private fun stopFallbackTracking() {
        fallbackListener?.let { listener ->
            fallbackLocationManager?.removeUpdates(listener)
            fallbackListener = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestFallbackSingleUpdate() {
        fallbackLocationManager?.let { lm ->
            val provider = when {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                    LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                    LocationManager.NETWORK_PROVIDER
                else -> return
            }
            try {
                // Request a genuine fresh fix via a one-shot listener rather than
                // returning getLastKnownLocation(), which may be minutes or hours
                // stale. The listener publishes the first received location to
                // _currentLocation and unregisters itself immediately, mirroring
                // the Play Services single-update path.
                val oneShot = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        _currentLocation.value = location
                        lm.removeUpdates(this)
                        if (oneShotFallbackListener === this) oneShotFallbackListener = null
                        oneShotFallbackTimeout?.let { mainHandler.removeCallbacks(it) }
                        oneShotFallbackTimeout = null
                    }
                }
                oneShotFallbackListener = oneShot
                lm.requestLocationUpdates(
                    provider,
                    0L,
                    0f,
                    oneShot,
                    Looper.getMainLooper()
                )
                // Force-unregister if no fix arrives within 20 seconds.
                // Without this, the listener leaks until process death.
                val timeout = Runnable {
                    if (oneShotFallbackListener === oneShot) {
                        lm.removeUpdates(oneShot)
                        oneShotFallbackListener = null
                    }
                    oneShotFallbackTimeout = null
                }
                oneShotFallbackTimeout = timeout
                mainHandler.postDelayed(timeout, TimeUnit.SECONDS.toMillis(20))
            } catch (e: Exception) {
                Log.w(TAG, "Fallback single location request failed", e)
            }
        }
    }

    /**
     * Cancel the internal CoroutineScope. Call during DI teardown or tests
     * to prevent leaked coroutines from outliving the tracker.
     */
    fun destroy() {
        scope.cancel()
        stopTracking()
        // Clean up any pending one-shot timeouts and force-unregister leaked
        // callbacks so they don't outlive the tracker.
        cancelOneShots()
    }

    companion object {
        private const val TAG = "LocationTracker"
    }
}
