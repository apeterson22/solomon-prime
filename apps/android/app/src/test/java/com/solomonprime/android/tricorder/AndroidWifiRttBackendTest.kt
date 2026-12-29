package com.solomonprime.android.tricorder

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.MacAddress
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.WifiRttManager
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.RangingResultBuilder
import org.robolectric.shadows.ShadowScanResult
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidWifiRttBackendTest {
  private val address = "02:00:00:00:00:01"
  private lateinit var context: Application
  private lateinit var wifi: WifiManager
  private lateinit var rtt: WifiRttManager
  private lateinit var backend: AndroidWifiRttBackend

  @Before
  fun setup() {
    context = RuntimeEnvironment.getApplication()
    shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_RTT, true)
    shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.NEARBY_WIFI_DEVICES)
    shadowOf(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).setLocationEnabled(true)
    wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
    rtt = context.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as WifiRttManager
    backend = AndroidWifiRttBackend(context)
    ShadowSystemClock.advanceBy(Duration.ofSeconds(130))
  }

  @Test
  fun discoveryFiltersStaleAndNonRespondersAndClearsOnStop() {
    val fresh = scan(address, true, SystemClock.elapsedRealtimeNanos() / 1000)
    val stale = scan("02:00:00:00:00:02", true, 1)
    val ordinary = scan("02:00:00:00:00:03", false, SystemClock.elapsedRealtimeNanos() / 1000)
    shadowOf(wifi).setScanResults(listOf(fresh, stale, ordinary))
    val candidates = backend.discover()
    assertEquals(listOf(address), candidates.map { it.id })
    backend.clear()
    assertFalse(backend.range(address) { })
  }

  @Test
  fun rangesOnlyMatchingFreshSuccessfulResults() {
    shadowOf(wifi).setScanResults(listOf(scan(address, true, SystemClock.elapsedRealtimeNanos() / 1000)))
    assertEquals(1, backend.discover().size)
    val good = RangingResultBuilder(RangingResult.STATUS_SUCCESS, MacAddress.fromString(address), SystemClock.elapsedRealtime(), 2450)
      .setDistanceStandardDeviation(250)
      .setNumAttemptedMeasurements(6)
      .setNumSuccessfulMeasurements(5)
      .build()
    shadowOf(rtt).setRangeResults(listOf(good))
    var outcome: WifiRttOutcome? = null
    assertTrue(backend.range(address) { outcome = it })
    shadowOf(Looper.getMainLooper()).idle()
    val measurement = (outcome as WifiRttOutcome.Success).measurement
    assertEquals(2.45, measurement.distanceMeters, 0.001)
    assertEquals(0.25, measurement.standardDeviationMeters, 0.001)
    assertEquals(5, measurement.successfulMeasurements)
    val wrong = RangingResultBuilder(RangingResult.STATUS_SUCCESS, MacAddress.fromString("02:00:00:00:00:09"), SystemClock.elapsedRealtime(), 2450)
      .setNumAttemptedMeasurements(1)
      .setNumSuccessfulMeasurements(1)
      .build()
    shadowOf(rtt).setRangeResults(listOf(wrong))
    assertTrue(backend.range(address) { outcome = it })
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(WifiRttOutcome.Failure, outcome)
    ShadowSystemClock.advanceBy(Duration.ofSeconds(121))
    assertFalse(backend.range(address) { })
  }

  @Suppress("DEPRECATION")
  private fun scan(bssid: String, responder: Boolean, timestamp: Long): ScanResult =
    ShadowScanResult.newInstance("example", bssid, "[WPA2]", -55, 5180, responder).apply {
      this.timestamp = timestamp
    }
}
