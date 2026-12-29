package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
enum class WallProvenance(val shortTag: String, val accentHex: Long) {
  DEPTH_LIDAR("LIDAR/DEPTH", 0xFF00E5FFL),
  SONIC_ECHO("SONIC", 0xFF5CC896L),
  WIFI_ATTENUATION("WI-FI λ", 0xFFFFB020L),
  MANUAL_TRACE("TRACE", 0xFF00E5FFL),
  PROPERTY_GPS_BOUNDARY("PROPERTY", 0xFF8BE9FDL),
}

@Serializable
data class WireframeWallSegment(
  val id: String,
  val label: String,
  val zone: String = "House",
  val x1Meters: Double,
  val y1Meters: Double,
  val x2Meters: Double,
  val y2Meters: Double,
  val baseZMeters: Double = 0.0,
  val heightZMeters: Double = 2.6,
  val provenance: WallProvenance = WallProvenance.MANUAL_TRACE,
  val confidence: Float = 0.7f,
  val materialHint: String = "UNKNOWN",
  val timestampMs: Long = System.currentTimeMillis(),
  val sourceNode: String = "mobile-edge-node",
  val detailNote: String = "",
)

@Serializable
data class SpatialFrame4D(
  val timestampMs: Long,
  val wallCount: Int,
  val peerCount: Int,
  val summary: String,
)

data class DepthSensorCapability(
  val hasDepthLidar: Boolean = false,
  val depthCameraIds: List<String> = emptyList(),
  val statusLabel: String = "PROBING DEPTH/LIDAR...",
)

data class SonicEchoResult(
  val ok: Boolean,
  val distanceMeters: Double? = null,
  val echoLatencyMs: Double? = null,
  val snrRatio: Double? = null,
  val wall: WireframeWallSegment? = null,
  val message: String,
)

data class WireframeStructureState(
  val walls: List<WireframeWallSegment> = emptyList(),
  val frames4D: List<SpatialFrame4D> = emptyList(),
  val depthCapability: DepthSensorCapability = DepthSensorCapability(),
  val lastStatusMessage: String = "",
)

/**
 * Multi-modal 3D/4D wireframe house & property wall reconstruction engine:
 * - Probes hardware Camera2 Depth/ToF/LiDAR honestly (never fabricates depth hardware).
 * - Runs active sonic echolocation (2.6 kHz chirp + impulse envelope return) along live compass azimuth.
 * - Estimates RF partition walls from 2.4 GHz (λ=12.5cm) vs 5 GHz (λ=5.2cm) Wi-Fi excess attenuation.
 * - Builds exact room/barn wireframes & 4D temporal snapshots synced into the shared Knowledge Brain.
 */
object WireframeStructureEngine {
  private const val SPEED_OF_SOUND_MPS = 343.0

  fun probeDepthHardware(context: Context): DepthSensorCapability {
    val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
      ?: return DepthSensorCapability(false, emptyList(), "NO CAMERA SERVICE")
    val depthIds = mutableListOf<String>()
    runCatching {
      for (id in cm.cameraIdList) {
        val chars = cm.getCameraCharacteristics(id)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasDepthCap = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val formats = map?.outputFormats ?: IntArray(0)
        val hasDepthFmt = formats.contains(ImageFormat.DEPTH16) || formats.contains(ImageFormat.DEPTH_POINT_CLOUD)
        if (hasDepthCap || hasDepthFmt) {
          depthIds.add(id)
        }
      }
    }
    return if (depthIds.isNotEmpty()) {
      DepthSensorCapability(
        hasDepthLidar = true,
        depthCameraIds = depthIds,
        statusLabel = "HARDWARE DEPTH/TOF READY (CAM ${depthIds.joinToString(",")})",
      )
    } else {
      DepthSensorCapability(
        hasDepthLidar = false,
        depthCameraIds = emptyList(),
        statusLabel = "NO HW LIDAR ON THIS PHONE — USING SONIC + WI-FI λ + TRACE",
      )
    }
  }

  /** Pure-JVM helper: builds a perpendicular wireframe wall at distanceMeters along azimuthDeg. */
  fun createDirectionalWallSegment(
    originX: Double,
    originY: Double,
    azimuthDeg: Double,
    distanceMeters: Double,
    spanWidthMeters: Double = 2.4,
    heightMeters: Double = 2.6,
    provenance: WallProvenance,
    confidence: Float,
    label: String,
    zone: String = "House",
    sourceNode: String = "mobile-edge-node",
    detailNote: String = "",
    timestampMs: Long = System.currentTimeMillis(),
  ): WireframeWallSegment {
    val rad = azimuthDeg * (PI / 180.0)
    // Compass azimuth: 0° = +Y (North), 90° = +X (East)
    val nx = sin(rad)
    val ny = cos(rad)
    val cx = originX + nx * distanceMeters
    val cy = originY + ny * distanceMeters
    // Perpendicular unit vector along wall face
    val tx = -ny
    val ty = nx
    val half = spanWidthMeters / 2.0
    return WireframeWallSegment(
      id = "wall-${UUID.randomUUID().toString().take(8)}",
      label = label,
      zone = zone,
      x1Meters = cx - tx * half,
      y1Meters = cy - ty * half,
      x2Meters = cx + tx * half,
      y2Meters = cy + ty * half,
      baseZMeters = 0.0,
      heightZMeters = heightMeters,
      provenance = provenance,
      confidence = confidence.coerceIn(0.05f, 1.0f),
      materialHint = if (provenance == WallProvenance.WIFI_ATTENUATION) "RF_BARRIER" else "SURFACE",
      timestampMs = timestampMs,
      sourceNode = sourceNode,
      detailNote = detailNote,
    )
  }

  /** Builds a 4-wall closed room or barn wireframe footprint. */
  fun buildRoomBoxWalls(
    centerX: Double,
    centerY: Double,
    widthMeters: Double,
    depthMeters: Double,
    heightMeters: Double = 2.6,
    roomLabel: String = "Room",
    zone: String = "House",
    sourceNode: String = "mobile-edge-node",
    provenance: WallProvenance = WallProvenance.MANUAL_TRACE,
    timestampMs: Long = System.currentTimeMillis(),
  ): List<WireframeWallSegment> {
    val hw = widthMeters.coerceIn(1.0, 200.0) / 2.0
    val hd = depthMeters.coerceIn(1.0, 200.0) / 2.0
    val x0 = centerX - hw
    val x1 = centerX + hw
    val y0 = centerY - hd
    val y1 = centerY + hd
    val sides = listOf(
      Triple("$roomLabel North", x0 to y1, x1 to y1),
      Triple("$roomLabel East", x1 to y1, x1 to y0),
      Triple("$roomLabel South", x1 to y0, x0 to y0),
      Triple("$roomLabel West", x0 to y0, x0 to y1),
    )
    return sides.map { (lbl, p1, p2) ->
      WireframeWallSegment(
        id = "wall-${UUID.randomUUID().toString().take(8)}",
        label = lbl,
        zone = zone,
        x1Meters = p1.first,
        y1Meters = p1.second,
        x2Meters = p2.first,
        y2Meters = p2.second,
        baseZMeters = 0.0,
        heightZMeters = heightMeters,
        provenance = provenance,
        confidence = if (provenance == WallProvenance.MANUAL_TRACE) 0.95f else 0.75f,
        materialHint = if (zone.contains("barn", ignoreCase = true)) "BARN_WALL" else "INTERIOR_WALL",
        timestampMs = timestampMs,
        sourceNode = sourceNode,
        detailNote = String.format(Locale.US, "%.1fm x %.1fm x %.1fm", widthMeters, depthMeters, heightMeters),
      )
    }
  }

  /**
   * Pure-JVM sonic impulse echo detector: given a recorded mono PCM signal after a short chirp,
   * locates the strongest secondary reflection peak between 8 ms and 65 ms (1.37m - 11.1m).
   */
  fun estimateEchoDistanceFromPcm(
    samples: ShortArray,
    sampleRateHz: Int = 44_100,
    chirpDurationMs: Double = 6.0,
  ): Triple<Double, Double, Double>? {
    if (samples.size < (sampleRateHz * 0.08).toInt()) return null
    val windowSamples = max(16, (sampleRateHz * 0.002).toInt())
    val minDelaySamples = ((chirpDurationMs + 5.0) * sampleRateHz / 1000.0).toInt()
    val maxDelaySamples = minOf(samples.size - windowSamples, (65.0 * sampleRateHz / 1000.0).toInt())
    if (maxDelaySamples <= minDelaySamples) return null

    // Compute baseline RMS across tail for honest SNR gating
    var totalEnergy = 0.0
    var count = 0
    for (i in minDelaySamples until maxDelaySamples) {
      val v = samples[i].toDouble()
      totalEnergy += v * v
      count++
    }
    val noiseRms = sqrt(totalEnergy / max(1, count)).coerceAtLeast(1.0)

    var bestRms = 0.0
    var bestIdx = -1
    var idx = minDelaySamples
    while (idx + windowSamples < maxDelaySamples) {
      var winSq = 0.0
      for (k in 0 until windowSamples) {
        val v = samples[idx + k].toDouble()
        winSq += v * v
      }
      val rms = sqrt(winSq / windowSamples)
      if (rms > bestRms) {
        bestRms = rms
        bestIdx = idx
      }
      idx += windowSamples / 2
    }
    if (bestIdx < 0) return null
    val snr = bestRms / noiseRms
    if (snr < 1.35) return null
    // Walk back to the leading edge of the echo reflection burst for accurate arrival latency
    var arrivalIdx = bestIdx
    val edgeThreshold = bestRms * 0.45
    while (arrivalIdx - windowSamples / 2 >= minDelaySamples) {
      val prev = arrivalIdx - windowSamples / 2
      var prevSq = 0.0
      for (k in 0 until windowSamples) {
        val v = samples[prev + k].toDouble()
        prevSq += v * v
      }
      if (sqrt(prevSq / windowSamples) >= edgeThreshold) {
        arrivalIdx = prev
      } else {
        break
      }
    }
    val latencyMs = (arrivalIdx.toDouble() / sampleRateHz) * 1000.0
    val distanceM = (SPEED_OF_SOUND_MPS * (latencyMs / 1000.0)) / 2.0
    return Triple(distanceM, latencyMs, snr)
  }

  /**
   * Pure-JVM Wi-Fi wavelength excess attenuation wall estimator:
   * compares 5 GHz (λ=5.2cm) vs 2.4 GHz (λ=12.5cm) RSSI signals from the same SSID/environment.
   * Excess 5 GHz path loss (> 7 dB above theoretical 6.5 dB free-space frequency offset) indicates
   * a physical wall barrier between the receiver and transmitter.
   */
  fun inferWifiAttenuationWalls(
    wifiObservations: List<WifiChannelObservation>,
    originX: Double,
    originY: Double,
    azimuthDeg: Double,
    sourceNode: String,
    timestampMs: Long = System.currentTimeMillis(),
  ): List<WireframeWallSegment> {
    if (wifiObservations.isEmpty()) return emptyList()
    val grouped = wifiObservations.groupBy { it.ssidLabel.trim().lowercase(Locale.US) }
    val out = mutableListOf<WireframeWallSegment>()
    var angleOffset = 0.0
    for ((ssidKey, obs) in grouped) {
      if (ssidKey.isBlank()) continue
      val ap24 = obs.filter { it.band.contains("2.4") }.maxByOrNull { it.rssiDbm }
      val ap5 = obs.filter { it.band.contains("5") }.maxByOrNull { it.rssiDbm }
      if (ap24 != null && ap5 != null) {
        // Theoretical free-space difference between 5.2 GHz and 2.44 GHz is ~6.6 dB;
        // anything above 13 dB indicates multi-material wall attenuation on the 5.2 cm wavelength.
        val deltaDb = ap24.rssiDbm - ap5.rssiDbm
        val excessWallLossDb = deltaDb - 6.6
        if (excessWallLossDb >= 5.5) {
          // Estimate approximate distance from 2.4 GHz log-distance model (reference -40 dBm @ 1m, n=2.4)
          val estDistM = Math.pow(10.0, ((-40.0 - ap24.rssiDbm) / 24.0)).coerceIn(1.5, 12.0) * 0.65
          val wallAz = (azimuthDeg + angleOffset) % 360.0
          val conf = (0.35f + (excessWallLossDb.toFloat() / 30f)).coerceIn(0.35f, 0.80f)
          out.add(
            createDirectionalWallSegment(
              originX = originX,
              originY = originY,
              azimuthDeg = wallAz,
              distanceMeters = estDistM,
              spanWidthMeters = 3.2,
              heightMeters = 2.6,
              provenance = WallProvenance.WIFI_ATTENUATION,
              confidence = conf,
              label = "RF Wall (${ap5.ssidLabel.take(12)})",
              zone = "Wi-Fi λ Partition",
              sourceNode = sourceNode,
              detailNote = String.format(Locale.US, "5GHz(5.2cm) -%.1fdB excess loss vs 2.4GHz(12.5cm)", excessWallLossDb),
              timestampMs = timestampMs,
            ),
          )
          angleOffset += 45.0
          if (out.size >= 4) break
        }
      }
    }
    return out
  }

  /**
   * Active sonic echolocation ping using speaker chirp + mic capture (requires RECORD_AUDIO).
   */
  @SuppressLint("MissingPermission")
  suspend fun runSonicEchoWallPing(
    context: Context,
    originX: Double,
    originY: Double,
    azimuthDeg: Double,
    sourceNode: String,
  ): SonicEchoResult =
    withContext(Dispatchers.IO) {
      val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
      if (!hasMic) {
        return@withContext SonicEchoResult(ok = false, message = "RECORD_AUDIO permission required for sonic echo ping.")
      }
      val sampleRate = 44_100
      val captureSamples = (sampleRate * 0.14).toInt() // 140 ms capture window
      val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      if (minBuf <= 0) {
        return@withContext SonicEchoResult(ok = false, message = "AudioRecord unavailable on this hardware.")
      }
      val record =
        runCatching {
          AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf, captureSamples * 2),
          )
        }.getOrNull()
      if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
        runCatching { record?.release() }
        return@withContext SonicEchoResult(ok = false, message = "Microphone busy or failed to initialize.")
      }

      // Generate a crisp 6ms 2.6 kHz cosine-windowed sonar chirp (wavelength ~13.2 cm)
      val chirpSamples = (sampleRate * 0.006).toInt()
      val chirpPcm = ShortArray(chirpSamples) { i ->
        val env = 0.5 * (1.0 - cos(2.0 * PI * i / chirpSamples))
        val carrier = sin(2.0 * PI * 2600.0 * i / sampleRate)
        (env * carrier * 24_000.0).toInt().toShort()
      }
      val track =
        runCatching {
          AudioTrack.Builder()
            .setAudioAttributes(
              AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
            )
            .setAudioFormat(
              AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            )
            .setBufferSizeInBytes(chirpPcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        }.getOrNull()

      val recorded = ShortArray(captureSamples)
      try {
        record.startRecording()
        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
          track.write(chirpPcm, 0, chirpPcm.size)
          track.play()
        }
        var offset = 0
        while (offset < captureSamples) {
          val n = record.read(recorded, offset, captureSamples - offset)
          if (n <= 0) break
          offset += n
        }
      } catch (t: Throwable) {
        return@withContext SonicEchoResult(ok = false, message = "Sonic capture error: ${t.javaClass.simpleName}")
      } finally {
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
      }

      val est = estimateEchoDistanceFromPcm(recorded, sampleRateHz = sampleRate)
      if (est == null) {
        return@withContext SonicEchoResult(
          ok = false,
          message = "No crisp sonic reflection detected (try aiming perpendicular to a hard wall 1.5–8m away).",
        )
      }
      val (distM, latMs, snr) = est
      val conf = (0.35f + ((snr - 1.35) * 0.25).toFloat()).coerceIn(0.35f, 0.90f)
      val wall = createDirectionalWallSegment(
        originX = originX,
        originY = originY,
        azimuthDeg = azimuthDeg,
        distanceMeters = distM,
        spanWidthMeters = 2.4,
        heightMeters = 2.6,
        provenance = WallProvenance.SONIC_ECHO,
        confidence = conf,
        label = String.format(Locale.US, "Sonic Wall %.1fm", distM),
        zone = "Sonic Scan",
        sourceNode = sourceNode,
        detailNote = String.format(Locale.US, "2.6kHz echo %.1fms · SNR %.1fx", latMs, snr),
      )
      SonicEchoResult(
        ok = true,
        distanceMeters = distM,
        echoLatencyMs = latMs,
        snrRatio = snr,
        wall = wall,
        message = String.format(Locale.US, "Sonic wall mapped at %.2f m (echo %.1f ms, SNR %.1fx)", distM, latMs, snr),
      )
    }
}

class WireframeStructureStore(
  private val read: () -> String?,
  private val write: (String) -> Boolean,
) {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
  private val _state = MutableStateFlow(loadInitial())
  val state: StateFlow<WireframeStructureState> = _state.asStateFlow()

  private fun loadInitial(): WireframeStructureState {
    val raw = read()?.trim().orEmpty()
    if (raw.isEmpty()) return WireframeStructureState()
    return runCatching {
      val walls = json.decodeFromString<List<WireframeWallSegment>>(raw)
      val frames = walls.map { w ->
        SpatialFrame4D(w.timestampMs, walls.count { it.timestampMs <= w.timestampMs }, 0, w.label)
      }.distinctBy { it.timestampMs }.takeLast(40)
      WireframeStructureState(walls = walls, frames4D = frames)
    }.getOrDefault(WireframeStructureState())
  }

  fun setDepthCapability(cap: DepthSensorCapability) {
    _state.value = _state.value.copy(depthCapability = cap)
  }

  fun addWalls(newWalls: List<WireframeWallSegment>, statusMessage: String, peerCount: Int = 0) {
    if (newWalls.isEmpty()) {
      _state.value = _state.value.copy(lastStatusMessage = statusMessage)
      return
    }
    val merged = (_state.value.walls + newWalls).takeLast(120)
    val now = newWalls.maxOf { it.timestampMs }
    val frame = SpatialFrame4D(
      timestampMs = now,
      wallCount = merged.size,
      peerCount = peerCount,
      summary = statusMessage,
    )
    val frames = (_state.value.frames4D + frame).takeLast(40)
    runCatching { write(json.encodeToString(merged)) }
    _state.value = _state.value.copy(
      walls = merged,
      frames4D = frames,
      lastStatusMessage = statusMessage,
    )
  }

  fun wallsAtTimeFraction(fraction: Float): List<WireframeWallSegment> {
    val all = _state.value.walls
    if (all.isEmpty() || fraction >= 0.99f) return all
    val minT = all.minOf { it.timestampMs }
    val maxT = all.maxOf { it.timestampMs }
    if (maxT <= minT) return all
    val cutoff = minT + ((maxT - minT) * fraction.coerceIn(0f, 1f)).toLong()
    return all.filter { it.timestampMs <= cutoff }
  }

  fun clearWalls() {
    runCatching { write("[]") }
    _state.value = _state.value.copy(
      walls = emptyList(),
      frames4D = emptyList(),
      lastStatusMessage = "Cleared local wireframe walls.",
    )
  }

  suspend fun syncWallsToBrain(
    brainStore: DeviceKnowledgeBrainStore,
    controllerBaseUrl: String?,
    bearerToken: String?,
  ): Int {
    var count = 0
    for (w in _state.value.walls) {
      val cx = (w.x1Meters + w.x2Meters) / 2.0
      val cy = (w.y1Meters + w.y2Meters) / 2.0
      val len = sqrt((w.x2Meters - w.x1Meters) * (w.x2Meters - w.x1Meters) + (w.y2Meters - w.y1Meters) * (w.y2Meters - w.y1Meters))
      brainStore.saveAndSync(
        DeviceTagDraft(
          displayName = w.label,
          deviceType = "WIREFRAME_WALL",
          category = w.provenance.name.lowercase(Locale.US),
          transport = w.provenance.shortTag,
          rawFingerprint = "wall:${w.id}",
          locationLabel = w.zone,
          xMeters = cx,
          yMeters = cy,
          zMeters = w.heightZMeters / 2.0,
          positionProvenance = w.provenance.name.lowercase(Locale.US),
          positionVerified = w.provenance == WallProvenance.MANUAL_TRACE || w.provenance == WallProvenance.DEPTH_LIDAR,
          discoveredBy = w.sourceNode,
          taggedBy = w.sourceNode,
          notes = String.format(
            Locale.US,
            "Wireframe (%.2f,%.2f)->(%.2f,%.2f) h=%.1fm len=%.1fm %s",
            w.x1Meters,
            w.y1Meters,
            w.x2Meters,
            w.y2Meters,
            w.heightZMeters,
            len,
            w.detailNote,
          ).trim(),
          tagsCsv = "wireframe-wall,${w.provenance.shortTag.lowercase(Locale.US)},4d-map",
        ),
        controllerBaseUrl = controllerBaseUrl,
        bearerToken = bearerToken,
      )
      count++
    }
    _state.value = _state.value.copy(lastStatusMessage = "Synced $count wireframe wall(s) to shared Knowledge Brain.")
    return count
  }
}
