package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class Wireframe4DMapTest {

  @Test
  fun sonicEchoDetectorEstimatesWallDistanceFromReflectionPeak() {
    val sr = 44_100
    val samples = ShortArray((sr * 0.12).toInt())
    // Inject synthetic echo return at 20 ms -> (343 * 0.020) / 2 = 3.43 m
    val echoStart = (sr * 0.020).toInt()
    for (i in 0 until 220) {
      samples[echoStart + i] = (sin(2.0 * PI * 2600.0 * i / sr) * 18_000.0).toInt().toShort()
    }
    val est = WireframeStructureEngine.estimateEchoDistanceFromPcm(samples, sampleRateHz = sr)
    assertNotNull(est)
    val (distM, latencyMs, snr) = est!!
    assertTrue("Expected ~3.43m, got $distM", distM in 3.0..3.9)
    assertTrue("Expected ~20ms, got $latencyMs", latencyMs in 17.5..22.5)
    assertTrue("Expected SNR > 1.35, got $snr", snr > 1.35)
  }

  @Test
  fun wifiWavelengthAttenuationInfersWallWhen5GhzDropsRelativeTo24Ghz() {
    val obs = listOf(
      WifiChannelObservation(ssidLabel = "FarmNet", frequencyMhz = 2437, channel = 6, band = "2.4GHz", rssiDbm = -48, encryption = "WPA2"),
      WifiChannelObservation(ssidLabel = "FarmNet", frequencyMhz = 5180, channel = 36, band = "5GHz", rssiDbm = -68, encryption = "WPA2"),
    )
    val walls = WireframeStructureEngine.inferWifiAttenuationWalls(obs, 0.0, 0.0, 45.0, "Galaxy S6")
    assertEquals(1, walls.size)
    assertEquals(WallProvenance.WIFI_ATTENUATION, walls[0].provenance)
    assertTrue(walls[0].detailNote.contains("5GHz(5.2cm)"))
  }

  @Test
  fun wireframeStore4DTimelineFiltersWallsChronologically() {
    var saved = ""
    val store = WireframeStructureStore(read = { saved }, write = { saved = it; true })
    val w1 = WireframeStructureEngine.buildRoomBoxWalls(0.0, 0.0, 5.0, 4.0, roomLabel = "Room1", timestampMs = 1_000L)
    val w2 = WireframeStructureEngine.buildRoomBoxWalls(6.0, 0.0, 6.0, 5.0, roomLabel = "Barn1", timestampMs = 5_000L)
    store.addWalls(w1, "Added Room1")
    store.addWalls(w2, "Added Barn1")
    assertEquals(8, store.wallsAtTimeFraction(1.0f).size)
    assertEquals(4, store.wallsAtTimeFraction(0.25f).size)
  }
}
