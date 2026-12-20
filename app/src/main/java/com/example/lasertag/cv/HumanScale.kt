package com.example.lasertag.cv

import kotlin.math.tan

/**
 * "Average human" model. A pinhole camera sees an object of real height H at distance d as
 *   fraction_of_image_height = H / (2 * d * tan(vFov / 2))
 * so a detected body box gives a distance, and a GPS distance gives an expected box size.
 * Range, not a point: real people are 1.45-1.95 m tall and boxes are often clipped.
 */
object HumanScale {
    const val AVG_HEIGHT_M = 1.65f      // global adult mean (male ~1.71, female ~1.59)
    const val MIN_HEIGHT_M = 1.20f      // children, crouching
    const val MAX_HEIGHT_M = 2.00f

    private fun k(vFovDeg: Float) = 2f * tan(Math.toRadians(vFovDeg / 2.0).toFloat())

    fun distanceM(boxFrac: Float, vFovDeg: Float, heightM: Float = AVG_HEIGHT_M): Float =
        if (boxFrac < 0.02f) Float.NaN else heightM / (k(vFovDeg) * boxFrac)

    fun expectedBoxFraction(distanceM: Float, vFovDeg: Float): Float =
        (AVG_HEIGHT_M / (k(vFovDeg) * distanceM.coerceAtLeast(1f))).coerceIn(0.03f, 1f)

    /**
     * Does the body size in the image agree with the GPS distance (+/- its error)? Unknown/clipped boxes
     * can't contradict anything, so they pass. Used to veto hit claims, never to create them.
     */
    fun consistent(gpsDistM: Double, gpsErrM: Float, boxFrac: Float, boxComplete: Boolean, vFovDeg: Float): Boolean {
        if (!boxComplete) return true
        val dMin = distanceM(boxFrac, vFovDeg, MIN_HEIGHT_M)
        val dMax = distanceM(boxFrac, vFovDeg, MAX_HEIGHT_M).let { if (it.isNaN()) return true else it }
        // person-height range -> distance range (taller person => farther for the same box)
        val lo = minOf(dMin, dMax)
        val hi = maxOf(dMin, dMax)
        return gpsDistM + gpsErrM >= lo && gpsDistM - gpsErrM <= hi
    }
}
