package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPositionSolverTest {
  private fun obs(label: String, x: Double, y: Double, dist: Double, unc: Double = 0.2, std: Double = 0.15) =
    AnchorRangeObservation(
      anchor = ManualReference(label = label, xMeters = x, yMeters = y, zMeters = 0.0, uncertaintyMeters = unc),
      measurement = WifiRttMeasurement(distanceMeters = dist, standardDeviationMeters = std, successfulMeasurements = 8, attemptedMeasurements = 8),
    )

  @Test
  fun solvesExactThreeAnchorGeometryAndRemainsUnverified() {
    // True point (3.0, 4.0) with anchors at (0,0), (6,0), (0,8)
    val result =
      LocalPositionSolver.solve2D(
        observations = listOf(
          obs("A1", 0.0, 0.0, 5.0),
          obs("A2", 6.0, 0.0, 5.0),
          obs("A3", 0.0, 8.0, 5.0),
        ),
        relativeAltitudeMeters = 2.4,
      )
    assertTrue(result is LocalPositionResult.Estimate)
    val est = result as LocalPositionResult.Estimate
    assertEquals(3.0, est.xMeters, 1e-3)
    assertEquals(4.0, est.yMeters, 1e-3)
    assertEquals(2.4, est.zMeters!!, 1e-6)
    assertEquals(0.0, est.residualMeters, 1e-3)
    assertEquals(3, est.anchorCount)
    assertFalse("Estimate must never self-certify as verified", est.verified)
  }

  @Test
  fun rejectsFewerThanThreeObservations() {
    val result = LocalPositionSolver.solve2D(listOf(obs("A1", 0.0, 0.0, 2.0), obs("A2", 4.0, 0.0, 2.0)))
    assertTrue(result is LocalPositionResult.Unavailable)
    assertEquals(LocalPositionFailureReason.INSUFFICIENT_OBSERVATIONS, (result as LocalPositionResult.Unavailable).reason)
  }

  @Test
  fun rejectsCollinearAnchors() {
    val result =
      LocalPositionSolver.solve2D(
        listOf(
          obs("A1", 0.0, 0.0, 2.0),
          obs("A2", 4.0, 0.0, 2.0),
          obs("A3", 8.0, 0.0, 6.0),
        ),
      )
    assertTrue(result is LocalPositionResult.Unavailable)
    assertEquals(LocalPositionFailureReason.DEGENERATE_GEOMETRY, (result as LocalPositionResult.Unavailable).reason)
  }

  @Test
  fun rejectsInconsistentRangesExceedingResidualBound() {
    val result =
      LocalPositionSolver.solve2D(
        observations = listOf(
          obs("A1", 0.0, 0.0, 1.0),
          obs("A2", 10.0, 0.0, 1.0),
          obs("A3", 0.0, 10.0, 1.0),
        ),
        maxResidualMeters = 1.5,
      )
    assertTrue(result is LocalPositionResult.Unavailable)
    assertEquals(LocalPositionFailureReason.RESIDUAL_EXCEEDS_BOUND, (result as LocalPositionResult.Unavailable).reason)
  }

  @Test
  fun omitsNonFiniteAltitudeCleanly() {
    val result =
      LocalPositionSolver.solve2D(
        observations = listOf(
          obs("A1", 0.0, 0.0, 5.0),
          obs("A2", 6.0, 0.0, 5.0),
          obs("A3", 0.0, 8.0, 5.0),
        ),
        relativeAltitudeMeters = Double.NaN,
      ) as LocalPositionResult.Estimate
    assertNull(result.zMeters)
  }
}
