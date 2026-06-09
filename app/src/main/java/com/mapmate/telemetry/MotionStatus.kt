package com.mapmate.telemetry

enum class KMotionStatus {
    STILL,
    WALKING,
    MOVING;

    companion object {
        fun fromSpeed(speedMps: Float): KMotionStatus = when {
            // Raised from 0.5 → 1.0 m/s.
            // Real-world GPS on a stationary phone (especially indoors) drifts
            // between 0.3–0.9 m/s due to multipath and fused-provider noise.
            // The old 0.5 threshold meant a sitting phone was routinely classified
            // as WALKING. 1.0 m/s is still well below a slow walking pace (~1.4 m/s)
            // so genuine walking is unaffected.
            speedMps < 1.0f -> STILL
            speedMps < 2.5f -> WALKING
            else            -> MOVING
        }
    }
}
