package com.solomonprime.android.tricorder

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GeoCoordinateAndMapSyncTest {

  @Test
  fun haversineBearingAndDistanceFormattingCoverRoomBarnAndMultiMileScale() {
    // ~111 m north (barn distance)
    val barnDist = GeoCoordinateMath.haversineDistanceMeters(36.0000, -86.0000, 36.0010, -86.0000)
    assertTrue("Expected ~111m, got $barnDist", barnDist in 105.0..118.0)
    assertEquals("N", GeoCoordinateMath.cardinalDirection(GeoCoordinateMath.initialBearingDegrees(36.0, -86.0, 36.001, -86.0)))
    assertTrue(GeoCoordinateMath.formatDistance(barnDist).contains("ft"))

    // ~5 miles east (wide-area VPN/farm mesh scale)
    val multiMile = GeoCoordinateMath.haversineDistanceMeters(36.0000, -86.0000, 36.0000, -85.9100)
    assertTrue("Expected > 7500m (~5 mi), got $multiMile", multiMile > 7500.0)
    assertEquals("E", GeoCoordinateMath.cardinalDirection(GeoCoordinateMath.initialBearingDegrees(36.0, -86.0, 36.0, -85.91)))
    assertTrue(GeoCoordinateMath.formatDistance(multiMile).contains("mi"))
  }

  @Test
  fun wideAreaGpsMapSyncPushesNodeGpsAndPullsRemoteBarnDevices() = runTest {
    val server = MockWebServer()
    server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
    server.enqueue(
      MockResponse().setResponseCode(200).setBody(
        """{
          "results": [
            {
              "device_id": "barn-north-tablet",
              "display_name": "North Barn Kiosk Tablet",
              "device_type": "PHONE_NODE",
              "location_label": "North Barn",
              "floor_or_zone": "Equipment Bay",
              "discovered_by": "Barn Tablet",
              "tagged_by": "Owner",
              "rf_metadata": {"gps_lat": 36.0123, "gps_lon": -86.0456, "gps_accuracy_m": 6.5}
            }
          ]
        }""",
      ),
    )
    server.start()
    try {
      var persisted = ""
      val store = DeviceKnowledgeBrainStore(read = { persisted }, write = { persisted = it; true })
      val pulled = store.syncNodeGpsAndPullMap(
        nodeLabel = "Flip 5",
        nodeFingerprint = "node:flip5",
        locationLabel = "Field Truck",
        latitude = 36.0000,
        longitude = -86.0000,
        altitudeMeters = 180.0,
        accuracyMeters = 8.0f,
        controllerBaseUrl = server.url("").toString().trimEnd('/'),
        bearerToken = "test-scoped-token",
      )
      assertEquals(1, pulled)
      val barn = store.state.value.records.firstOrNull { it.deviceId == "barn-north-tablet" }
      assertTrue(barn != null)
      assertEquals(36.0123, barn!!.gpsLatitude!!, 0.0001)
      assertEquals(-86.0456, barn.gpsLongitude!!, 0.0001)
      assertEquals(KnowledgeSyncState.SYNCED, barn.syncState)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun manifestSupportsBarnTabletsWithoutCellularOrGpsLockout() {
    val manifest = File("src/main/AndroidManifest.xml").readText()
    assertTrue(manifest.contains("android:largeScreens=\"true\""))
    assertTrue(manifest.contains("android:xlargeScreens=\"true\""))
    assertTrue(manifest.contains("""android:name="android.hardware.location.gps" android:required="false""""))
    assertTrue(manifest.contains("""android:name="android.hardware.telephony" android:required="false""""))
  }
}
