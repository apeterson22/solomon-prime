package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingRequest
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.RangingResultCallback
import android.net.wifi.rtt.WifiRttManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import java.util.Locale

class AndroidWifiRttBackend(context: Context) : WifiRttBackend {
  private val appContext = context.applicationContext
  private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  private val candidates = mutableMapOf<String, ScanResult>()

  override fun unavailableReason(): WifiRttStatus? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
      !appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
    ) return WifiRttStatus.UNSUPPORTED
    val fine = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
      PackageManager.PERMISSION_GRANTED
    val nearby = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES) ==
      PackageManager.PERMISSION_GRANTED
    if (!fine || !nearby) return WifiRttStatus.PERMISSION_REQUIRED
    val location = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    if (location == null || !LocationManagerCompat.isLocationEnabled(location)) return WifiRttStatus.LOCATION_DISABLED
    return if (rttManager()?.isAvailable == true) null else WifiRttStatus.UNAVAILABLE
  }

  @SuppressLint("MissingPermission")
  @Suppress("DEPRECATION")
  override fun discover(): List<WifiRttCandidate> {
    clear()
    if (unavailableReason() != null) return emptyList()
    return try {
      wifi?.scanResults.orEmpty()
        .filter { it.is80211mcResponder && isFresh(it) && !it.BSSID.isNullOrBlank() }
        .distinctBy { it.BSSID }
        .sortedByDescending { it.level }
        .take(24)
        .map { result ->
          val id = result.BSSID
          candidates[id] = result
          val name = result.SSID.orEmpty().trim().take(30).ifEmpty { "<hidden>" }
          WifiRttCandidate(id, "$name | ${result.frequency} MHz | …${id.takeLast(5).uppercase(Locale.US)}")
        }
    } catch (_: SecurityException) {
      clear()
      emptyList()
    }
  }

  @SuppressLint("MissingPermission")
  override fun range(id: String, onResult: (WifiRttOutcome) -> Unit): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || unavailableReason() != null) return false
    val ap = candidates[id]?.takeIf { isFresh(it) } ?: return false
    val manager = rttManager() ?: return false
    return try {
      val request = RangingRequest.Builder().addAccessPoint(ap).build()
      manager.startRanging(request, ContextCompat.getMainExecutor(appContext), object : RangingResultCallback() {
        override fun onRangingFailure(code: Int) = onResult(WifiRttOutcome.Failure)

        override fun onRangingResults(results: List<RangingResult>) {
          val result = results.singleOrNull { it.macAddress?.toString()?.equals(id, ignoreCase = true) == true }
          val measurement = result?.let { toMeasurement(it) }
          onResult(if (measurement == null) WifiRttOutcome.Failure else WifiRttOutcome.Success(measurement))
        }
      })
      true
    } catch (_: RuntimeException) {
      false
    }
  }

  override fun clear() {
    candidates.clear()
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun rttManager(): WifiRttManager? =
    appContext.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as? WifiRttManager

  private fun isFresh(result: ScanResult): Boolean {
    val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000
    return result.timestamp > 0 && nowUs - result.timestamp in 0..120_000_000L
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun toMeasurement(result: RangingResult): WifiRttMeasurement? {
    if (result.status != RangingResult.STATUS_SUCCESS) return null
    if (SystemClock.elapsedRealtime() - result.rangingTimestampMillis !in 0..30_000L) return null
    val distance = result.distanceMm
    val deviation = result.distanceStdDevMm
    val successful = result.numSuccessfulMeasurements
    val attempted = result.numAttemptedMeasurements
    if (distance < 0 || deviation < 0 || successful <= 0 || attempted < successful) return null
    return WifiRttMeasurement(distance / 1000.0, deviation / 1000.0, successful, attempted)
  }
}
