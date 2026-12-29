package com.solomonprime.android.tricorder

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraAcousticAndMeshTriangulationTest {
  @Test
  fun convertsRfFrequenciesToAccurateWavelengthsCm() {
    val wl24 = CameraAndAcousticAnalyzer.rfFrequencyMhzToWavelengthCm(2412)!!
    val wl5 = CameraAndAcousticAnalyzer.rfFrequencyMhzToWavelengthCm(5180)!!
    assertEquals(12.43f, wl24, 0.1f)
    assertEquals(5.79f, wl5, 0.1f)
  }

  @Test
  fun detectsSyntheticAcousticToneFrequencyAndWavelength() {
    val sampleRate = 16_000
    val targetHz = 1000.0
    val pcm = ShortArray(512) { i ->
      (sin(2.0 * PI * targetHz * i / sampleRate) * 20_000.0).roundToInt().toShort()
    }
    val sample = CameraAndAcousticAnalyzer.analyzeAcousticPcm(pcm, sampleRate)
    assertEquals(1000f, sample.dominantFreqHz, 30f)
    assertNotNull(sample.wavelengthMeters)
    assertEquals(0.343f, sample.wavelengthMeters!!, 0.02f)
    assertEquals(8, sample.bandLevels.size)
  }

  @Test
  fun estimatesOpticalDominantWavelengthFromRgb() {
    val (redNm, redBand) = CameraAndAcousticAnalyzer.estimateOpticalWavelengthFromRgb(230f, 30f, 25f)
    assertEquals("RED", redBand)
    assertTrue(redNm >= 620f)

    val (blueNm, blueBand) = CameraAndAcousticAnalyzer.estimateOpticalWavelengthFromRgb(20f, 40f, 230f)
    assertEquals("BLUE", blueBand)
    assertTrue(blueNm in 430f..475f)

    val (_, whiteBand) = CameraAndAcousticAnalyzer.estimateOpticalWavelengthFromRgb(200f, 202f, 199f)
    assertEquals("BROADBAND-WHITE", whiteBand)
  }

  @Test
  fun roundTripsBluetoothPeerMeshTelemetryPacket() {
    val pkt =
      PeerMeshTelemetryPacket(
        nodeLabel = "Samsung Flip5",
        model = "SM-F731U",
        timestampMs = 1_798_556_000_000L,
        azimuthDeg = 45.5f,
        pitchDeg = -4.2f,
        rollDeg = 1.0f,
        cameraFacing = "REAR",
        opticalWavelengthNm = 532f,
        opticalLuma = 148f,
        acousticDbSpl = 52.4f,
        acousticPeakHz = 2000f,
        acousticWavelengthM = 0.1716f,
        relativeAltitudeMeters = 1.2f,
        emfUt = 44.3f,
        batteryPct = 86,
      )
    val encoded = BluetoothPeerMesh.encodePacket(pkt)
    val decoded = BluetoothPeerMesh.decodePacket(encoded)
    assertEquals(pkt, decoded)
  }

  @Test
  fun triangulatesTargetFromFrontAndRearCameraBearings() {
    // Phone 1 at (0,0) Rear cam pointing North (0 deg) -> ray along +Y
    // Phone 2 at (4,4) Front cam with compass pointing East (90 deg) -> Front cam points West (270 deg) -> ray toward (0,4)!
    // Intersection should be (0.0, 4.0)
    val ray1 = CameraBearingObservation(
      anchor = ManualReference("Phone1", 0.0, 0.0, 0.0, 0.2),
      compassAzimuthDeg = 0.0,
      cameraFacing = "REAR",
      opticalWavelengthNm = 540f,
      acousticPeakHz = 2000f,
      acousticWavelengthM = 0.1716f,
    )
    val ray2 = CameraBearingObservation(
      anchor = ManualReference("Phone2", 4.0, 4.0, 0.0, 0.2),
      compassAzimuthDeg = 90.0,
      cameraFacing = "FRONT",
    )
    val summary = MultiModalTriangulationEngine.fuseMultiModal(
      rttObservations = emptyList(),
      bearingObservations = listOf(ray1, ray2),
      relativeAltitudeMeters = 1.5,
    )
    assertTrue(summary.position is LocalPositionResult.Estimate)
    val est = summary.position as LocalPositionResult.Estimate
    assertEquals(0.0, est.xMeters, 1e-3)
    assertEquals(4.0, est.yMeters, 1e-3)
    assertEquals(1.5, est.zMeters!!, 1e-6)
    assertFalse(est.verified)
    assertTrue(summary.modalitiesUsed.contains("CAMERA_COMPASS_TRIANGULATION"))
    assertTrue(summary.modalitiesUsed.contains("BAROMETER_DELTA_Z"))
    assertTrue(summary.modalitiesUsed.contains("ACOUSTIC_WAVELENGTH"))
    assertTrue(summary.modalitiesUsed.contains("OPTICAL_WAVELENGTH"))
  }

  @Test
  fun rejectsDivergingRaysBehindCamera() {
    // Phone 1 at (0,0) pointing South (180 deg), Phone 2 at (4,4) pointing East (90 deg) -> intersection at (0,4) is behind BOTH!
    val res = MultiModalTriangulationEngine.solveBearingIntersection2D(
      listOf(
        CameraBearingObservation(ManualReference("P1", 0.0, 0.0, 0.0, 0.2), 180.0, "REAR"),
        CameraBearingObservation(ManualReference("P2", 4.0, 4.0, 0.0, 0.2), 90.0, "REAR"),
      ),
    )
    assertTrue(res is LocalPositionResult.Unavailable)
    assertEquals(LocalPositionFailureReason.DEGENERATE_GEOMETRY, (res as LocalPositionResult.Unavailable).reason)
  }
}
