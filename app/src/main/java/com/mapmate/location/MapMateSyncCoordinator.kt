package com.mapmate.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.mapmate.data.remote.BatteryStatus
import com.mapmate.data.remote.LocationUpdateRequest
import com.mapmate.data.remote.MapMateRepository
import com.mapmate.data.remote.TransportMode
import com.mapmate.telemetry.KMotionStatus
import com.mapmate.telemetry.KTransportMode
import com.mapmate.telemetry.SpeedSmoother
import com.mapmate.telemetry.TransportClassifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class MapMateSyncCoordinator(
    private val context: Context,
    private val repository: MapMateRepository,
) {
    private val appContext = context.applicationContext
    private val locationClient = LocationServices.getFusedLocationProviderClient(appContext)

    // ── Module B: speed smoothing + transport classification ──────────────────
    // One smoother and one classifier per coordinator instance (= per user session).
    // Both are stateful: smoother holds the rolling window, classifier holds hysteresis.
    // reset() is called when GPS is lost so stale samples don't pollute the next fix.
    private val speedSmoother = SpeedSmoother(windowSize = 5)
    private val transportClassifier = TransportClassifier()
    // ─────────────────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    fun startActiveLocationSync(scope: CoroutineScope): Job {
        return scope.launch {
            while (isActive) {
                if (hasFineLocationPermission()) {
                    val cancellationTokenSource = CancellationTokenSource()
                    val location = locationClient
                        .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellationTokenSource.token)
                        .await()

                    if (location != null) {
                        // ── Step 1: smooth the raw GPS speed ─────────────────
                        // location.speed is noisy on a stationary phone (0.3–1.5 m/s
                        // of multipath / fused-provider drift). Run it through the
                        // 5-sample rolling average before any classification.
                        val rawSpeed = if (location.hasSpeed()) location.speed else 0f
                        val smoothedSpeed = speedSmoother.add(rawSpeed)
                        // ─────────────────────────────────────────────────────

                        // publish to the shared holder so refreshFeed can pass coords to the server
                        SelfLocationState.location.value = location.latitude to location.longitude

                        // UC-T4: record good fix timestamp + clear gps-lost flag
                        SelfLocationState.lastGoodFixAtMs = System.currentTimeMillis()
                        SelfLocationState.gpsLost = false

                        // ── Step 2: derive motion status from SMOOTHED speed ──
                        // Previously used raw speed → 0.8 m/s indoor GPS noise
                        // was enough to flip to WALKING. Smoothed speed stays
                        // near 0 when the phone is stationary.
                        SelfLocationState.motionStatus = KMotionStatus.fromSpeed(smoothedSpeed)
                        // ─────────────────────────────────────────────────────

                        // ── Step 3: classify transport mode with hysteresis ───
                        // Previously an inline when() with no confirmation window:
                        // a single noisy reading instantly became the reported mode.
                        // TransportClassifier requires 3 consecutive confirmations
                        // before committing (5 for CAR→WALK), eliminating flicker.
                        val kMode = transportClassifier.classify(smoothedSpeed)
                        val remoteMode = kMode.toRemoteTransportMode()
                        // ─────────────────────────────────────────────────────

                        repository.updateMyLocation(
                            LocationUpdateRequest(
                                lat = location.latitude,
                                lng = location.longitude,
                                accuracyMeters = location.accuracy.toDouble(),
                                speedMps = smoothedSpeed.toDouble(),
                                headingDegrees = if (location.hasBearing()) location.bearing.toDouble() else null,
                                transportMode = remoteMode,
                                isBackground = false,
                            ),
                        )
                    } else {
                        // null fix — check if we've been GPS-dark for > 60s
                        val lastGood = SelfLocationState.lastGoodFixAtMs
                        if (lastGood > 0L &&
                            System.currentTimeMillis() - lastGood > GPS_LOST_THRESHOLD_MS
                        ) {
                            SelfLocationState.gpsLost = true
                            // reset both stateful components so stale window samples
                            // don't corrupt the classification when GPS returns
                            speedSmoother.reset()
                            transportClassifier.reset()
                        }
                    }
                }

                delay(ACTIVE_LOCATION_INTERVAL_MS)
            }
        }
    }

    fun startBatterySync(scope: CoroutineScope): Job {
        return scope.launch {
            while (isActive) {
                val percent = batteryPercent()
                val status = batteryStatus()

                if (percent != null) {
                    // always update the local holder so the self-chip stays accurate
                    SelfLocationState.lastBatteryPercent = percent
                    // SRS-DI-007: skip the firebase write when the user toggled battery sharing off
                    if (SelfLocationState.batterySharingEnabled) {
                        repository.updateBatteryStatus(percent, status)
                    }
                }

                delay(BATTERY_INTERVAL_MS)
            }
        }
    }

    private fun hasFineLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun batteryPercent(): Int? {
        val batteryManager = appContext.getSystemService(BatteryManager::class.java)
        val value = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return value.takeIf { it in 0..100 }
    }

    private fun batteryStatus(): BatteryStatus {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawStatus = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val percent = batteryPercent()

        return when {
            rawStatus == BatteryManager.BATTERY_STATUS_CHARGING -> BatteryStatus.Charging
            rawStatus == BatteryManager.BATTERY_STATUS_FULL -> BatteryStatus.Full
            percent != null && percent <= 15 -> BatteryStatus.Low
            percent != null -> BatteryStatus.Normal
            else -> BatteryStatus.Unknown
        }
    }

    // ── inferTransportMode() removed ─────────────────────────────────────────
    // The old inline function had no hysteresis and its own threshold set that
    // disagreed with TransportClassifier. TransportClassifier.classify() now
    // handles all transport classification in real mode, matching demo mode.
    // ─────────────────────────────────────────────────────────────────────────

    private companion object {
        const val ACTIVE_LOCATION_INTERVAL_MS = 3_000L
        const val BATTERY_INTERVAL_MS = 120_000L
        // UC-T4: flag gps-lost after 60s without a successful fix
        const val GPS_LOST_THRESHOLD_MS = 60_000L
    }
}

// ── KTransportMode → remote TransportMode mapping ────────────────────────────
// Kept as a private extension so the mapping is co-located with the coordinator
// that uses it, without polluting the telemetry package.
private fun KTransportMode.toRemoteTransportMode(): TransportMode = when (this) {
    KTransportMode.WALK    -> TransportMode.Walk
    KTransportMode.BIKE    -> TransportMode.Bike
    KTransportMode.CAR     -> TransportMode.Car
    KTransportMode.SHIP    -> TransportMode.Ship
    KTransportMode.UNKNOWN -> TransportMode.Unknown
}
