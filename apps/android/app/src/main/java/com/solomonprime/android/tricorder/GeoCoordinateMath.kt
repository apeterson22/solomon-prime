package com.solomonprime.android.tricorder

import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM geographic math for wide-area SolomonPrime mesh & barn/farm map sync
 * (accurate from indoor room scale up to multi-mile Tailscale/VPN mesh nodes).
 */
object GeoCoordinateMath {
  private const val EARTH_RADIUS_METERS = 6_371_000.0
  private const val METERS_PER_MILE = 1_609.344
  private const val FEET_PER_METER = 3.28084

  fun isValidCoordinate(lat: Double?, lon: Double?): Boolean =
    lat != null && lon != null &&
      lat.isFinite() && lon.isFinite() &&
      lat in -90.0..90.0 && lon in -180.0..180.0

  fun haversineDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val rLat1 = Math.toRadians(lat1)
    val rLat2 = Math.toRadians(lat2)
    val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
      cos(rLat1) * cos(rLat2) * sin(dLon / 2.0) * sin(dLon / 2.0)
    val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    return EARTH_RADIUS_METERS * c
  }

  fun initialBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val rLat1 = Math.toRadians(lat1)
    val rLat2 = Math.toRadians(lat2)
    val dLon = Math.toRadians(lon2 - lon1)
    val y = sin(dLon) * cos(rLat2)
    val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
    return ((atan2(y, x) * 180.0 / PI) + 360.0) % 360.0
  }

  fun cardinalDirection(bearingDeg: Double): String {
    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val idx = (((bearingDeg % 360.0) + 360.0) % 360.0 / 45.0 + 0.5).toInt() % 8
    return dirs[idx]
  }

  fun relativeEastNorthMeters(
    originLat: Double,
    originLon: Double,
    targetLat: Double,
    targetLon: Double,
  ): Pair<Double, Double> {
    val meanLatRad = Math.toRadians((originLat + targetLat) / 2.0)
    val northM = Math.toRadians(targetLat - originLat) * EARTH_RADIUS_METERS
    val eastM = Math.toRadians(targetLon - originLon) * EARTH_RADIUS_METERS * cos(meanLatRad)
    return eastM to northM
  }

  fun formatDistance(meters: Double): String {
    if (!meters.isFinite() || meters < 0.0) return "--"
    return if (meters < 400.0) {
      val ft = meters * FEET_PER_METER
      String.format(Locale.US, "%.0f ft (%.1f m)", ft, meters)
    } else {
      val miles = meters / METERS_PER_MILE
      val km = meters / 1000.0
      String.format(Locale.US, "%.2f mi (%.2f km)", miles, km)
    }
  }
}
