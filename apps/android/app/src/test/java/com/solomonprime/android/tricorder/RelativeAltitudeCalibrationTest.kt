package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelativeAltitudeCalibrationTest {
  @Test
  fun baselineIsRequiredAndPressureChangesGiveRelativeAltitude() {
    val calibration = RelativeAltitudeCalibration()
    assertNull(calibration.altitudeMeters(1000f))
    assertTrue(calibration.setBaseline(1000f))
    assertEquals(0f, calibration.altitudeMeters(1000f)!!, 0.001f)
    assertTrue(calibration.altitudeMeters(999f)!! > 0f)
    assertTrue(calibration.altitudeMeters(1001f)!! < 0f)
    calibration.clear()
    assertNull(calibration.altitudeMeters(999f))
  }

  @Test
  fun invalidPressureCannotSetOrProduceAnAltitude() {
    val calibration = RelativeAltitudeCalibration()
    assertFalse(calibration.setBaseline(Float.NaN))
    assertFalse(calibration.setBaseline(0f))
    assertFalse(calibration.setBaseline(Float.POSITIVE_INFINITY))
    assertTrue(calibration.setBaseline(1000f))
    assertFalse(calibration.setBaseline(-1f))
    assertNull(calibration.altitudeMeters(Float.NaN))
    assertNull(calibration.altitudeMeters(0f))
    assertEquals(0f, calibration.altitudeMeters(1000f)!!, 0.001f)
  }
}
