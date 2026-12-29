package com.solomonprime.android.tricorder

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Paired anchor + measured foreground Wi-Fi RTT range observation.
 *
 * Neither anchor references nor raw RTT ranges alone establish a verified device position;
 * this solver computes a bounded local-frame 2D estimate only when >= 3 non-collinear anchors
 * have valid, finite, fresh range measurements with acceptable geometric residual.
 */
data class AnchorRangeObservation(
  val anchor: ManualReference,
  val measurement: WifiRttMeasurement,
)

enum class LocalPositionFailureReason {
  INSUFFICIENT_OBSERVATIONS,
  INVALID_MEASUREMENT,
  DEGENERATE_GEOMETRY,
  RESIDUAL_EXCEEDS_BOUND,
}

sealed interface LocalPositionResult {
  data class Unavailable(
    val reason: LocalPositionFailureReason,
    val detail: String,
  ) : LocalPositionResult

  data class Estimate(
    val xMeters: Double,
    val yMeters: Double,
    val zMeters: Double?,
    val residualMeters: Double,
    val uncertaintyMeters: Double,
    val anchorCount: Int,
    /** Always false until corroborated by independent field validation. */
    val verified: Boolean = false,
  ) : LocalPositionResult
}

object LocalPositionSolver {
  private const val MIN_ANCHORS = 3
  private const val MIN_DETERMINANT = 1e-4

  fun solve2D(
    observations: List<AnchorRangeObservation>,
    relativeAltitudeMeters: Double? = null,
    maxResidualMeters: Double = 3.0,
  ): LocalPositionResult {
    if (observations.size < MIN_ANCHORS) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.INSUFFICIENT_OBSERVATIONS,
        "At least $MIN_ANCHORS measured anchor ranges are required (got ${observations.size}).",
      )
    }
    if (!maxResidualMeters.isFinite() || maxResidualMeters <= 0.0) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.INVALID_MEASUREMENT,
        "Residual bound must be a positive finite distance.",
      )
    }

    for (obs in observations) {
      val a = obs.anchor
      val m = obs.measurement
      val finite =
        a.xMeters.isFinite() &&
          a.yMeters.isFinite() &&
          a.zMeters.isFinite() &&
          a.uncertaintyMeters.isFinite() &&
          a.uncertaintyMeters > 0.0 &&
          m.distanceMeters.isFinite() &&
          m.distanceMeters >= 0.0 &&
          m.standardDeviationMeters.isFinite() &&
          m.standardDeviationMeters >= 0.0 &&
          m.successfulMeasurements > 0
      if (!finite) {
        return LocalPositionResult.Unavailable(
          LocalPositionFailureReason.INVALID_MEASUREMENT,
          "Anchor '${a.label}' has non-finite or unsuccessful RTT measurement.",
        )
      }
    }

    // Linearized least-squares trilateration relative to anchor 0:
    // 2(xi - x0)*x + 2(yi - y0)*y = (r0^2 - ri^2) + (xi^2 - x0^2) + (yi^2 - y0^2)
    val a0 = observations[0].anchor
    val r0 = observations[0].measurement.distanceMeters
    var ata00 = 0.0
    var ata01 = 0.0
    var ata11 = 0.0
    var atb0 = 0.0
    var atb1 = 0.0

    for (i in 1 until observations.size) {
      val ai = observations[i].anchor
      val ri = observations[i].measurement.distanceMeters
      val weight = 1.0 / (1.0 + ai.uncertaintyMeters * ai.uncertaintyMeters + observations[i].measurement.standardDeviationMeters * observations[i].measurement.standardDeviationMeters)
      val row0 = 2.0 * (ai.xMeters - a0.xMeters)
      val row1 = 2.0 * (ai.yMeters - a0.yMeters)
      val rhs =
        (r0 * r0 - ri * ri) +
          (ai.xMeters * ai.xMeters - a0.xMeters * a0.xMeters) +
          (ai.yMeters * ai.yMeters - a0.yMeters * a0.yMeters)
      ata00 += weight * row0 * row0
      ata01 += weight * row0 * row1
      ata11 += weight * row1 * row1
      atb0 += weight * row0 * rhs
      atb1 += weight * row1 * rhs
    }

    val det = ata00 * ata11 - ata01 * ata01
    if (!det.isFinite() || abs(det) < MIN_DETERMINANT) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.DEGENERATE_GEOMETRY,
        "Anchor coordinates are collinear or degenerate; cannot solve local 2D position.",
      )
    }

    val x = (ata11 * atb0 - ata01 * atb1) / det
    val y = (-ata01 * atb0 + ata00 * atb1) / det
    if (!x.isFinite() || !y.isFinite()) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.DEGENERATE_GEOMETRY,
        "Trilateration produced non-finite coordinates.",
      )
    }

    // Compute RMS range residual across all anchors to catch inconsistent/stale ranges.
    var sumSqErr = 0.0
    var maxAnchorUnc = 0.0
    var maxRttStd = 0.0
    for (obs in observations) {
      val dist = hypot(x - obs.anchor.xMeters, y - obs.anchor.yMeters)
      val err = dist - obs.measurement.distanceMeters
      sumSqErr += err * err
      if (obs.anchor.uncertaintyMeters > maxAnchorUnc) maxAnchorUnc = obs.anchor.uncertaintyMeters
      if (obs.measurement.standardDeviationMeters > maxRttStd) maxRttStd = obs.measurement.standardDeviationMeters
    }
    val rmsResidual = sqrt(sumSqErr / observations.size)
    if (rmsResidual > maxResidualMeters) {
      return LocalPositionResult.Unavailable(
        LocalPositionFailureReason.RESIDUAL_EXCEEDS_BOUND,
        "Range residual %.2f m exceeds %.2f m bound; measurements are inconsistent.".format(rmsResidual, maxResidualMeters),
      )
    }

    val z = relativeAltitudeMeters?.takeIf { it.isFinite() }
    val combinedUncertainty = hypot(hypot(maxAnchorUnc, maxRttStd), rmsResidual)
    return LocalPositionResult.Estimate(
      xMeters = x,
      yMeters = y,
      zMeters = z,
      residualMeters = rmsResidual,
      uncertaintyMeters = combinedUncertainty,
      anchorCount = observations.size,
      verified = false,
    )
  }
}
