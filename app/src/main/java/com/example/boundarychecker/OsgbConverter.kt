package com.example.boundarychecker

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Converts GPS (WGS84) latitude/longitude to an Ordnance Survey National Grid
 * (OSGB36 / British National Grid) easting and northing.
 *
 * The council's iShare map expects EPSG:27700 metres, not lat/lon, in its
 * starteasting/startnorthing parameters, so the Council Map button has to
 * convert the crosshair or tapped point before building the URL.
 *
 * Two steps, both pure Kotlin:
 *  1. Helmert 7-parameter datum shift WGS84 -> Airy 1830 / OSGB36.
 *  2. Transverse Mercator projection onto the National Grid.
 *
 * A 7-parameter shift is accurate to roughly 5 m in Great Britain; the
 * centimetre-accurate OSTN15 grid is intentionally not bundled.
 */
object OsgbConverter {

    private const val WGS84_A = 6378137.0
    private const val WGS84_B = 6356752.314245
    private const val AIRY_A = 6377563.396
    private const val AIRY_B = 6356256.909

    // National Grid projection constants (OSGB36).
    private const val F0 = 0.9996012717
    private val LAT0 = Math.toRadians(49.0)
    private val LON0 = Math.toRadians(-2.0)
    private const val E0 = 400000.0
    private const val N0 = -100000.0

    // Helmert WGS84 -> OSGB36 (EPSG:1314), position-vector convention.
    private const val TX = -446.448
    private const val TY = 125.157
    private const val TZ = -542.060
    private const val SCALE = 20.4894e-6
    private val RX = Math.toRadians(-0.1502 / 3600.0)
    private val RY = Math.toRadians(-0.2470 / 3600.0)
    private val RZ = Math.toRadians(-0.8421 / 3600.0)

    /** Returns integer National Grid (easting, northing) metres for a WGS84 point. */
    fun latLonToOsgb(lat: Double, lon: Double): Pair<Int, Int> {
        val phi = Math.toRadians(lat)
        val lambda = Math.toRadians(lon)
        val sinPhi = sin(phi)
        val cosPhi = cos(phi)
        val e2Wgs84 = eccentricitySquared(WGS84_A, WGS84_B)
        val nu = WGS84_A / sqrt(1.0 - e2Wgs84 * sinPhi * sinPhi)

        // Geodetic -> Earth-centred cartesian on WGS84.
        val x = nu * cosPhi * cos(lambda)
        val y = nu * cosPhi * sin(lambda)
        val z = nu * (1.0 - e2Wgs84) * sinPhi

        // Helmert shift onto the Airy 1830 ellipsoid (OSGB36).
        val k = 1.0 + SCALE
        val x2 = TX + x * k - y * RZ + z * RY
        val y2 = TY + x * RZ + y * k - z * RX
        val z2 = TZ - x * RY + y * RX + z * k

        // Cartesian -> geodetic on Airy 1830.
        val e2Airy = eccentricitySquared(AIRY_A, AIRY_B)
        val p = hypot(x2, y2)
        var phi2 = atan2(z2, p * (1.0 - e2Airy))
        repeat(8) {
            val sinPhi2 = sin(phi2)
            val nu2 = AIRY_A / sqrt(1.0 - e2Airy * sinPhi2 * sinPhi2)
            phi2 = atan2(z2 + e2Airy * nu2 * sinPhi2, p)
        }
        val lambda2 = atan2(y2, x2)

        // Transverse Mercator (National Grid).
        val sinPhi2 = sin(phi2)
        val cosPhi2 = cos(phi2)
        val tanPhi2 = tan(phi2)
        val n = (AIRY_A - AIRY_B) / (AIRY_A + AIRY_B)
        val nu3 = AIRY_A * F0 / sqrt(1.0 - e2Airy * sinPhi2 * sinPhi2)
        val rho = AIRY_A * F0 * (1.0 - e2Airy) /
            (1.0 - e2Airy * sinPhi2 * sinPhi2).pow(1.5)
        val eta2 = nu3 / rho - 1.0
        val dPhi = phi2 - LAT0
        val dLambda = lambda2 - LON0

        val meridionalArc = AIRY_B * F0 * (
            (1.0 + n + 1.25 * n.pow(2.0) + 1.25 * n.pow(3.0)) * dPhi -
                (3.0 * n + 3.0 * n.pow(2.0) + 2.625 * n.pow(3.0)) *
                sin(dPhi) * cos(phi2 + LAT0) +
                (1.875 * n.pow(2.0) + 1.875 * n.pow(3.0)) *
                sin(2.0 * dPhi) * cos(2.0 * (phi2 + LAT0)) -
                35.0 / 24.0 * n.pow(3.0) * sin(3.0 * dPhi) * cos(3.0 * (phi2 + LAT0))
            )
        val i = meridionalArc + N0
        val ii = nu3 / 2.0 * sinPhi2 * cosPhi2
        val iii = nu3 / 24.0 * sinPhi2 * cosPhi2.pow(3.0) *
            (5.0 - tanPhi2 * tanPhi2 + 9.0 * eta2)
        val iiiA = nu3 / 720.0 * sinPhi2 * cosPhi2.pow(5.0) *
            (61.0 - 58.0 * tanPhi2 * tanPhi2 + tanPhi2.pow(4.0))
        val iv = nu3 * cosPhi2
        val v = nu3 / 6.0 * cosPhi2.pow(3.0) * (nu3 / rho - tanPhi2 * tanPhi2)
        val vi = nu3 / 120.0 * cosPhi2.pow(5.0) *
            (5.0 - 18.0 * tanPhi2 * tanPhi2 + tanPhi2.pow(4.0) +
                14.0 * eta2 - 58.0 * tanPhi2 * tanPhi2 * eta2)

        val easting = E0 + iv * dLambda + v * dLambda.pow(3.0) + vi * dLambda.pow(5.0)
        val northing = i + ii * dLambda.pow(2.0) +
            iii * dLambda.pow(4.0) + iiiA * dLambda.pow(6.0)
        return easting.roundToInt() to northing.roundToInt()
    }

    private fun eccentricitySquared(a: Double, b: Double): Double =
        (a * a - b * b) / (a * a)
}
