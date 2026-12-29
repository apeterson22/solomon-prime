package com.solomonprime.android.tricorder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin Tricorder EM Spectrum, RF Survey & Sensor Fusion math engine
 * ported cleanly from tricorder-prime (feature/tricorder-em-spectrum).
 * 100% JVM unit-testable with zero Android runtime coupling.
 */
data class WifiChannelObservation(
  val ssidLabel: String,
  val frequencyMhz: Int,
  val channel: Int,
  val band: String,
  val rssiDbm: Int,
  val encryption: String,
)

data class BleBeaconObservation(
  val label: String,
  val rssiDbm: Int,
  val deviceType: String,
  val runtimeAddress: String = "",
  val isConnectable: Boolean = true,
  val connectabilityKnown: Boolean = true,
  val txPowerDbm: Int? = null,
  val manufacturerId: Int? = null,
  val manufacturerName: String? = null,
  val serviceLabels: List<String> = emptyList(),
  val category: String = "CONNECTABLE BLE",
  val matchedContactName: String? = null,
  val matchedContactReason: String = "UNMAPPED",
)

enum class WifiThrottleState {
  NOMINAL,
  THROTTLED_PASSIVE_ONLY,
  PERMISSION_REQUIRED,
}

enum class ExternalProbeKind {
  NONE,
  USB_RTL_SDR,
  ESP32_BRIDGE,
  PICO_RF_BRIDGE,
}

data class ExternalRfProbeState(
  val kind: ExternalProbeKind = ExternalProbeKind.NONE,
  val connected: Boolean = false,
  val statusMessage: String = "No external USB/ESP32/Pico/RTL-SDR probe attached",
  val centerFreqMhz: Double? = null,
  val spectrumBinsDbm: List<Float> = emptyList(),
)

data class EmSpectrumSnapshot(
  val emfMagnitudeUt: Float = 0f,
  val emfAnomalyDeltaUt: Float = 0f,
  val emfFftBins: List<Float> = emptyList(),
  val wifiObservations: List<WifiChannelObservation> = emptyList(),
  val wifiThrottleState: WifiThrottleState = WifiThrottleState.NOMINAL,
  val wifiNextScanEligibleInSec: Int = 0,
  val bleObservations: List<BleBeaconObservation> = emptyList(),
  val externalProbe: ExternalRfProbeState = ExternalRfProbeState(),
)

object EmSpectrumEngine {
  const val EARTH_BASELINE_UT = 48.0f
  const val ANDROID_THROTTLE_WINDOW_MS = 120_000L
  const val ANDROID_THROTTLE_MAX_SCANS = 4

  /** 3-axis magnetometer magnitude in microtesla (µT). */
  fun computeEmfMagnitudeUt(x: Float, y: Float, z: Float): Float =
    sqrt((x * x + y * y + z * z).toDouble()).toFloat()

  /** Deviation from nominal geomagnetic baseline (~48 µT). */
  fun computeEmfAnomalyUt(magnitudeUt: Float, baselineUt: Float = EARTH_BASELINE_UT): Float =
    abs(magnitudeUt - baselineUt)

  /**
   * Radix-2 Cooley-Tukey FFT magnitude spectrum for real-valued samples (power-of-two window).
   * Returns N/2 normalized linear magnitudes in [0f, 1f].
   */
  fun computeNormalizedFft(samples: FloatArray): List<Float> {
    if (samples.size < 4) return emptyList()
    var n = 1
    while (n * 2 <= samples.size) n *= 2
    val re = DoubleArray(n) { idx ->
      // Hann window to suppress spectral leakage
      val w = 0.5 * (1.0 - cos((2.0 * PI * idx) / (n - 1)))
      samples[idx].toDouble() * w
    }
    val im = DoubleArray(n)

    // Bit-reversal permutation
    var j = 0
    for (i in 1 until n) {
      var bit = n shr 1
      while (j and bit != 0) {
        j = j xor bit
        bit = bit shr 1
      }
      j = j xor bit
      if (i < j) {
        val tr = re[i]
        re[i] = re[j]
        re[j] = tr
      }
    }

    var len = 2
    while (len <= n) {
      val ang = -2.0 * PI / len
      val wLenRe = cos(ang)
      val wLenIm = sin(ang)
      var i = 0
      while (i < n) {
        var wRe = 1.0
        var wIm = 0.0
        for (k in 0 until len / 2) {
          val uRe = re[i + k]
          val uIm = im[i + k]
          val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
          val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
          re[i + k] = uRe + vRe
          im[i + k] = uIm + vIm
          re[i + k + len / 2] = uRe - vRe
          im[i + k + len / 2] = uIm - vIm
          val nextWRe = wRe * wLenRe - wIm * wLenIm
          wIm = wRe * wLenIm + wIm * wLenRe
          wRe = nextWRe
        }
        i += len
      }
      len = len shl 1
    }

    val half = n / 2
    val mags = DoubleArray(half) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }
    val peak = mags.maxOrNull()?.coerceAtLeast(1e-6) ?: 1.0
    return mags.map { (it / peak).toFloat().coerceIn(0f, 1f) }
  }

  /** Ported from tricorder-prime AcousticViewModel: Goertzel magnitude at a target frequency. */
  fun goertzelMagnitude(samples: ShortArray, targetFreqHz: Float, sampleRateHz: Int): Float {
    if (samples.isEmpty() || sampleRateHz <= 0) return 0f
    val n = samples.size
    val k = (0.5 + (n.toDouble() * targetFreqHz) / sampleRateHz).toInt()
    val omega = (2.0 * PI * k) / n
    val coeff = 2.0 * cos(omega)
    var s1 = 0.0
    var s2 = 0.0
    for (sample in samples) {
      val s0 = sample.toDouble() + coeff * s1 - s2
      s2 = s1
      s1 = s0
    }
    val real = s1 - s2 * cos(omega)
    val imag = s2 * sin(omega)
    return sqrt(real * real + imag * imag).toFloat()
  }

  /** RMS ambient sound pressure level estimate (dB SPL) from 16-bit PCM samples. */
  fun computeAmbientDbSpl(samples: ShortArray): Float {
    if (samples.isEmpty()) return 20f
    var sumSq = 0.0
    for (s in samples) {
      val v = s.toDouble()
      sumSq += v * v
    }
    val rms = sqrt(sumSq / samples.size)
    val dbfs = if (rms > 1.0) 20.0 * log10(rms / 32767.0) else -90.0
    return (dbfs + 96.0).toFloat().coerceIn(20f, 115f)
  }

  /** Convert Wi-Fi center frequency (MHz) to IEEE 802.11 channel number. */
  fun frequencyMhzToWifiChannel(freqMhz: Int): Int = when {
    freqMhz == 2484 -> 14
    freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
    freqMhz in 5170..5825 -> (freqMhz - 5000) / 5
    freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
    else -> 0
  }

  fun frequencyMhzToBand(freqMhz: Int): String = when {
    freqMhz in 2400..2500 -> "2.4GHz"
    freqMhz in 5000..5900 -> "5GHz"
    freqMhz in 5925..7125 -> "6GHz"
    else -> "UNKNOWN"
  }

  fun parseWifiEncryption(capabilities: String): String {
    val upper = capabilities.uppercase()
    return when {
      upper.contains("OWE") -> "OWE"
      upper.contains("WPA3") || upper.contains("SAE") -> "WPA3"
      upper.contains("WPA2") || upper.contains("RSN") -> "WPA2"
      upper.contains("WPA") -> "WPA"
      upper.contains("WEP") -> "WEP"
      else -> "OPEN"
    }
  }

  /**
   * Tracks Android 10+ passive Wi-Fi scan throttling (4 foreground scans / 2 minutes)
   * and returns graceful throttle status + seconds until next active scan eligibility.
   */
  fun evaluateWifiThrottle(
    recentScanTimestampsMs: List<Long>,
    nowMs: Long,
    hasPermission: Boolean,
    osThrottleDisabledViaRoot: Boolean = false,
  ): Pair<WifiThrottleState, Int> {
    if (!hasPermission) return Pair(WifiThrottleState.PERMISSION_REQUIRED, 0)
    if (osThrottleDisabledViaRoot) return Pair(WifiThrottleState.NOMINAL, 0)
    val activeWindow = recentScanTimestampsMs.filter { nowMs - it in 0 until ANDROID_THROTTLE_WINDOW_MS }
    if (activeWindow.size >= ANDROID_THROTTLE_MAX_SCANS) {
      val oldest = activeWindow.minOrNull() ?: nowMs
      val waitSec = (((oldest + ANDROID_THROTTLE_WINDOW_MS) - nowMs) / 1000L).toInt().coerceAtLeast(1)
      return Pair(WifiThrottleState.THROTTLED_PASSIVE_ONLY, waitSec)
    }
    return Pair(WifiThrottleState.NOMINAL, 0)
  }

  /** Barometric altitude estimate in meters from hPa (standard ISA sea-level pressure 1013.25 hPa). */
  fun pressureHpaToAltitudeMeters(pressureHpa: Float, seaLevelHpa: Float = 1013.25f): Float {
    if (pressureHpa <= 0f || seaLevelHpa <= 0f) return 0f
    return (44330.0 * (1.0 - (pressureHpa / seaLevelHpa).toDouble().pow(0.1903))).toFloat()
  }

  /** Fail-closed IR blaster validation (20-60 kHz carrier, balanced mark/space pulses <= 2s). */
  fun validateIrTransmission(
    hasVerifiedEmitter: Boolean,
    adminApprovalId: String,
    reviewNote: String,
    carrierFreqHz: Int,
    patternMicros: IntArray,
  ) {
    require(hasVerifiedEmitter) { "ConsumerIrManager emitter unavailable on this device." }
    require(adminApprovalId.isNotBlank()) { "Admin approval ID is required for IR transmission." }
    require(reviewNote.isNotBlank()) { "Non-empty operator review note is required." }
    require(carrierFreqHz in 20_000..60_000) { "IR carrier frequency must be 20-60 kHz." }
    require(patternMicros.size in 2..512 && patternMicros.size % 2 == 0) {
      "IR pattern must contain an even number of pulses between 2 and 512."
    }
    var totalUs = 0
    for (us in patternMicros) {
      require(us in 50..100_000) { "IR pulse duration out of safe range (50..100000 us)." }
      totalUs += us
    }
    require(totalUs <= 2_000_000) { "IR total duration exceeds 2-second safety cap." }
  }
}
