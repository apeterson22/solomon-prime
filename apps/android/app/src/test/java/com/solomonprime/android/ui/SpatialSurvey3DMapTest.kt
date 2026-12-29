package com.solomonprime.android.ui

import com.solomonprime.android.tricorder.BleBeaconObservation
import com.solomonprime.android.tricorder.EmSpectrumSnapshot
import com.solomonprime.android.tricorder.ManualReference
import com.solomonprime.android.tricorder.TricorderLiveTelemetry
import com.solomonprime.android.tricorder.WifiChannelObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialSurvey3DMapTest {
  @Test
  fun classifiesCustomIconsPerDeviceType() {
    assertEquals(DeviceIconType.PHONE_NODE, Spatial3DMath.classifyDeviceType("Samsung Galaxy Flip5", "phone"))
    assertEquals(DeviceIconType.BIOMETRIC_RING, Spatial3DMath.classifyDeviceType("RWFit Smart Ring", "wearable"))
    assertEquals(DeviceIconType.TV_DISPLAY, Spatial3DMath.classifyDeviceType("Hisense 43R6+ Roku TV"))
    assertEquals(DeviceIconType.AUDIO_SPEAKER, Spatial3DMath.classifyDeviceType("Living Room Soundbar"))
    assertEquals(DeviceIconType.WIFI_ROUTER, Spatial3DMath.classifyDeviceType("HomeMesh-5G", "wifi"))
    assertEquals(DeviceIconType.CONTROLLER_SERVER, Spatial3DMath.classifyDeviceType("SolomonPrime Controller"))
    assertEquals(DeviceIconType.IOT_BEACON, Spatial3DMath.classifyDeviceType("Unknown Tile 9F"))
  }

  @Test
  fun projectsElevationUpwardOnScreenIn3DMode() {
    val floor = Spatial3DMath.project3D(0.0, 0.0, 0.0, yawDeg = 30f, pitchDeg = 38f, zoom = 1f, centerX = 200f, centerY = 200f, pixelsPerMeter = 20f)
    val elevated = Spatial3DMath.project3D(0.0, 0.0, 3.0, yawDeg = 30f, pitchDeg = 38f, zoom = 1f, centerX = 200f, centerY = 200f, pixelsPerMeter = 20f)
    assertTrue("Positive Z elevation should render higher (smaller screen Y) in 3D view", elevated.sy < floor.sy)
  }

  @Test
  fun separatesCalibratedAnchorsFromUnlocatedPerimeterSignals() {
    val telemetry =
      TricorderLiveTelemetry(
        relativeAltitudeMeters = 1.2f,
        emSpectrum = EmSpectrumSnapshot(
          wifiObservations = listOf(WifiChannelObservation("Home-5G", 5180, 36, "5GHz", -54, "WPA3")),
          bleObservations = listOf(
            BleBeaconObservation("RWFit Ring", -60, "BLE", category = "wearable"),
            BleBeaconObservation("Hisense Roku TV", -68, "BLE", category = "display"),
          ),
        ),
      )
    val anchors = listOf(ManualReference("Desk Anchor", 2.0, 1.5, 0.8, 0.25))
    val nodes = Spatial3DMath.buildMapNodes(telemetry, anchors, emptyList(), null)

    val calibrated = nodes.filter { it.isCalibratedCoordinate }
    val unlocated = nodes.filter { !it.isCalibratedCoordinate }
    assertEquals(2, calibrated.size) // local phone + 1 manual anchor
    assertEquals(3, unlocated.size) // 1 Wi-Fi + 2 BLE on outer dashed ring
    assertTrue(unlocated.any { it.iconType == DeviceIconType.WIFI_ROUTER })
    assertTrue(unlocated.any { it.iconType == DeviceIconType.BIOMETRIC_RING })
    assertTrue(unlocated.any { it.iconType == DeviceIconType.TV_DISPLAY })
    assertFalse(unlocated.any { it.isCalibratedCoordinate })
  }
}
