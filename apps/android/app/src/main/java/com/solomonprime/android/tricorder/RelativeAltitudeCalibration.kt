package com.solomonprime.android.tricorder

class RelativeAltitudeCalibration {
  private var baselineHpa: Float? = null

  fun setBaseline(pressureHpa: Float): Boolean {
    if (!pressureHpa.isFinite() || pressureHpa <= 0f) return false
    baselineHpa = pressureHpa
    return true
  }

  fun altitudeMeters(pressureHpa: Float): Float? {
    val baseline = baselineHpa ?: return null
    if (!pressureHpa.isFinite() || pressureHpa <= 0f) return null
    return EmSpectrumEngine.pressureHpaToAltitudeMeters(pressureHpa, baseline)
      .takeIf { it.isFinite() }
  }

  fun clear() {
    baselineHpa = null
  }
}
