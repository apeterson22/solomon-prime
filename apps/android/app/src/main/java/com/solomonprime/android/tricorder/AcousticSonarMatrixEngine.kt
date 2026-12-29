package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class SonarBand(
  val label: String,
  val fStartHz: Double,
  val fEndHz: Double,
  val chirpDurationMs: Double,
  val shortTag: String,
) {
  NEAR_ULTRASONIC(
    label = "17.5–20.5 kHz Near-Ultrasonic",
    fStartHz = 17_500.0,
    fEndHz = 20_500.0,
    chirpDurationMs = 12.0,
    shortTag = "ULTRA",
  ),
  HIGH_AUDIBLE(
    label = "4.5–8.5 kHz High-Band",
    fStartHz = 4_500.0,
    fEndHz = 8_500.0,
    chirpDurationMs = 10.0,
    shortTag = "4-8kHz",
  ),
}

data class SonarEchoPeak(
  val distanceMeters: Double,
  val snrRatio: Double,
  val normalizedAmplitude: Float,
  val confidence: Float,
)

data class SonarMtiTarget(
  val id: String,
  val distanceMeters: Double,
  val azimuthDeg: Double,
  val xMeters: Double,
  val yMeters: Double,
  val zMeters: Double,
  val deltaEnergy: Float,
  val confidence: Float,
  val timestampMs: Long = System.currentTimeMillis(),
)

data class SonarPingFrame(
  val ok: Boolean,
  val band: SonarBand,
  val timestampMs: Long = System.currentTimeMillis(),
  val minRangeMeters: Double = 0.5,
  val maxRangeMeters: Double = 8.0,
  val rangeBins: List<Float> = emptyList(),
  val mtiDeltaBins: List<Float> = emptyList(),
  val echoes: List<SonarEchoPeak> = emptyList(),
  val mtiTargets: List<SonarMtiTarget> = emptyList(),
  val mappedWall: WireframeWallSegment? = null,
  val peakAcousticDb: Double? = null,
  val message: String,
)

data class Reconstructed3DObject(
  val objectId: String,
  val label: String,
  val category: String,
  val zone: String,
  val xMeters: Double,
  val yMeters: Double,
  val zMeters: Double,
  val widthMeters: Double,
  val depthMeters: Double,
  val heightMeters: Double,
  val confidence: Float,
  val sourceNodes: List<String> = emptyList(),
)

data class MotionTrackWaypoint(
  val xMeters: Double,
  val yMeters: Double,
  val zMeters: Double,
  val timestampS: Double,
)

data class LiveMotionTrack4D(
  val trackId: String,
  val zone: String,
  val modalities: List<String>,
  val confidence: Float,
  val estimatedSpeedMps: Double,
  val waypoints: List<MotionTrackWaypoint>,
)

data class Spatial4DSceneSnapshot(
  val ok: Boolean,
  val walls: List<WireframeWallSegment> = emptyList(),
  val objects: List<Reconstructed3DObject> = emptyList(),
  val motionTracks: List<LiveMotionTrack4D> = emptyList(),
  val computeNodeCount: Int = 0,
  val wallFusionAssignedNode: String = "",
  val readShardAssignedNode: String = "",
  val statusMessage: String = "",
  val fetchedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Real-world multi-phone active FMCW matched-filter sonar & Moving Target Indicator (MTI) engine.
 *
 * Physics:
 * - Emits a Hann-windowed Linear Frequency-Modulated (LFM) chirp at 48 kHz sample rate:
 *   - Near-Ultrasonic (17.5 -> 20.5 kHz, B = 3 kHz -> theoretical ΔR = c / 2B = 5.7 cm, near-silent)
 *   - High-Audible fallback (4.5 -> 8.5 kHz, B = 4 kHz -> ΔR = 4.3 cm, for older phone speakers)
 * - Decodes room reflections via quadrature matched-filter envelope correlation over 0.5m..8.0m.
 * - Subtracts the adaptive static room impulse response (MTI) to detect genuine moving targets
 *   without ever fabricating motion when the environment is still.
 */
object AcousticSonarMatrixEngine {
  const val SAMPLE_RATE_HZ = 48_000
  const val SPEED_OF_SOUND_MPS = 343.0
  const val MIN_RANGE_M = 0.5
  const val MAX_RANGE_M = 8.0
  const val RANGE_BIN_COUNT = 48

  /** Pure-JVM: generates a normalized Hann-windowed linear FMCW chirp reference in [-1, 1]. */
  fun generateLfmChirpFloat(
    band: SonarBand,
    sampleRateHz: Int = SAMPLE_RATE_HZ,
  ): FloatArray {
    val durationS = band.chirpDurationMs / 1000.0
    val count = max(32, (sampleRateHz * durationS).toInt())
    val k = (band.fEndHz - band.fStartHz) / durationS
    return FloatArray(count) { i ->
      val t = i.toDouble() / sampleRateHz
      val hann = 0.5 * (1.0 - cos(2.0 * PI * i / (count - 1).coerceAtLeast(1)))
      val phase = 2.0 * PI * (band.fStartHz * t + 0.5 * k * t * t)
      (hann * sin(phase)).toFloat()
    }
  }

  /** Pure-JVM: generates the quadrature (cosine) matched-filter pair for envelope detection. */
  fun generateLfmChirpQuadratureFloat(
    band: SonarBand,
    sampleRateHz: Int = SAMPLE_RATE_HZ,
  ): FloatArray {
    val durationS = band.chirpDurationMs / 1000.0
    val count = max(32, (sampleRateHz * durationS).toInt())
    val k = (band.fEndHz - band.fStartHz) / durationS
    return FloatArray(count) { i ->
      val t = i.toDouble() / sampleRateHz
      val hann = 0.5 * (1.0 - cos(2.0 * PI * i / (count - 1).coerceAtLeast(1)))
      val phase = 2.0 * PI * (band.fStartHz * t + 0.5 * k * t * t)
      (hann * cos(phase)).toFloat()
    }
  }

  /**
   * Pure-JVM: matched-filter cross-correlation range profile.
   * Aligns lag=0 to the direct speaker-to-mic acoustic coupling peak (within first 35ms),
   * then computes quadrature matched-filter envelope across [minRangeM..maxRangeM] in [numBins] bins.
   */
  fun computeMatchedFilterRangeProfile(
    samples: ShortArray,
    band: SonarBand,
    sampleRateHz: Int = SAMPLE_RATE_HZ,
    minRangeM: Double = MIN_RANGE_M,
    maxRangeM: Double = MAX_RANGE_M,
    numBins: Int = RANGE_BIN_COUNT,
  ): Pair<List<Float>, List<SonarEchoPeak>> {
    val refI = generateLfmChirpFloat(band, sampleRateHz)
    val refQ = generateLfmChirpQuadratureFloat(band, sampleRateHz)
    val nRef = refI.size
    val minRequired = nRef + ((2.0 * maxRangeM / SPEED_OF_SOUND_MPS) * sampleRateHz).toInt() + 16
    if (samples.size < minRequired) {
      return List(numBins) { 0f } to emptyList()
    }

    // Normalize input PCM into float [-1, 1]
    val x = FloatArray(samples.size) { samples[it].toFloat() / 32768f }

    fun corrEnvelopeAt(lag: Int): Double {
      if (lag < 0 || lag + nRef > x.size) return 0.0
      var sumI = 0.0
      var sumQ = 0.0
      for (j in 0 until nRef) {
        val v = x[lag + j].toDouble()
        sumI += v * refI[j]
        sumQ += v * refQ[j]
      }
      return hypot(sumI, sumQ) / nRef
    }

    // 1. Find direct speaker-to-mic transmit coupling onset (t0) within first 35 ms
    val directSearchEnd = min(x.size - nRef - 1, (sampleRateHz * 0.035).toInt())
    var t0Lag = 0
    var bestDirect = -1.0
    var lag = 0
    while (lag <= directSearchEnd) {
      val env = corrEnvelopeAt(lag)
      if (env > bestDirect) {
        bestDirect = env
        t0Lag = lag
      }
      lag += 4
    }
    // Refine t0 within +/- 4 samples
    for (rLag in max(0, t0Lag - 4)..min(directSearchEnd, t0Lag + 4)) {
      val env = corrEnvelopeAt(rLag)
      if (env > bestDirect) {
        bestDirect = env
        t0Lag = rLag
      }
    }

    // 2. Evaluate matched-filter range bins from minRangeM..maxRangeM relative to t0Lag
    val rawBins = DoubleArray(numBins)
    val binRanges = DoubleArray(numBins)
    val stepM = (maxRangeM - minRangeM) / (numBins - 1).coerceAtLeast(1)
    for (b in 0 until numBins) {
      val distM = minRangeM + b * stepM
      binRanges[b] = distM
      val roundTripS = (2.0 * distM) / SPEED_OF_SOUND_MPS
      val centerLag = t0Lag + (roundTripS * sampleRateHz).toInt()
      // Take max envelope within a narrow +/- 6 sample sub-window around the bin center
      var binPeak = 0.0
      for (dLag in -6..6 step 2) {
        val e = corrEnvelopeAt(centerLag + dLag)
        if (e > binPeak) binPeak = e
      }
      rawBins[b] = binPeak
    }

    // 3. Robust median noise floor estimation for honest SNR gating
    val sorted = rawBins.sorted()
    val medianFloor = sorted[sorted.size / 2].coerceAtLeast(1e-5)
    val maxVal = (rawBins.maxOrNull() ?: 0.0).coerceAtLeast(1e-5)
    val normalized = rawBins.map { (it / maxVal).toFloat().coerceIn(0f, 1f) }

    // 4. Local-maximum peak picker (strictly SNR-gated; ignores flat noise!)
    val peaks = mutableListOf<SonarEchoPeak>()
    for (b in 1 until numBins - 1) {
      val v = rawBins[b]
      if (v >= rawBins[b - 1] && v >= rawBins[b + 1]) {
        val snr = v / medianFloor
        if (snr >= 2.15 && v > 0.0012) {
          val conf = (0.35 + (snr - 2.15) * 0.14).toFloat().coerceIn(0.35f, 0.96f)
          peaks.add(
            SonarEchoPeak(
              distanceMeters = binRanges[b],
              snrRatio = snr,
              normalizedAmplitude = normalized[b],
              confidence = conf,
            ),
          )
        }
      }
    }
    val topPeaks = peaks.sortedByDescending { it.snrRatio }.take(5)
    return normalized to topPeaks
  }

  /**
   * Pure-JVM Moving Target Indicator (MTI): compares current range profile against the static
   * room baseline. Returns empty list when stationary (zero fabricated motion!).
   */
  fun computeMtiMotionTargets(
    currentBins: List<Float>,
    baselineBins: List<Float>?,
    originX: Double,
    originY: Double,
    azimuthDeg: Double,
    minRangeM: Double = MIN_RANGE_M,
    maxRangeM: Double = MAX_RANGE_M,
    timestampMs: Long = System.currentTimeMillis(),
  ): Pair<List<Float>, List<SonarMtiTarget>> {
    if (baselineBins == null || baselineBins.size != currentBins.size || currentBins.isEmpty()) {
      return List(currentBins.size) { 0f } to emptyList()
    }
    val deltas = FloatArray(currentBins.size) { i -> abs(currentBins[i] - baselineBins[i]) }
    val sorted = deltas.sorted()
    val medianDelta = sorted[sorted.size / 2].coerceAtLeast(0.02f)
    val rad = azimuthDeg * (PI / 180.0)
    val stepM = (maxRangeM - minRangeM) / (currentBins.size - 1).coerceAtLeast(1)

    val targets = mutableListOf<SonarMtiTarget>()
    for (i in 1 until deltas.size - 1) {
      val d = deltas[i]
      if (d >= deltas[i - 1] && d >= deltas[i + 1] && d >= 0.22f && d >= medianDelta * 2.5f) {
        val distM = minRangeM + i * stepM
        val conf = (0.45f + d * 0.6f).coerceIn(0.45f, 0.96f)
        targets.add(
          SonarMtiTarget(
            id = "mti-${i}-${timestampMs % 10000}",
            distanceMeters = distM,
            azimuthDeg = azimuthDeg,
            xMeters = originX + sin(rad) * distM,
            yMeters = originY + cos(rad) * distM,
            zMeters = 1.1,
            deltaEnergy = d,
            confidence = conf,
            timestampMs = timestampMs,
          ),
        )
      }
    }
    return deltas.toList() to targets.sortedByDescending { it.deltaEnergy }.take(3)
  }

  /** Exponential moving average update for the static room impulse baseline. */
  fun updateStaticBaseline(
    previous: List<Float>?,
    current: List<Float>,
    alpha: Float = 0.20f,
  ): List<Float> {
    if (previous == null || previous.size != current.size) return current
    val a = alpha.coerceIn(0.05f, 0.5f)
    return List(current.size) { i -> previous[i] * (1f - a) + current[i] * a }
  }

  /**
   * Executes one real active FMCW sonar ping on Android audio hardware (48 kHz mono),
   * computes matched-filter echoes & MTI motion targets, and maps the strongest wall reflection.
   */
  @SuppressLint("MissingPermission")
  suspend fun runFmcwSonarPing(
    context: Context,
    band: SonarBand,
    originX: Double,
    originY: Double,
    azimuthDeg: Double,
    sourceNode: String,
    previousBaseline: List<Float>?,
  ): SonarPingFrame =
    withContext(Dispatchers.IO) {
      val hasMic =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
          PackageManager.PERMISSION_GRANTED
      if (!hasMic) {
        return@withContext SonarPingFrame(
          ok = false,
          band = band,
          message = "RECORD_AUDIO permission required for active FMCW sonar sweep.",
        )
      }

      val sampleRate = SAMPLE_RATE_HZ
      val captureSamples = (sampleRate * 0.13).toInt() // 130 ms covers 35ms onset + 8.0m round-trip (47ms) + chirp
      val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      if (minBuf <= 0) {
        return@withContext SonarPingFrame(ok = false, band = band, message = "48 kHz AudioRecord unavailable.")
      }
      val record =
        runCatching {
          AudioRecord(
            MediaRecorder.AudioSource.UNPROCESSED,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf, captureSamples * 2),
          )
        }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
          ?: runCatching {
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
        return@withContext SonarPingFrame(ok = false, band = band, message = "Microphone busy or failed to initialize.")
      }

      val chirpFloat = generateLfmChirpFloat(band, sampleRate)
      val chirpPcm = ShortArray(chirpFloat.size) { i -> (chirpFloat[i] * 28_000f).toInt().coerceIn(-32767, 32767).toShort() }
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
        return@withContext SonarPingFrame(
          ok = false,
          band = band,
          message = "Sonar audio error: ${t.javaClass.simpleName}",
        )
      } finally {
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
      }

      // Compute RMS acoustic dB (relative SPL estimate)
      var sq = 0.0
      for (s in recorded) {
        val v = s.toDouble() / 32768.0
        sq += v * v
      }
      val rms = sqrt(sq / max(1, recorded.size)).coerceAtLeast(1e-6)
      val acousticDb = (90.0 + 20.0 * (ln(rms) / ln(10.0))).coerceIn(20.0, 110.0)

      val (bins, peaks) = computeMatchedFilterRangeProfile(recorded, band, sampleRate)
      val (mtiDeltas, mtiTargets) = computeMtiMotionTargets(
        currentBins = bins,
        baselineBins = previousBaseline,
        originX = originX,
        originY = originY,
        azimuthDeg = azimuthDeg,
      )

      val strongest = peaks.firstOrNull()
      val mappedWall = strongest?.let { pk ->
        WireframeStructureEngine.createDirectionalWallSegment(
          originX = originX,
          originY = originY,
          azimuthDeg = azimuthDeg,
          distanceMeters = pk.distanceMeters,
          spanWidthMeters = 2.4,
          heightMeters = 2.6,
          provenance = WallProvenance.SONIC_ECHO,
          confidence = pk.confidence,
          label = String.format(Locale.US, "Sonar %s %.1fm", band.shortTag, pk.distanceMeters),
          zone = "House",
          sourceNode = sourceNode,
          detailNote = String.format(
            Locale.US,
            "%s FMCW · %.2fm · SNR %.1fx · %d echo(es)",
            band.shortTag,
            pk.distanceMeters,
            pk.snrRatio,
            peaks.size,
          ),
        )
      }

      val summary = buildString {
        if (strongest != null) {
          append(String.format(Locale.US, "SONAR [%s]: %.2fm wall (SNR %.1fx, %d echoes)", band.shortTag, strongest.distanceMeters, strongest.snrRatio, peaks.size))
        } else {
          append("SONAR [${band.shortTag}]: quiet return (aim at hard surface 0.5–8m or switch to 4-8kHz)")
        }
        if (mtiTargets.isNotEmpty()) {
          append(String.format(Locale.US, " · MTI MOTION @ %.1fm", mtiTargets.first().distanceMeters))
        }
      }

      SonarPingFrame(
        ok = true,
        band = band,
        rangeBins = bins,
        mtiDeltaBins = mtiDeltas,
        echoes = peaks,
        mtiTargets = mtiTargets,
        mappedWall = mappedWall,
        peakAcousticDb = acousticDb,
        message = summary,
      )
    }
}

/**
 * HTTP client syncing live walls, sonar/RF motion signals, and the fused 4D House Scene
 * with SolomonPrime controller's `/api/v1/spatial/` distributed compute API.
 */
object Spatial4DControllerClient {
  private val json = Json { ignoreUnknownKeys = true }
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(10, TimeUnit.SECONDS)
      .writeTimeout(10, TimeUnit.SECONDS)
      .build()

  private fun validBaseUrl(raw: String?): String? {
    val clean = raw?.trim()?.trimEnd('/').orEmpty()
    if (clean.isEmpty()) return null
    if (!clean.startsWith("https://") && !clean.startsWith("http://")) return null
    return clean
  }

  private fun addAuth(builder: Request.Builder, bearerToken: String?): Request.Builder {
    val tok = bearerToken?.trim().orEmpty()
    if (tok.isNotEmpty()) builder.header("Authorization", "Bearer $tok")
    return builder
  }

  suspend fun upsertWallAndFuse(
    wall: WireframeWallSegment,
    controllerBaseUrl: String?,
    bearerToken: String?,
    gpsLat: Double? = null,
    gpsLon: Double? = null,
  ): Boolean =
    withContext(Dispatchers.IO) {
      val base = validBaseUrl(controllerBaseUrl) ?: return@withContext false
      val provStr =
        when (wall.provenance) {
          WallProvenance.DEPTH_LIDAR -> "depth_lidar"
          WallProvenance.SONIC_ECHO -> "sonic_echo"
          WallProvenance.WIFI_ATTENUATION -> "wifi_attenuation"
          WallProvenance.PROPERTY_GPS_BOUNDARY -> "property_gps_boundary"
          WallProvenance.MANUAL_TRACE -> "manual_trace"
        }
      val payload =
        buildJsonObject {
          put("wall_id", wall.id)
          put("label", wall.label)
          put("zone", wall.zone)
          put("x1", wall.x1Meters)
          put("y1", wall.y1Meters)
          put("x2", wall.x2Meters)
          put("y2", wall.y2Meters)
          put("base_z", wall.baseZMeters)
          put("height_z", wall.heightZMeters)
          put("provenance", provStr)
          put("confidence", wall.confidence.toDouble())
          put("material_hint", wall.materialHint)
          put("source_node", wall.sourceNode)
          put("detail_note", wall.detailNote)
          if (gpsLat != null && gpsLon != null) {
            put("gps_lat", gpsLat)
            put("gps_lon", gpsLon)
          }
        }.toString()
      val okUpsert =
        runCatching {
          val req =
            addAuth(
              Request.Builder()
                .url("$base/api/v1/spatial/walls/upsert")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())),
              bearerToken,
            ).build()
          httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
      if (!okUpsert) return@withContext false

      // Trigger distributed wall fusion asynchronously on the spatial compute cluster
      runCatching {
        val fuseBody = buildJsonObject { put("zone", wall.zone) }.toString()
        val req =
          addAuth(
            Request.Builder()
              .url("$base/api/v1/spatial/walls/fuse")
              .post(fuseBody.toRequestBody("application/json; charset=utf-8".toMediaType())),
            bearerToken,
          ).build()
        httpClient.newCall(req).execute().use { it.isSuccessful }
      }.getOrDefault(true)
    }

  suspend fun ingestLiveSignal(
    controllerBaseUrl: String?,
    bearerToken: String?,
    nodeId: String,
    zone: String,
    targetKey: String,
    rssiDbm: Double? = null,
    emfUt: Double? = null,
    acousticDb: Double? = null,
    vibrationG: Double? = null,
    xMeters: Double? = null,
    yMeters: Double? = null,
    zMeters: Double? = null,
  ): Boolean =
    withContext(Dispatchers.IO) {
      val base = validBaseUrl(controllerBaseUrl) ?: return@withContext false
      val body =
        buildJsonObject {
          put("node_id", nodeId)
          put("zone", zone)
          put("target_key", targetKey)
          if (rssiDbm != null) put("rssi_dbm", rssiDbm)
          if (emfUt != null) put("emf_ut", emfUt)
          if (acousticDb != null) put("acoustic_db", acousticDb)
          if (vibrationG != null) put("vibration_g", vibrationG)
          if (xMeters != null) put("x_m", xMeters)
          if (yMeters != null) put("y_m", yMeters)
          if (zMeters != null) put("z_m", zMeters)
        }.toString()
      runCatching {
        val req =
          addAuth(
            Request.Builder()
              .url("$base/api/v1/spatial/signals/ingest")
              .post(body.toRequestBody("application/json; charset=utf-8".toMediaType())),
            bearerToken,
          ).build()
        httpClient.newCall(req).execute().use { it.isSuccessful }
      }.getOrDefault(false)
    }

  suspend fun fetchScene4D(
    controllerBaseUrl: String?,
    bearerToken: String?,
    zone: String? = null,
  ): Spatial4DSceneSnapshot =
    withContext(Dispatchers.IO) {
      val base = validBaseUrl(controllerBaseUrl)
        ?: return@withContext Spatial4DSceneSnapshot(ok = false, statusMessage = "Controller URL not configured.")
      val url = if (!zone.isNullOrBlank()) "$base/api/v1/spatial/scene4d?zone=$zone" else "$base/api/v1/spatial/scene4d"
      runCatching {
        val req = addAuth(Request.Builder().url(url).get(), bearerToken).build()
        httpClient.newCall(req).execute().use { resp ->
          val text = resp.body?.string().orEmpty()
          if (!resp.isSuccessful) {
            return@use Spatial4DSceneSnapshot(ok = false, statusMessage = "4D Scene HTTP ${resp.code}")
          }
          parseScene4DJson(text)
        }
      }.getOrElse { t ->
        Spatial4DSceneSnapshot(ok = false, statusMessage = "4D Scene sync error: ${t.javaClass.simpleName}")
      }
    }

  /** Pure-JVM parser for `/api/v1/spatial/scene4d` JSON response. */
  fun parseScene4DJson(rawJson: String): Spatial4DSceneSnapshot {
    val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
      ?: return Spatial4DSceneSnapshot(ok = false, statusMessage = "Invalid 4D scene JSON")
    val scene = root["scene"]?.jsonObject ?: root

    val walls = (scene["walls"] as? JsonArray).orEmpty().mapNotNull { el ->
      val o = el as? JsonObject ?: return@mapNotNull null
      val x1 = o["x1"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
      val y1 = o["y1"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
      val x2 = o["x2"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
      val y2 = o["y2"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
      val provRaw = o["provenance"]?.jsonPrimitive?.content.orEmpty().lowercase(Locale.US)
      val prov = when {
        provRaw.contains("depth") || provRaw.contains("lidar") -> WallProvenance.DEPTH_LIDAR
        provRaw.contains("sonic") -> WallProvenance.SONIC_ECHO
        provRaw.contains("wifi") -> WallProvenance.WIFI_ATTENUATION
        provRaw.contains("property") || provRaw.contains("gps") -> WallProvenance.PROPERTY_GPS_BOUNDARY
        else -> WallProvenance.MANUAL_TRACE
      }
      val obsS = o["observed_at_s"]?.jsonPrimitive?.doubleOrNull
      WireframeWallSegment(
        id = o["wall_id"]?.jsonPrimitive?.content ?: "brain-wall",
        label = o["label"]?.jsonPrimitive?.content ?: "Fused Wall",
        zone = o["zone"]?.jsonPrimitive?.content ?: "House",
        x1Meters = x1,
        y1Meters = y1,
        x2Meters = x2,
        y2Meters = y2,
        baseZMeters = o["base_z"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        heightZMeters = o["height_z"]?.jsonPrimitive?.doubleOrNull ?: 2.6,
        provenance = prov,
        confidence = (o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.75).toFloat(),
        materialHint = o["material_hint"]?.jsonPrimitive?.content ?: "FUSED_STRUCTURE",
        timestampMs = if (obsS != null) (obsS * 1000.0).toLong() else System.currentTimeMillis(),
        sourceNode = o["source_node"]?.jsonPrimitive?.content ?: "distributed-brain",
        detailNote = o["detail_note"]?.jsonPrimitive?.content ?: "",
      )
    }

    val objects = (scene["objects"] as? JsonArray).orEmpty().mapNotNull { el ->
      val o = el as? JsonObject ?: return@mapNotNull null
      val center = o["center_m"] as? JsonObject
      val dims = o["dimensions_m"] as? JsonObject
      val xM = o["x_m"]?.jsonPrimitive?.doubleOrNull ?: center?.get("x")?.jsonPrimitive?.doubleOrNull ?: 0.0
      val yM = o["y_m"]?.jsonPrimitive?.doubleOrNull ?: center?.get("y")?.jsonPrimitive?.doubleOrNull ?: 0.0
      val zM = o["z_m"]?.jsonPrimitive?.doubleOrNull ?: center?.get("z")?.jsonPrimitive?.doubleOrNull ?: 0.5
      val wM = dims?.get("width")?.jsonPrimitive?.doubleOrNull ?: o["width_m"]?.jsonPrimitive?.doubleOrNull ?: 0.55
      val dM = dims?.get("depth")?.jsonPrimitive?.doubleOrNull ?: o["depth_m"]?.jsonPrimitive?.doubleOrNull ?: 0.45
      val hM = dims?.get("height")?.jsonPrimitive?.doubleOrNull ?: o["height_m"]?.jsonPrimitive?.doubleOrNull ?: 0.85
      val sources = (o["source_nodes"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.content }
      Reconstructed3DObject(
        objectId = o["object_id"]?.jsonPrimitive?.content ?: "obj",
        label = o["label"]?.jsonPrimitive?.content ?: "Object",
        category = o["object_class"]?.jsonPrimitive?.content ?: o["category"]?.jsonPrimitive?.content ?: "DEVICE",
        zone = o["zone"]?.jsonPrimitive?.content ?: "House",
        xMeters = xM,
        yMeters = yM,
        zMeters = zM,
        widthMeters = wM,
        depthMeters = dM,
        heightMeters = hM,
        confidence = (o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.7).toFloat(),
        sourceNodes = sources,
      )
    }

    val tracks = (scene["motion_tracks"] as? JsonArray).orEmpty().mapNotNull { el ->
      val o = el as? JsonObject ?: return@mapNotNull null
      val wps = (o["waypoints"] as? JsonArray).orEmpty().mapNotNull { wEl ->
        val w = wEl as? JsonObject ?: return@mapNotNull null
        MotionTrackWaypoint(
          xMeters = w["x_m"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null,
          yMeters = w["y_m"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null,
          zMeters = w["z_m"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
          timestampS = w["t_s"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        )
      }
      if (wps.isEmpty()) return@mapNotNull null
      LiveMotionTrack4D(
        trackId = o["track_id"]?.jsonPrimitive?.content ?: "motion",
        zone = o["zone"]?.jsonPrimitive?.content ?: "House",
        modalities = (o["modalities"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content },
        confidence = (o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.6).toFloat(),
        estimatedSpeedMps = o["estimated_speed_mps"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        waypoints = wps,
      )
    }

    val cluster = scene["compute_cluster"] as? JsonObject
    val nodeCount = (cluster?.get("nodes") as? JsonArray)?.size ?: 0
    val wallNode = (cluster?.get("wall_fusion_route") as? JsonObject)?.get("assigned_node_id")?.jsonPrimitive?.content.orEmpty()
    val readNode = (cluster?.get("read_shard_route") as? JsonObject)?.get("assigned_node_id")?.jsonPrimitive?.content.orEmpty()

    return Spatial4DSceneSnapshot(
      ok = true,
      walls = walls,
      objects = objects,
      motionTracks = tracks,
      computeNodeCount = nodeCount,
      wallFusionAssignedNode = wallNode,
      readShardAssignedNode = readNode,
      statusMessage = "4D BRAIN SYNCED: ${walls.size} walls · ${objects.size} objects · ${tracks.size} motion tracks · $nodeCount compute nodes",
    )
  }
}
