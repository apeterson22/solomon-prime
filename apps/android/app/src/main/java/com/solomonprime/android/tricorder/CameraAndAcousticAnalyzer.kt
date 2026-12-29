package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class CameraSensorProfile(
  val cameraId: String,
  val facing: String, // "FRONT", "REAR", "EXTERNAL"
  val focalLengthMm: Float?,
  val horizontalFovDeg: Float?,
  val verticalFovDeg: Float?,
  val hasFlash: Boolean,
  val maxPixelWidth: Int,
  val maxPixelHeight: Int,
)

data class OpticalFrameSample(
  val cameraId: String,
  val facing: String,
  val meanLuma: Float, // 0..255
  val redMean: Float,
  val greenMean: Float,
  val blueMean: Float,
  val dominantWavelengthNm: Float,
  val spectralBand: String,
  val capturedAtMs: Long,
)

data class AcousticSpectrumSample(
  val dbSpl: Float,
  val dominantFreqHz: Float,
  val wavelengthMeters: Float?,
  val bandLevels: List<Float>, // 8 normalized bands (0..1)
)

/**
 * On-board Front & Rear Camera sensor profiler, opt-in optical RGB wavelength sampler,
 * acoustic frequency/wavelength FFT analyzer, calibrated acoustic chirp emitter,
 * and RF frequency -> wavelength converter.
 */
object CameraAndAcousticAnalyzer {
  private const val SPEED_OF_SOUND_MPS = 343.2f
  private const val SPEED_OF_LIGHT_MPS = 299_792_458.0

  /** Converts RF frequency in MHz (e.g., 2412 MHz Wi-Fi or 2440 MHz BLE) to wavelength in cm. */
  fun rfFrequencyMhzToWavelengthCm(freqMhz: Int): Float? {
    if (freqMhz <= 0) return null
    val freqHz = freqMhz.toDouble() * 1_000_000.0
    return ((SPEED_OF_LIGHT_MPS / freqHz) * 100.0).toFloat()
  }

  /** Converts acoustic frequency in Hz to wavelength in meters (in dry air at 20 C). */
  fun acousticFreqHzToWavelengthMeters(freqHz: Float): Float? {
    if (!freqHz.isFinite() || freqHz < 20f) return null
    return SPEED_OF_SOUND_MPS / freqHz
  }

  /** Probes all physical/logical Front and Rear cameras via Camera2 without opening any stream. */
  fun probeCameras(context: Context): List<CameraSensorProfile> {
    val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
    return runCatching {
      cm.cameraIdList.mapNotNull { id ->
        runCatching {
          val chars = cm.getCameraCharacteristics(id)
          val facing =
            when (chars.get(CameraCharacteristics.LENS_FACING)) {
              CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
              CameraCharacteristics.LENS_FACING_BACK -> "REAR"
              else -> "EXTERNAL"
            }
          val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
          val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
          val hFov =
            if (focal != null && focal > 0f && physSize != null && physSize.width > 0f) {
              (2.0 * atan((physSize.width / (2.0 * focal))) * (180.0 / PI)).toFloat()
            } else {
              null
            }
          val vFov =
            if (focal != null && focal > 0f && physSize != null && physSize.height > 0f) {
              (2.0 * atan((physSize.height / (2.0 * focal))) * (180.0 / PI)).toFloat()
            } else {
              null
            }
          val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
          val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
          CameraSensorProfile(
            cameraId = id,
            facing = facing,
            focalLengthMm = focal,
            horizontalFovDeg = hFov,
            verticalFovDeg = vFov,
            hasFlash = flash,
            maxPixelWidth = pixelArray?.width ?: 0,
            maxPixelHeight = pixelArray?.height ?: 0,
          )
        }.getOrNull()
      }
    }.getOrDefault(emptyList())
  }

  /**
   * Computes dominant acoustic frequency (Hz), wavelength (m), dB SPL, and 8 spectral bands
   * from a mono 16-bit PCM buffer at [sampleRateHz].
   */
  fun analyzeAcousticPcm(pcm: ShortArray, sampleRateHz: Int = 16_000): AcousticSpectrumSample {
    val db = EmSpectrumEngine.computeAmbientDbSpl(pcm)
    if (pcm.size < 128 || sampleRateHz <= 0) {
      return AcousticSpectrumSample(db, 0f, null, List(8) { 0f })
    }
    val n = min(pcm.size, 512)
    // Remove DC offset & apply Hann window
    var mean = 0.0
    for (i in 0 until n) mean += pcm[i]
    mean /= n
    val windowed = DoubleArray(n) { i ->
      val w = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))
      ((pcm[i] - mean) / 32768.0) * w
    }

    // Evaluate 8 key acoustic center frequencies (Hz) via Goertzel/DFT + fine scan for dominant peak
    val bandCenters = doubleArrayOf(125.0, 250.0, 500.0, 1000.0, 1500.0, 2000.0, 3200.0, 5000.0)
    val bandMags = DoubleArray(bandCenters.size)
    var maxBandMag = 1e-6
    for (b in bandCenters.indices) {
      val m = dftMagnitude(windowed, bandCenters[b], sampleRateHz.toDouble())
      bandMags[b] = m
      if (m > maxBandMag) maxBandMag = m
    }

    // Coarse-to-fine peak search from 100 Hz to 5500 Hz
    var bestFreq = 0.0
    var bestMag = 0.002 // noise gate so silence doesn't report bogus frequency
    var freq = 100.0
    while (freq <= 5500.0) {
      val m = dftMagnitude(windowed, freq, sampleRateHz.toDouble())
      if (m > bestMag) {
        bestMag = m
        bestFreq = freq
      }
      freq += 100.0
    }
    if (bestFreq > 0.0) {
      var fine = max(80.0, bestFreq - 80.0)
      val end = min(5600.0, bestFreq + 80.0)
      while (fine <= end) {
        val m = dftMagnitude(windowed, fine, sampleRateHz.toDouble())
        if (m > bestMag) {
          bestMag = m
          bestFreq = fine
        }
        fine += 20.0
      }
    }

    val domHz = bestFreq.toFloat()
    val normBands = bandMags.map { (it / maxBandMag).toFloat().coerceIn(0f, 1f) }
    return AcousticSpectrumSample(
      dbSpl = db,
      dominantFreqHz = domHz,
      wavelengthMeters = acousticFreqHzToWavelengthMeters(domHz),
      bandLevels = normBands,
    )
  }

  private fun dftMagnitude(samples: DoubleArray, targetFreqHz: Double, sampleRateHz: Double): Double {
    val n = samples.size
    val omega = 2.0 * PI * targetFreqHz / sampleRateHz
    var re = 0.0
    var im = 0.0
    for (i in 0 until n) {
      val angle = omega * i
      re += samples[i] * cos(angle)
      im -= samples[i] * sin(angle)
    }
    return hypot(re, im) / n
  }

  /**
   * Maps average RGB intensities (0..255) to an approximate visible-light dominant wavelength (nm)
   * and spectral band label (useful for optical/illuminant classification on Front/Rear cameras).
   */
  fun estimateOpticalWavelengthFromRgb(r: Float, g: Float, b: Float): Pair<Float, String> {
    val rn = r.coerceIn(0f, 255f) / 255f
    val gn = g.coerceIn(0f, 255f) / 255f
    val bn = b.coerceIn(0f, 255f) / 255f
    val maxC = max(rn, max(gn, bn))
    val minC = min(rn, min(gn, bn))
    val delta = maxC - minC
    if (delta < 0.04f) {
      // Broadband / neutral white or dark scene -> midpoint photopic peak ~555 nm
      return 555f to if (maxC < 0.12f) "LOW-LIGHT" else "BROADBAND-WHITE"
    }
    val hueDeg =
      when (maxC) {
        rn -> 60f * (((gn - bn) / delta) % 6f)
        gn -> 60f * (((bn - rn) / delta) + 2f)
        else -> 60f * (((rn - gn) / delta) + 4f)
      }.let { if (it < 0f) it + 360f else it }

    // Map hue (0° red .. 270° violet) smoothly to visible spectrum 650 nm .. 410 nm
    val clampedHue = if (hueDeg > 290f) 0f else hueDeg.coerceIn(0f, 270f)
    val nm = (650f - (clampedHue / 270f) * 240f).coerceIn(400f, 680f)
    val band =
      when {
        nm >= 620f -> "RED"
        nm >= 590f -> "ORANGE"
        nm >= 565f -> "YELLOW"
        nm >= 500f -> "GREEN"
        nm >= 475f -> "CYAN"
        nm >= 440f -> "BLUE"
        else -> "VIOLET"
      }
    return nm to band
  }

  /**
   * Emits a short opt-in calibrated acoustic tone (default 2000 Hz, λ ≈ 17.2 cm, 180 ms)
   * using AudioTrack for cross-phone acoustic detection & SNR checks.
   */
  fun emitAcousticCalibrationChirp(freqHz: Int = 2000, durationMs: Int = 180): Boolean {
    return runCatching {
      val sampleRate = 16_000
      val totalSamples = (sampleRate * durationMs) / 1000
      val pcm = ShortArray(totalSamples) { i ->
        val env =
          when {
            i < 160 -> i / 160.0
            i > totalSamples - 160 -> (totalSamples - i) / 160.0
            else -> 1.0
          }
        (sin(2.0 * PI * freqHz * i / sampleRate) * 24_000.0 * env).roundToInt().toShort()
      }
      val minBuf = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      ).coerceAtLeast(pcm.size * 2)
      val track =
        AudioTrack.Builder()
          .setAudioAttributes(
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
              .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
              .build(),
          )
          .setAudioFormat(
            AudioFormat.Builder()
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setSampleRate(sampleRate)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
              .build(),
          )
          .setTransferMode(AudioTrack.MODE_STATIC)
          .setBufferSizeInBytes(minBuf)
          .build()
      track.write(pcm, 0, pcm.size)
      track.play()
      Thread({
        try {
          Thread.sleep(durationMs.toLong() + 100L)
        } catch (_: InterruptedException) {
        } finally {
          runCatching { track.stop() }
          runCatching { track.release() }
        }
      }, "sp-acoustic-chirp").apply {
        isDaemon = true
        start()
      }
      true
    }.getOrDefault(false)
  }

  /**
   * Opt-in single-frame Front or Rear camera optical sample (Y/U/V -> RGB & dominant optical λ).
   * Closes the camera immediately after one frame so battery & camera hardware stay free.
   */
  @SuppressLint("MissingPermission")
  fun captureSingleOpticalSample(
    context: Context,
    preferFront: Boolean,
    onResult: (OpticalFrameSample?) -> Unit,
  ) {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
      onResult(null)
      return
    }
    val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    if (cm == null) {
      onResult(null)
      return
    }
    val targetFacing = if (preferFront) "FRONT" else "REAR"
    val profile = probeCameras(context).firstOrNull { it.facing == targetFacing }
      ?: probeCameras(context).firstOrNull()
    if (profile == null) {
      onResult(null)
      return
    }

    val thread = HandlerThread("sp-optical-sample").apply { start() }
    val handler = Handler(thread.looper)
    val reader = ImageReader.newInstance(160, 120, ImageFormat.YUV_420_888, 2)
    var completed = false

    fun finish(device: CameraDevice?, sample: OpticalFrameSample?) {
      if (completed) return
      completed = true
      runCatching { device?.close() }
      runCatching { reader.close() }
      runCatching { thread.quitSafely() }
      onResult(sample)
    }

    reader.setOnImageAvailableListener({ r ->
      val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
      val sample =
        try {
          val yBuf = img.planes[0].buffer
          val uBuf = img.planes[1].buffer
          val vBuf = img.planes[2].buffer
          val yStep = max(1, yBuf.remaining() / 256)
          var ySum = 0.0
          var yCount = 0
          var idx = 0
          while (idx < yBuf.remaining()) {
            ySum += (yBuf.get(idx).toInt() and 0xFF)
            yCount++
            idx += yStep
          }
          val uStep = max(1, uBuf.remaining() / 128)
          var uSum = 0.0
          var uCount = 0
          idx = 0
          while (idx < uBuf.remaining()) {
            uSum += (uBuf.get(idx).toInt() and 0xFF)
            uCount++
            idx += uStep
          }
          val vStep = max(1, vBuf.remaining() / 128)
          var vSum = 0.0
          var vCount = 0
          idx = 0
          while (idx < vBuf.remaining()) {
            vSum += (vBuf.get(idx).toInt() and 0xFF)
            vCount++
            idx += vStep
          }
          val yMean = if (yCount > 0) (ySum / yCount).toFloat() else 0f
          val uMean = if (uCount > 0) (uSum / uCount).toFloat() - 128f else 0f
          val vMean = if (vCount > 0) (vSum / vCount).toFloat() - 128f else 0f
          val red = (yMean + 1.402f * vMean).coerceIn(0f, 255f)
          val green = (yMean - 0.344136f * uMean - 0.714136f * vMean).coerceIn(0f, 255f)
          val blue = (yMean + 1.772f * uMean).coerceIn(0f, 255f)
          val (nm, band) = estimateOpticalWavelengthFromRgb(red, green, blue)
          OpticalFrameSample(
            cameraId = profile.cameraId,
            facing = profile.facing,
            meanLuma = yMean,
            redMean = red,
            greenMean = green,
            blueMean = blue,
            dominantWavelengthNm = nm,
            spectralBand = band,
            capturedAtMs = System.currentTimeMillis(),
          )
        } catch (_: Throwable) {
          null
        } finally {
          runCatching { img.close() }
        }
      finish(null, sample)
    }, handler)

    try {
      cm.openCamera(
        profile.cameraId,
        object : CameraDevice.StateCallback() {
          override fun onOpened(camera: CameraDevice) {
            try {
              @Suppress("DEPRECATION")
              camera.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                  override fun onConfigured(session: CameraCaptureSession) {
                    try {
                      val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                      }
                      session.capture(req.build(), null, handler)
                      handler.postDelayed({ finish(camera, null) }, 3_000L)
                    } catch (_: Throwable) {
                      finish(camera, null)
                    }
                  }

                  override fun onConfigureFailed(session: CameraCaptureSession) {
                    finish(camera, null)
                  }
                },
                handler,
              )
            } catch (_: Throwable) {
              finish(camera, null)
            }
          }

          override fun onDisconnected(camera: CameraDevice) = finish(camera, null)
          override fun onError(camera: CameraDevice, error: Int) = finish(camera, null)
        },
        handler,
      )
    } catch (_: Throwable) {
      finish(null, null)
    }
  }
}
