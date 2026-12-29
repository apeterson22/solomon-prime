package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SonarMatrixAnd4DSceneTest {
  @Test
  fun lfmChirpGeneratorCreatesHannTaperedBandChirp() {
    val ultra = AcousticSonarMatrixEngine.generateLfmChirpFloat(SonarBand.NEAR_ULTRASONIC)
    val audible = AcousticSonarMatrixEngine.generateLfmChirpFloat(SonarBand.HIGH_AUDIBLE)
    assertEquals(576, ultra.size) // 12 ms @ 48 kHz
    assertEquals(480, audible.size) // 10 ms @ 48 kHz
    // Hann window starts and ends near zero
    assertTrue(abs(ultra.first()) < 0.01f)
    assertTrue(abs(ultra.last()) < 0.01f)
    assertTrue(ultra.maxOf { abs(it) } > 0.7f)
  }

  @Test
  fun matchedFilterDetectsSimulatedEchoAtThreePointTwoMeters() {
    val sr = AcousticSonarMatrixEngine.SAMPLE_RATE_HZ
    val band = SonarBand.NEAR_ULTRASONIC
    val chirp = AcousticSonarMatrixEngine.generateLfmChirpFloat(band, sr)
    val totalSamples = (sr * 0.13).toInt()
    val pcm = ShortArray(totalSamples)

    // Inject direct speaker-to-mic coupling at 8 ms
    val t0 = (sr * 0.008).toInt()
    for (i in chirp.indices) {
      pcm[t0 + i] = (chirp[i] * 24_000f).toInt().toShort()
    }

    // Inject wall reflection at 3.20 meters (round-trip = 6.40 / 343 = 18.659 ms)
    val echoLag = t0 + ((2.0 * 3.20 / AcousticSonarMatrixEngine.SPEED_OF_SOUND_MPS) * sr).toInt()
    for (i in chirp.indices) {
      val existing = pcm[echoLag + i].toInt()
      val echoVal = (chirp[i] * 6_500f).toInt()
      pcm[echoLag + i] = (existing + echoVal).coerceIn(-32767, 32767).toShort()
    }

    val (bins, peaks) = AcousticSonarMatrixEngine.computeMatchedFilterRangeProfile(pcm, band, sr)
    assertEquals(AcousticSonarMatrixEngine.RANGE_BIN_COUNT, bins.size)
    assertTrue("Expected at least one matched-filter echo peak", peaks.isNotEmpty())
    val best = peaks.first()
    assertTrue("Expected echo near 3.20m, got ${best.distanceMeters}m", abs(best.distanceMeters - 3.20) <= 0.25)
    assertTrue("Expected strong SNR > 3.0, got ${best.snrRatio}", best.snrRatio > 3.0)
  }

  @Test
  fun mtiReportsZeroMotionWhenStaticAndDetectsNewMovingReflection() {
    val staticProfile = List(48) { idx -> if (idx == 25) 0.90f else 0.08f }
    val (_, calmTargets) = AcousticSonarMatrixEngine.computeMtiMotionTargets(
      currentBins = staticProfile,
      baselineBins = staticProfile,
      originX = 0.0,
      originY = 0.0,
      azimuthDeg = 90.0,
    )
    assertTrue("Static room must report zero motion targets", calmTargets.isEmpty())

    // Simulate a person stepping into range bin 12 (~2.4m)
    val movingProfile = staticProfile.toMutableList().apply { this[12] = 0.72f }
    val (deltas, motionTargets) = AcousticSonarMatrixEngine.computeMtiMotionTargets(
      currentBins = movingProfile,
      baselineBins = staticProfile,
      originX = 0.0,
      originY = 0.0,
      azimuthDeg = 90.0,
    )
    assertEquals(48, deltas.size)
    assertEquals(1, motionTargets.size)
    assertTrue(abs(motionTargets.first().distanceMeters - 2.41) < 0.25)
    assertTrue(motionTargets.first().xMeters > 2.0) // East (+X) along azimuth 90 deg
  }

  @Test
  fun scene4DParserDecodesWallsObjectsMotionTracksAndComputePlan() {
    val raw = """
      {
        "ok": true,
        "scene": {
          "walls": [
            {
              "wall_id": "fused-01",
              "label": "House North Wall",
              "zone": "House",
              "x1": -2.5, "y1": 3.2, "x2": 2.5, "y2": 3.2,
              "base_z": 0.0, "height_z": 2.6,
              "provenance": "sonic_echo",
              "confidence": 0.92,
              "source_node": "galaxy-s6,asus-z01rd"
            }
          ],
          "objects": [
            {
              "object_id": "obj-1",
              "label": "Edge Phone Node",
              "object_class": "PHONE_NODE",
              "zone": "House",
              "x_m": 1.2, "y_m": 0.8, "z_m": 0.9,
              "dimensions_m": {"width": 0.4, "depth": 0.4, "height": 0.6},
              "confidence": 0.88,
              "source_nodes": ["galaxy-s6"]
            }
          ],
          "motion_tracks": [
            {
              "track_id": "motion-a1",
              "zone": "House",
              "modalities": ["acoustic_spike", "rf_rssi_delta"],
              "confidence": 0.91,
              "estimated_speed_mps": 0.85,
              "waypoints": [
                {"x_m": 0.5, "y_m": 1.5, "z_m": 1.0, "t_s": 100.0},
                {"x_m": 1.1, "y_m": 2.0, "z_m": 1.0, "t_s": 101.0}
              ]
            }
          ],
          "compute_cluster": {
            "nodes": [{"node_id": "gpu-compute-node"}, {"node_id": "secondary-brain-node"}],
            "wall_fusion_route": {"assigned_node_id": "gpu-compute-node"},
            "read_shard_route": {"assigned_node_id": "secondary-brain-node"}
          }
        }
      }
    """.trimIndent()

    val snap = Spatial4DControllerClient.parseScene4DJson(raw)
    assertTrue(snap.ok)
    assertEquals(1, snap.walls.size)
    assertEquals(WallProvenance.SONIC_ECHO, snap.walls.first().provenance)
    assertEquals(1, snap.objects.size)
    assertEquals("Edge Phone Node", snap.objects.first().label)
    assertEquals(1, snap.motionTracks.size)
    assertEquals(2, snap.motionTracks.first().waypoints.size)
    assertEquals("gpu-compute-node", snap.wallFusionAssignedNode)
    assertEquals("secondary-brain-node", snap.readShardAssignedNode)
  }
}
