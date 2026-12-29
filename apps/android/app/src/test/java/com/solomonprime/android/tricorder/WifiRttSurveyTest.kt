package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRttSurveyTest {
  @Test
  fun rangingRequiresForegroundDiscoveryAndAnExplicitSelection() {
    val backend = FakeBackend()
    val survey = WifiRttSurvey(backend)
    survey.refresh()
    assertEquals(0, backend.discoverCalls)
    survey.start()
    survey.refresh()
    assertEquals(WifiRttStatus.READY, survey.state.value.status)
    assertEquals(0, backend.rangeCalls)
    assertFalse(survey.range("not-discovered"))
    assertTrue(survey.range("ap"))
    assertFalse(survey.range("ap"))
    assertEquals(1, backend.rangeCalls)
    backend.callback?.invoke(WifiRttOutcome.Success(WifiRttMeasurement(2.4, 0.3, 5, 6)))
    assertEquals(WifiRttStatus.COMPLETE, survey.state.value.status)
    assertEquals(2.4, survey.state.value.measurement!!.distanceMeters, 0.0001)
  }

  @Test
  fun stopDiscardsPendingCallbackAndDiscoveryData() {
    val backend = FakeBackend()
    val survey = WifiRttSurvey(backend)
    survey.start()
    survey.refresh()
    assertTrue(survey.range("ap"))
    survey.stop()
    backend.callback?.invoke(WifiRttOutcome.Success(WifiRttMeasurement(2.4, 0.3, 5, 6)))
    assertEquals(WifiRttStatus.IDLE, survey.state.value.status)
    assertTrue(survey.state.value.candidates.isEmpty())
    assertEquals(null, survey.state.value.measurement)
  }

  @Test
  fun permissionAvailabilityAndErrorsRemainExplicit() {
    val backend = FakeBackend()
    val survey = WifiRttSurvey(backend)
    survey.start()
    backend.gate = WifiRttStatus.PERMISSION_REQUIRED
    survey.refresh()
    assertEquals(WifiRttStatus.PERMISSION_REQUIRED, survey.state.value.status)
    assertEquals(0, backend.discoverCalls)
    backend.gate = null
    survey.refresh()
    backend.gate = WifiRttStatus.UNAVAILABLE
    assertFalse(survey.range("ap"))
    assertEquals(WifiRttStatus.UNAVAILABLE, survey.state.value.status)
    assertEquals(0, backend.rangeCalls)
    backend.gate = null
    survey.refresh()
    assertTrue(survey.range("ap"))
    backend.callback?.invoke(WifiRttOutcome.Failure)
    assertEquals(WifiRttStatus.FAILED, survey.state.value.status)
    assertEquals(null, survey.state.value.measurement)
  }

  private class FakeBackend : WifiRttBackend {
    var gate: WifiRttStatus? = null
    var discoverCalls = 0
    var rangeCalls = 0
    var callback: ((WifiRttOutcome) -> Unit)? = null
    override fun unavailableReason(): WifiRttStatus? = gate
    override fun discover(): List<WifiRttCandidate> {
      discoverCalls++
      return listOf(WifiRttCandidate("ap", "Example access point"))
    }
    override fun range(id: String, onResult: (WifiRttOutcome) -> Unit): Boolean {
      rangeCalls++
      callback = onResult
      return true
    }
    override fun clear() = Unit
  }
}
