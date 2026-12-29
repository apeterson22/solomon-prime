package com.solomonprime.android.tricorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class WifiRttStatus {
  IDLE, UNSUPPORTED, PERMISSION_REQUIRED, LOCATION_DISABLED, UNAVAILABLE, NO_RESPONDERS,
  READY, RANGING, COMPLETE, FAILED,
}

data class WifiRttCandidate(val id: String, val label: String)

data class WifiRttMeasurement(
  val distanceMeters: Double,
  val standardDeviationMeters: Double,
  val successfulMeasurements: Int,
  val attemptedMeasurements: Int,
)

sealed interface WifiRttOutcome {
  data class Success(val measurement: WifiRttMeasurement) : WifiRttOutcome
  data object Failure : WifiRttOutcome
}

data class WifiRttState(
  val status: WifiRttStatus = WifiRttStatus.IDLE,
  val candidates: List<WifiRttCandidate> = emptyList(),
  val selectedLabel: String? = null,
  val measurement: WifiRttMeasurement? = null,
)

interface WifiRttBackend {
  fun unavailableReason(): WifiRttStatus?
  fun discover(): List<WifiRttCandidate>
  fun range(id: String, onResult: (WifiRttOutcome) -> Unit): Boolean
  fun clear()
}

class WifiRttSurvey(private val backend: WifiRttBackend) {
  private val _state = MutableStateFlow(WifiRttState())
  val state: StateFlow<WifiRttState> = _state.asStateFlow()
  private var active = false
  private var generation = 0L

  fun start() {
    active = true
  }

  fun stop() {
    active = false
    generation++
    backend.clear()
    _state.value = WifiRttState()
  }

  fun refresh() {
    if (!active || _state.value.status == WifiRttStatus.RANGING) return
    val unavailable = backend.unavailableReason()
    if (unavailable != null) {
      backend.clear()
      _state.value = WifiRttState(status = unavailable)
      return
    }
    val candidates = backend.discover()
    _state.value = WifiRttState(
      status = if (candidates.isEmpty()) WifiRttStatus.NO_RESPONDERS else WifiRttStatus.READY,
      candidates = candidates,
    )
  }

  fun range(id: String): Boolean {
    if (!active || _state.value.status !in setOf(WifiRttStatus.READY, WifiRttStatus.COMPLETE, WifiRttStatus.FAILED)) {
      return false
    }
    val selected = _state.value.candidates.firstOrNull { it.id == id } ?: return false
    val unavailable = backend.unavailableReason()
    if (unavailable != null) {
      backend.clear()
      _state.value = WifiRttState(status = unavailable)
      return false
    }
    val requestGeneration = ++generation
    _state.value = _state.value.copy(status = WifiRttStatus.RANGING, selectedLabel = selected.label, measurement = null)
    val started = backend.range(id) { outcome ->
      if (active && generation == requestGeneration && _state.value.status == WifiRttStatus.RANGING) {
        _state.value = when (outcome) {
          is WifiRttOutcome.Success -> _state.value.copy(status = WifiRttStatus.COMPLETE, measurement = outcome.measurement)
          WifiRttOutcome.Failure -> _state.value.copy(status = WifiRttStatus.FAILED, measurement = null)
        }
      }
    }
    if (!started && active && generation == requestGeneration && _state.value.status == WifiRttStatus.RANGING) {
      _state.value = _state.value.copy(status = WifiRttStatus.FAILED)
    }
    return started
  }
}
