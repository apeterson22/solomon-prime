package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import androidx.core.util.isNotEmpty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class TricorderLiveTelemetry(
  val capabilities: DeviceHardwareCapabilities = DeviceHardwareCapabilities(),
  val cameraProfiles: List<CameraSensorProfile> = emptyList(),
  val lastOpticalSample: OpticalFrameSample? = null,
  val selectedCameraFacing: String = "REAR",
  val accelXyz: FloatArray = floatArrayOf(0f, 0f, 0f),
  val vibrationSpikeG: Float = 0f,
  val gyroXyz: FloatArray = floatArrayOf(0f, 0f, 0f),
  val magXyz: FloatArray = floatArrayOf(0f, 0f, 0f),
  val azimuthDeg: Float? = null,
  val pitchDeg: Float? = null,
  val rollDeg: Float? = null,
  val pressureHpa: Float? = null,
  val altitudeMeters: Float? = null,
  val relativeAltitudeMeters: Float? = null,
  val gpsLatitude: Double? = null,
  val gpsLongitude: Double? = null,
  val gpsAltitudeMeters: Double? = null,
  val gpsAccuracyMeters: Float? = null,
  val gpsFixTimeMs: Long? = null,
  val ambientLux: Float? = null,
  val proximityCm: Float? = null,
  val heartRateBpm: Float? = null,
  val batteryPct: Int = 0,
  val batteryVoltageMv: Int = 0,
  val batteryTempC: Double = 0.0,
  val batteryCharging: Boolean = false,
  val batteryOverTempAlert: Boolean = false,
  val ambientDbSpl: Float? = null,
  val acousticPeakHz: Float? = null,
  val acousticWavelengthM: Float? = null,
  val acousticBandLevels: List<Float> = emptyList(),
  val ambientAudioEnabled: Boolean = false,
  val bleScanEnabled: Boolean = false,
  val sensorReadingsEnabled: Boolean = false,
  val lastNfcTagUid: String? = null,
  val emSpectrum: EmSpectrumSnapshot = EmSpectrumSnapshot(),
)

/**
 * Unified Tricorder Prime live sensor fusion, EM spectrum, passive Wi-Fi/BLE,
 * approval-gated IR blaster, opt-in Audio dB/TTS chime & NFC controller.
 */
class TricorderSensorController(private val appContext: Context) : SensorEventListener {
  private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
  private val wifiManager = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  private val irManager = appContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
  private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

  private val capabilities = DeviceHardwareCapabilities.probe(appContext)
  private val cameraProfiles = CameraAndAcousticAnalyzer.probeCameras(appContext)
  private val _telemetry = MutableStateFlow(
    TricorderLiveTelemetry(capabilities = capabilities, cameraProfiles = cameraProfiles),
  )
  val telemetry: StateFlow<TricorderLiveTelemetry> = _telemetry.asStateFlow()

  private val lastAccel = FloatArray(3)
  private val lastMag = FloatArray(3)
  private var hasAccelSample = false
  private var hasMagSample = false

  fun setSelectedCameraFacing(facing: String) {
    val norm = if (facing.equals("FRONT", ignoreCase = true)) "FRONT" else "REAR"
    _telemetry.value = _telemetry.value.copy(selectedCameraFacing = norm)
  }

  fun sampleCameraOpticalSpectrum(preferFront: Boolean, onDone: (OpticalFrameSample?) -> Unit = {}) {
    setSelectedCameraFacing(if (preferFront) "FRONT" else "REAR")
    CameraAndAcousticAnalyzer.captureSingleOpticalSample(appContext, preferFront) { sample ->
      if (sample != null) {
        _telemetry.value = _telemetry.value.copy(lastOpticalSample = sample)
      }
      onDone(sample)
    }
  }

  fun emitAcousticCalibrationChirp(): Boolean = CameraAndAcousticAnalyzer.emitAcousticCalibrationChirp()

  fun buildLocalMeshPacket(): PeerMeshTelemetryPacket {
    val cur = _telemetry.value
    val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
    return PeerMeshTelemetryPacket(
      nodeLabel = "${Build.MANUFACTURER.orEmpty()} $model".trim(),
      model = model,
      timestampMs = System.currentTimeMillis(),
      azimuthDeg = cur.azimuthDeg,
      pitchDeg = cur.pitchDeg,
      rollDeg = cur.rollDeg,
      cameraFacing = cur.selectedCameraFacing,
      opticalWavelengthNm = cur.lastOpticalSample?.dominantWavelengthNm,
      opticalLuma = cur.lastOpticalSample?.meanLuma,
      acousticDbSpl = cur.ambientDbSpl,
      acousticPeakHz = cur.acousticPeakHz,
      acousticWavelengthM = cur.acousticWavelengthM,
      relativeAltitudeMeters = cur.relativeAltitudeMeters,
      latitude = cur.gpsLatitude,
      longitude = cur.gpsLongitude,
      gpsAccuracyMeters = cur.gpsAccuracyMeters,
      emfUt = cur.emSpectrum.emfMagnitudeUt,
      batteryPct = cur.batteryPct,
    )
  }

  private val running = AtomicBoolean(false)
  private val sensorsActive = AtomicBoolean(false)
  private val relativeAltitude = RelativeAltitudeCalibration()
  private var pressureObservedAtMs: Long? = null
  private val magHistory = ArrayDeque<Float>(64)
  private val scanTimestamps = ArrayDeque<Long>(8)
  private val bleSeen = ConcurrentHashMap<String, BleBeaconObservation>()
  private var cachedContactNames: List<String> = emptyList()
  private var cachedAliases: Map<String, String> = emptyMap()
  private var bleCallback: ScanCallback? = null

  fun assignBleContactAlias(runtimeAddress: String, contactLabel: String) {
    BleMetadataAndContactMapper.saveLocalAlias(appContext, runtimeAddress, contactLabel)
    cachedAliases = BleMetadataAndContactMapper.loadLocalAliases(appContext)
    val existing = bleSeen[runtimeAddress]
    if (existing != null) {
      val match = BleMetadataAndContactMapper.matchDeviceToContact(
        runtimeAddress = runtimeAddress,
        deviceName = existing.label,
        gattModelOrManufacturer = existing.manufacturerName,
        localAliases = cachedAliases,
        contactDisplayNames = cachedContactNames,
      )
      bleSeen[runtimeAddress] = existing.copy(
        matchedContactName = match.contactName,
        matchedContactReason = match.matchReason,
      )
      publishBleObservations()
    }
  }

  private fun publishBleObservations() {
    // Prioritize connectable signals and strongest RSSI across ALL discovered BLE devices
    val sorted = bleSeen.values
      .sortedWith(compareByDescending<BleBeaconObservation> { it.isConnectable }.thenByDescending { it.rssiDbm })
      .take(40)
    updateEm { copy(bleObservations = sorted) }
  }
  private var wifiReceiverRegistered = false
  private var audioThread: Thread? = null
  private val audioActive = AtomicBoolean(false)
  private var tts: TextToSpeech? = null
  @Volatile private var ttsReady = false

  private val wifiReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
        refreshWifiPassiveResults()
      }
    }
  }

  private val gpsListener = object : LocationListener {
    override fun onLocationChanged(location: Location) {
      applyLocationFix(location)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    @Deprecated("Required on API 24-28")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
  }

  private fun applyLocationFix(loc: Location) {
    if (!GeoCoordinateMath.isValidCoordinate(loc.latitude, loc.longitude)) return
    _telemetry.value = _telemetry.value.copy(
      gpsLatitude = loc.latitude,
      gpsLongitude = loc.longitude,
      gpsAltitudeMeters = if (loc.hasAltitude()) loc.altitude else _telemetry.value.gpsAltitudeMeters,
      gpsAccuracyMeters = if (loc.hasAccuracy()) loc.accuracy else null,
      gpsFixTimeMs = loc.time.takeIf { it > 0L } ?: System.currentTimeMillis(),
    )
  }

  @SuppressLint("MissingPermission")
  private fun startGpsUpdatesIfPermitted() {
    val lm = locationManager ?: return
    val fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    val coarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (!fine && !coarse) return
    runCatching {
      val providers = listOfNotNull(
        if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else null,
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) LocationManager.NETWORK_PROVIDER else null,
      )
      var bestLast: Location? = null
      for (p in providers) {
        val last = runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        if (last != null && (bestLast == null || last.time > bestLast.time)) {
          bestLast = last
        }
        runCatching {
          lm.requestLocationUpdates(p, 10_000L, 2.0f, gpsListener, Looper.getMainLooper())
        }
      }
      bestLast?.let { applyLocationFix(it) }
    }
  }

  fun start() {
    if (!running.compareAndSet(false, true)) return
    refreshBatterySnapshot()
    startGpsUpdatesIfPermitted()
    initTts()
  }

  fun setSensorReadingsEnabled(enable: Boolean): Boolean {
    if (!enable) {
      sensorsActive.set(false)
      sensorManager?.unregisterListener(this)
      magHistory.clear()
      relativeAltitude.clear()
      pressureObservedAtMs = null
      hasAccelSample = false
      hasMagSample = false
      val cur = _telemetry.value
      _telemetry.value = cur.copy(
        sensorReadingsEnabled = false,
        accelXyz = floatArrayOf(0f, 0f, 0f),
        vibrationSpikeG = 0f,
        gyroXyz = floatArrayOf(0f, 0f, 0f),
        magXyz = floatArrayOf(0f, 0f, 0f),
        azimuthDeg = null,
        pitchDeg = null,
        rollDeg = null,
        pressureHpa = null,
        altitudeMeters = null,
        relativeAltitudeMeters = null,
        ambientLux = null,
        proximityCm = null,
        emSpectrum = cur.emSpectrum.copy(emfMagnitudeUt = 0f, emfAnomalyDeltaUt = 0f, emfFftBins = emptyList()),
      )
      return false
    }
    if (!running.get()) return false
    if (sensorsActive.get()) return true
    sensorsActive.set(true)
    var registered = false
    val types = listOf(
      Sensor.TYPE_ACCELEROMETER,
      Sensor.TYPE_GYROSCOPE,
      Sensor.TYPE_MAGNETIC_FIELD,
      Sensor.TYPE_PRESSURE,
      Sensor.TYPE_LIGHT,
      Sensor.TYPE_PROXIMITY,
    )
    for (t in types) {
      sensorManager?.getDefaultSensor(t)?.let { sensor ->
        if (sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)) registered = true
      }
    }
    sensorsActive.set(registered)
    _telemetry.value = _telemetry.value.copy(sensorReadingsEnabled = registered)
    return registered
  }

  fun calibrateRelativeAltitude(): Boolean {
    if (!sensorsActive.get()) return false
    val observedAt = pressureObservedAtMs ?: return false
    if (SystemClock.elapsedRealtime() - observedAt !in 0..5_000) return false
    val pressure = _telemetry.value.pressureHpa ?: return false
    if (!relativeAltitude.setBaseline(pressure)) return false
    _telemetry.value = _telemetry.value.copy(relativeAltitudeMeters = 0f)
    return true
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { locationManager?.removeUpdates(gpsListener) }
    setSensorReadingsEnabled(false)
    if (wifiReceiverRegistered) {
      try {
        appContext.unregisterReceiver(wifiReceiver)
      } catch (_: IllegalArgumentException) {
      }
      wifiReceiverRegistered = false
    }
    setBleScanEnabled(false)
    bleSeen.clear()
    updateEm { copy(wifiObservations = emptyList(), bleObservations = emptyList()) }
    setAmbientDbEnabled(false)
    try {
      tts?.shutdown()
    } catch (_: Throwable) {
    }
    tts = null
    ttsReady = false
  }

  private fun initTts() {
    try {
      tts = TextToSpeech(appContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          tts?.setLanguage(Locale.US)
          tts?.setPitch(0.88f)
          tts?.setSpeechRate(1.02f)
          ttsReady = true
        }
      }
    } catch (_: Throwable) {
      ttsReady = false
    }
  }

  fun speakChimeAlert(text: String) {
    try {
      val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
      tg.startTone(ToneGenerator.TONE_PROP_ACK, 85)
    } catch (_: Throwable) {
    }
    if (ttsReady) {
      tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sp-tricorder-${System.currentTimeMillis()}")
    }
  }

  private fun registerWifiPassiveListener() {
    val hasLoc = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    if (!hasLoc) {
      updateEm { copy(wifiThrottleState = WifiThrottleState.PERMISSION_REQUIRED) }
      return
    }
    if (!wifiReceiverRegistered) {
      val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.registerReceiver(wifiReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        appContext.registerReceiver(wifiReceiver, filter)
      }
      wifiReceiverRegistered = true
    }
    refreshWifiPassiveResults()
  }

  @SuppressLint("MissingPermission")
  fun triggerPassiveSafeWifiScan(osThrottleDisabled: Boolean = false) {
    val now = System.currentTimeMillis()
    val hasLoc = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    if (hasLoc) registerWifiPassiveListener()
    val (state, waitSec) = EmSpectrumEngine.evaluateWifiThrottle(
      recentScanTimestampsMs = scanTimestamps.toList(),
      nowMs = now,
      hasPermission = hasLoc,
      osThrottleDisabledViaRoot = osThrottleDisabled,
    )
    updateEm { copy(wifiThrottleState = state, wifiNextScanEligibleInSec = waitSec) }
    if (state == WifiThrottleState.NOMINAL) {
      try {
        @Suppress("DEPRECATION")
        val ok = wifiManager?.startScan() == true
        if (ok) {
          scanTimestamps.addLast(now)
          while (scanTimestamps.size > 8) scanTimestamps.removeFirst()
        }
      } catch (_: Throwable) {
      }
    }
    refreshWifiPassiveResults()
  }

  @SuppressLint("MissingPermission")
  private fun refreshWifiPassiveResults() {
    if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) return
    val results = try {
      @Suppress("DEPRECATION")
      wifiManager?.scanResults.orEmpty()
    } catch (_: SecurityException) {
      emptyList()
    }
    val mapped = results.sortedByDescending { it.level }.take(24).map { sr ->
      @Suppress("DEPRECATION")
      val rawSsid = sr.SSID.orEmpty()
      WifiChannelObservation(
        ssidLabel = if (rawSsid.isBlank()) "<HIDDEN>" else rawSsid.take(24),
        frequencyMhz = sr.frequency,
        channel = EmSpectrumEngine.frequencyMhzToWifiChannel(sr.frequency),
        band = EmSpectrumEngine.frequencyMhzToBand(sr.frequency),
        rssiDbm = sr.level,
        encryption = EmSpectrumEngine.parseWifiEncryption(sr.capabilities.orEmpty()),
      )
    }
    updateEm { copy(wifiObservations = mapped) }
  }

  @SuppressLint("MissingPermission")
  fun setBleScanEnabled(enable: Boolean): Boolean {
    if (!capabilities.hasBle) return false
    val scanner = try {
      btManager?.adapter?.bluetoothLeScanner
    } catch (_: SecurityException) {
      null
    }
    if (enable) {
      val permOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        hasPermission(Manifest.permission.BLUETOOTH_SCAN)
      } else {
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
      }
      if (!permOk || scanner == null) return false
      bleSeen.clear()
      cachedContactNames = BleMetadataAndContactMapper.loadLocalContactNames(appContext)
      cachedAliases = BleMetadataAndContactMapper.loadLocalAliases(appContext)
      val cb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
          val dev = result?.device ?: return
          val key = try {
            dev.address
          } catch (_: SecurityException) {
            return
          } ?: return
          val record = result.scanRecord
          val advertisedName = record?.deviceName?.trim().orEmpty()
          val deviceName = try {
            dev.name?.trim().orEmpty()
          } catch (_: SecurityException) {
            ""
          }
          val label = advertisedName.ifBlank { deviceName }.take(28).ifBlank { "UNNAMED BLE" }
          val isConnectable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            result.isConnectable
          } else {
            true
          }
          val txPower = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && result.txPower != ScanResult.TX_POWER_NOT_PRESENT) {
            result.txPower
          } else {
            record?.txPowerLevel?.takeIf { it != Int.MIN_VALUE }
          }
          var mfgId: Int? = null
          val mfgData = record?.manufacturerSpecificData
          if (mfgData != null && mfgData.isNotEmpty()) {
            mfgId = mfgData.keyAt(0)
          }
          val mfgName = BleMetadataAndContactMapper.companyName(mfgId)
          val svcLabels = record?.serviceUuids.orEmpty()
            .map { BleMetadataAndContactMapper.decodeServiceUuid(it.uuid.toString()) }
            .distinct()
            .take(4)
          val category = BleMetadataAndContactMapper.inferDeviceCategory(
            deviceName = label,
            manufacturerName = mfgName,
            serviceLabels = svcLabels,
            isConnectable = isConnectable,
          )
          val contactMatch = BleMetadataAndContactMapper.matchDeviceToContact(
            runtimeAddress = key,
            deviceName = label,
            gattModelOrManufacturer = mfgName,
            localAliases = cachedAliases,
            contactDisplayNames = cachedContactNames,
          )
          bleSeen[key] = BleBeaconObservation(
            label = label,
            rssiDbm = result.rssi,
            deviceType = if (isConnectable) "CONNECTABLE" else "BEACON",
            runtimeAddress = key,
            isConnectable = isConnectable,
            connectabilityKnown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O,
            txPowerDbm = txPower,
            manufacturerId = mfgId,
            manufacturerName = mfgName,
            serviceLabels = svcLabels,
            category = category,
            matchedContactName = contactMatch.contactName,
            matchedContactReason = contactMatch.matchReason,
          )
          publishBleObservations()
        }
      }
      try {
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        bleCallback = cb
        _telemetry.value = _telemetry.value.copy(bleScanEnabled = true)
        return true
      } catch (_: Throwable) {
        return false
      }
    } else {
      bleCallback?.let { cb ->
        try {
          scanner?.stopScan(cb)
        } catch (_: Throwable) {
        }
      }
      bleCallback = null
      _telemetry.value = _telemetry.value.copy(bleScanEnabled = false)
      return false
    }
  }

  @SuppressLint("MissingPermission")
  fun setAmbientDbEnabled(enable: Boolean): Boolean {
    if (enable) {
      if (!hasPermission(Manifest.permission.RECORD_AUDIO)) return false
      if (!audioActive.compareAndSet(false, true)) return true
      _telemetry.value = _telemetry.value.copy(ambientAudioEnabled = true)
      audioThread = Thread({
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
          rate,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(2048)
        var rec: AudioRecord? = null
        try {
          rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf,
          )
          if (rec.state != AudioRecord.STATE_INITIALIZED) {
            audioActive.set(false)
            return@Thread
          }
          val buf = ShortArray(minBuf / 2)
          rec.startRecording()
          while (audioActive.get()) {
            val read = rec.read(buf, 0, buf.size)
            if (read > 0) {
              val acoustic = CameraAndAcousticAnalyzer.analyzeAcousticPcm(buf.copyOf(read), rate)
              _telemetry.value = _telemetry.value.copy(
                ambientDbSpl = acoustic.dbSpl,
                acousticPeakHz = acoustic.dominantFreqHz.takeIf { it > 0f },
                acousticWavelengthM = acoustic.wavelengthMeters,
                acousticBandLevels = acoustic.bandLevels,
              )
            }
            Thread.sleep(250)
          }
        } catch (_: Throwable) {
        } finally {
          try {
            rec?.stop()
          } catch (_: Throwable) {
          }
          try {
            rec?.release()
          } catch (_: Throwable) {
          }
          _telemetry.value = _telemetry.value.copy(
            ambientAudioEnabled = false,
            ambientDbSpl = null,
            acousticPeakHz = null,
            acousticWavelengthM = null,
            acousticBandLevels = emptyList(),
          )
        }
      }, "sp-tricorder-db").apply {
        isDaemon = true
        start()
      }
      return true
    } else {
      audioActive.set(false)
      audioThread?.interrupt()
      audioThread = null
      _telemetry.value = _telemetry.value.copy(
        ambientAudioEnabled = false,
        ambientDbSpl = null,
        acousticPeakHz = null,
        acousticWavelengthM = null,
        acousticBandLevels = emptyList(),
      )
      return false
    }
  }

  fun transmitApprovedIrPreset(
    adminApprovalId: String,
    reviewNote: String,
    carrierFreqHz: Int,
    patternMicros: IntArray,
  ): Boolean {
    EmSpectrumEngine.validateIrTransmission(
      hasVerifiedEmitter = capabilities.hasIrBlaster,
      adminApprovalId = adminApprovalId,
      reviewNote = reviewNote,
      carrierFreqHz = carrierFreqHz,
      patternMicros = patternMicros,
    )
    irManager?.transmit(carrierFreqHz, patternMicros)
    return true
  }

  fun recordNfcCheckIn(uidHex: String) {
    _telemetry.value = _telemetry.value.copy(lastNfcTagUid = uidHex.take(16))
  }

  fun refreshBatterySnapshot() {
    val bat = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
    val mv = bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
    val tempC = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
    val status = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    _telemetry.value = _telemetry.value.copy(
      batteryPct = pct,
      batteryVoltageMv = mv,
      batteryTempC = tempC,
      batteryCharging = charging,
      batteryOverTempAlert = tempC >= 40.0,
    )
  }

  override fun onSensorChanged(event: SensorEvent?) {
    if (!sensorsActive.get()) return
    val e = event ?: return
    val cur = _telemetry.value
    when (e.sensor.type) {
      Sensor.TYPE_ACCELEROMETER -> {
        System.arraycopy(e.values, 0, lastAccel, 0, 3)
        hasAccelSample = true
        val gMag = sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
        val deltaG = (abs(gMag - 9.80665) / 9.80665).toFloat()
        val orient = computeOrientationDeg()
        _telemetry.value = cur.copy(
          accelXyz = e.values.copyOf(3),
          vibrationSpikeG = max(cur.vibrationSpikeG * 0.92f, deltaG),
          azimuthDeg = orient?.first ?: cur.azimuthDeg,
          pitchDeg = orient?.second ?: cur.pitchDeg,
          rollDeg = orient?.third ?: cur.rollDeg,
        )
      }
      Sensor.TYPE_GYROSCOPE -> _telemetry.value = cur.copy(gyroXyz = e.values.copyOf(3))
      Sensor.TYPE_MAGNETIC_FIELD -> {
        System.arraycopy(e.values, 0, lastMag, 0, 3)
        hasMagSample = true
        val magUt = EmSpectrumEngine.computeEmfMagnitudeUt(e.values[0], e.values[1], e.values[2])
        magHistory.addLast(magUt)
        while (magHistory.size > 32) magHistory.removeFirst()
        val fft = if (magHistory.size >= 8) EmSpectrumEngine.computeNormalizedFft(magHistory.toFloatArray()) else emptyList()
        val orient = computeOrientationDeg()
        _telemetry.value = cur.copy(
          magXyz = e.values.copyOf(3),
          azimuthDeg = orient?.first ?: cur.azimuthDeg,
          pitchDeg = orient?.second ?: cur.pitchDeg,
          rollDeg = orient?.third ?: cur.rollDeg,
          emSpectrum = cur.emSpectrum.copy(
            emfMagnitudeUt = magUt,
            emfAnomalyDeltaUt = EmSpectrumEngine.computeEmfAnomalyUt(magUt),
            emfFftBins = fft,
          ),
        )
      }
      Sensor.TYPE_PRESSURE -> {
        val hpa = e.values[0]
        if (!hpa.isFinite() || hpa <= 0f) {
          pressureObservedAtMs = null
          _telemetry.value = cur.copy(pressureHpa = null, altitudeMeters = null, relativeAltitudeMeters = null)
          return
        }
        pressureObservedAtMs = SystemClock.elapsedRealtime()
        _telemetry.value = cur.copy(
          pressureHpa = hpa,
          altitudeMeters = EmSpectrumEngine.pressureHpaToAltitudeMeters(hpa),
          relativeAltitudeMeters = relativeAltitude.altitudeMeters(hpa),
        )
      }
      Sensor.TYPE_LIGHT -> _telemetry.value = cur.copy(ambientLux = e.values[0])
      Sensor.TYPE_PROXIMITY -> _telemetry.value = cur.copy(proximityCm = e.values[0])
      Sensor.TYPE_HEART_RATE -> if (e.values[0] > 0f) _telemetry.value = cur.copy(heartRateBpm = e.values[0])
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

  private fun updateEm(transform: EmSpectrumSnapshot.() -> EmSpectrumSnapshot) {
    val cur = _telemetry.value
    _telemetry.value = cur.copy(emSpectrum = cur.emSpectrum.transform())
  }

  private fun computeOrientationDeg(): Triple<Float, Float, Float>? {
    if (!hasAccelSample || !hasMagSample) return null
    val r = FloatArray(9)
    val iMat = FloatArray(9)
    if (!SensorManager.getRotationMatrix(r, iMat, lastAccel, lastMag)) return null
    val orient = FloatArray(3)
    SensorManager.getOrientation(r, orient)
    val azRaw = Math.toDegrees(orient[0].toDouble()).toFloat()
    val azimuth = ((azRaw % 360f) + 360f) % 360f
    val pitch = Math.toDegrees(orient[1].toDouble()).toFloat()
    val roll = Math.toDegrees(orient[2].toDouble()).toFloat()
    return Triple(azimuth, pitch, roll)
  }

  private fun hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}
