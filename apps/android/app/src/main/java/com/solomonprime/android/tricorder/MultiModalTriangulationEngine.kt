package com.solomonprime.android.tricorder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bearing ray from one phone's anchor position & camera facing (Front/Rear + live compass azimuth).
 * Azimuth convention: 0 deg = +Y (North), 90 deg = +X (East), clockwise.
 */
data class CameraBearingObservation(
  val anchor: ManualReference,
  val compassAzimuthDeg: Double,
  val cameraFacing: String = "REAR", // "REAR" = azimuth, "FRONT" = (azimuth + 180) % 360
  val opticalWavelengthNm: Float? = null,
  val acousticPeakHz: Float? = null,
  val acousticWavelengthM: Float? = null,
) {
  /** Effective pointing azimuth in degrees [0, 360). */
  fun effectiveBearingDeg(): Double {
    val base = if (cameraFacing.equals("FRONT", ignoreCase = true)) compassAzimuthDeg + 180.0 else compassAzimuthDeg
    val mod = base % 360.0
    return if (mod < 0.0) mod + 360.0 else mod
  }
}

data class MultiModalTriangulationSummary(
  val position: LocalPositionResult,
  val modalitiesUsed: List<String>,
  val peerCount: Int,
  val acousticSummary: String?,
  val opticalSummary: String?,
)

/**
 * Multi-modal triangulation engine fusing:
 *  - 2+ / 3-phone camera/compass bearing-ray intersections (Front or Rear camera),
 *  - 3+ anchor Wi-Fi RTT trilateration (via [LocalPositionSolver]),
 *  - Barometer relative-altitude calibration (ΔZ),
 *  - Acoustic frequency/wavelength and optical dominant wavelength metadata.
 *
 * Strictly honest: never fabricates coordinates; always reports residual, uncertainty,
 * and verified = false until independently calibrated in the field.
 */
object MultiModalTriangulationEngine {
  private const val MIN_RAYS = 2
  private const val MIN_DET = 1e-4

  /**
   * Computes least-squares 2D intersection of >= 2 camera/compass bearing rays.
   * Rejects parallel rays, rays whose intersection lies behind a camera, or high cross-ray residuals.
   */
  fun solveBearingIntersection2D(
    rays: List<CameraBearingObservation>,
    relativeAltitudeMeters: Double? = null,
    maxResidualMeters: Double = 2.5,
  ): LocalPositionResult {
    if (rays.size < MIN_RAYS) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.INSUFFICIENT_OBSERVATIONS,
        "At least $MIN_RAYS phone camera/compass bearing rays are required (got ${rays.size}).",
      )
    }

    // For each ray i with origin p_i and unit direction d_i = (sin(theta), cos(theta)):
    // Projection matrix onto normal n_i = (-d_iy, d_ix) gives linear system sum(n_i n_i^T) x = sum(n_i (n_i^T p_i))
    var a00 = 0.0
    var a01 = 0.0
    var a11 = 0.0
    var b0 = 0.0
    var b1 = 0.0

    val unitDirs = mutableListOf<Pair<Double, Double>>()
    for (ray in rays) {
      val a = ray.anchor
      if (!a.xMeters.isFinite() || !a.yMeters.isFinite() || !a.uncertaintyMeters.isFinite() || a.uncertaintyMeters <= 0.0 || !ray.compassAzimuthDeg.isFinite()) {
        return LocalPositionResult.Unavailable(
          LocalPositionFailureReason.INVALID_MEASUREMENT,
          "Invalid anchor or compass azimuth on '${a.label}'.",
        )
      }
      val rad = ray.effectiveBearingDeg() * (PI / 180.0)
      val dx = sin(rad)
      val dy = cos(rad)
      unitDirs.add(dx to dy)
      val nx = -dy
      val ny = dx
      val w = 1.0 / (1.0 + a.uncertaintyMeters * a.uncertaintyMeters)
      val dot = nx * a.xMeters + ny * a.yMeters
      a00 += w * nx * nx
      a01 += w * nx * ny
      a11 += w * ny * ny
      b0 += w * nx * dot
      b1 += w * ny * dot
    }

    val det = a00 * a11 - a01 * a01
    if (!det.isFinite() || abs(det) < MIN_DET) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.DEGENERATE_GEOMETRY,
        "Camera bearing rays are parallel or nearly parallel; reposition phones for wider angle.",
      )
    }

    val x = (a11 * b0 - a01 * b1) / det
    val y = (-a01 * b0 + a00 * b1) / det
    if (!x.isFinite() || !y.isFinite()) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.DEGENERATE_GEOMETRY,
        "Bearing intersection produced non-finite coordinates.",
      )
    }

    // Verify target lies in front of every camera ray (t > 0) and compute RMS perpendicular ray residual.
    var sumSqDist = 0.0
    var maxUnc = 0.0
    for (i in rays.indices) {
      val origin = rays[i].anchor
      val (dx, dy) = unitDirs[i]
      val vx = x - origin.xMeters
      val vy = y - origin.yMeters
      val forwardProj = vx * dx + vy * dy
      if (forwardProj < 0.0) {
        return LocalPositionResult.Unavailable(
          LocalPositionFailureReason.DEGENERATE_GEOMETRY,
          "Bearing rays diverge (intersection lies behind '${origin.label}' ${rays[i].cameraFacing} camera).",
        )
      }
      val perp = abs(vx * (-dy) + vy * dx)
      sumSqDist += perp * perp
      if (origin.uncertaintyMeters > maxUnc) maxUnc = origin.uncertaintyMeters
    }
    val rms = sqrt(sumSqDist / rays.size)
    if (rms > maxResidualMeters) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.RESIDUAL_EXCEEDS_BOUND,
        "Cross-ray residual %.2f m exceeds %.2f m bound.".format(rms, maxResidualMeters),
      )
    }

    val z = relativeAltitudeMeters?.takeIf { it.isFinite() }
    return LocalPositionResult.Estimate(
      xMeters = x,
      yMeters = y,
      zMeters = z,
      residualMeters = rms,
      uncertaintyMeters = hypot(maxUnc, rms),
      anchorCount = rays.size,
      verified = false,
    )
  }

  /**
   * Fuses available RTT range trilateration and/or multi-phone camera bearing triangulation,
   * attaching measured acoustic & optical wavelength metadata.
   */
  fun fuseMultiModal(
    rttObservations: List<AnchorRangeObservation>,
    bearingObservations: List<CameraBearingObservation>,
    relativeAltitudeMeters: Double? = null,
  ): MultiModalTriangulationSummary {
    val modalities = mutableListOf<String>()
    val rttRes = if (rttObservations.size >= 3) LocalPositionSolver.solve2D(rttObservations, relativeAltitudeMeters) else null
    val rayRes = if (bearingObservations.size >= 2) solveBearingIntersection2D(bearingObservations, relativeAltitudeMeters) else null

    val fusedPosition: LocalPositionResult =
      when {
        rttRes is LocalPositionResult.Estimate && rayRes is LocalPositionResult.Estimate -> {
          modalities.addAll(listOf("WIFI_RTT_TRILATERATION", "CAMERA_COMPASS_TRIANGULATION"))
          // Inverse-variance weighted fusion of RTT estimate and bearing-ray intersection
          val wRtt = 1.0 / (0.05 + rttRes.uncertaintyMeters * rttRes.uncertaintyMeters)
          val wRay = 1.0 / (0.05 + rayRes.uncertaintyMeters * rayRes.uncertaintyMeters)
          val wSum = wRtt + wRay
          val fx = (wRtt * rttRes.xMeters + wRay * rayRes.xMeters) / wSum
          val fy = (wRtt * rttRes.yMeters + wRay * rayRes.yMeters) / wSum
          val crossDiff = hypot(rttRes.xMeters - rayRes.xMeters, rttRes.yMeters - rayRes.yMeters)
          LocalPositionResult.Estimate(
            xMeters = fx,
            yMeters = fy,
            zMeters = relativeAltitudeMeters?.takeIf { it.isFinite() },
            residualMeters = maxOf(rttRes.residualMeters, rayRes.residualMeters, crossDiff / 2.0),
            uncertaintyMeters = sqrt(1.0 / wSum) + crossDiff * 0.25,
            anchorCount = maxOf(rttRes.anchorCount, rayRes.anchorCount),
            verified = false,
          )
        }
        rttRes is LocalPositionResult.Estimate -> {
          modalities.add("WIFI_RTT_TRILATERATION")
          rttRes
        }
        rayRes is LocalPositionResult.Estimate -> {
          modalities.add("CAMERA_COMPASS_TRIANGULATION")
          rayRes
        }
        else -> {
          rayRes ?: rttRes ?: LocalPositionResult.Unavailable(
            LocalPositionFailureReason.INSUFFICIENT_OBSERVATIONS,
            "Need >= 2 phone camera bearings or >= 3 measured RTT anchor ranges.",
          )
        }
      }

    if (relativeAltitudeMeters != null && relativeAltitudeMeters.isFinite()) {
      modalities.add("BAROMETER_DELTA_Z")
    }
    val acousticObs = bearingObservations.firstOrNull { (it.acousticPeakHz ?: 0f) > 0f }
    val opticalObs = bearingObservations.firstOrNull { it.opticalWavelengthNm != null }
    if (acousticObs != null) modalities.add("ACOUSTIC_WAVELENGTH")
    if (opticalObs != null) modalities.add("OPTICAL_WAVELENGTH")

    return MultiModalTriangulationSummary(
      position = fusedPosition,
      modalitiesUsed = modalities,
      peerCount = maxOf(rttObservations.size, bearingObservations.size),
      acousticSummary = acousticObs?.let {
        "%.0f Hz (λ=%.2f m)".format(it.acousticPeakHz, it.acousticWavelengthM ?: 0f)
      },
      opticalSummary = opticalObs?.let {
        "λ≈%.0f nm (%s CAM)".format(it.opticalWavelengthNm, it.cameraFacing)
      },
    )
  }
}
