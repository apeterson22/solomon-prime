package com.solomonprime.edge.s6

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Full-hardware sensor, radio, battery, audio dB, BLE proximity, torch & haptic telemetry engine.
 * - Continuously samples every available physical sensor (Accel/Vibration, Gyro, Magnetometer,
 *   Barometer, Ambient Light, Proximity, Step Counter, optional Optical Heart Rate).
 * - Keeps sensitive opt-in peripherals (BLE scan, Ambient dB mic, Optical HRM LED, Torch, Camera)
 *   STRICTLY OFF by default until toggled ON by the operator.
 * - Strips all raw BSSIDs, SSIDs, and BLE MAC addresses before emitting telemetry JSON.
 */
class HardwareSensorsCollector(private val context: Context) : SensorEventListener {
    data class Snapshot(
        val totalSensorsCount: Int,
        val accelXyz: FloatArray,
        val vibrationSpikeG: Double,
        val gyroXyz: FloatArray,
        val magUtXyz: FloatArray,
        val barometerHpa: Double?,
        val ambientLux: Double?,
        val proximityCm: Double?,
        val heartRateBpm: Double?,
        val stepCount: Long?,
        val wifiRssiDbm: Int?,
        val wifiFreqMhz: Int?,
        val wifiLinkMbps: Int?,
        val wifiApCount: Int,
        val bleBeaconCount: Int,
        val bleStrongestRssi: Int?,
        val ambientDb: Double?,
        val batteryPct: Int,
        val batteryVoltageMv: Int,
        val batteryTempC: Double,
        val batteryCharging: Boolean,
        val pinnedAt100Min: Int,
        val hasBarometer: Boolean,
        val hasHeartRate: Boolean,
        val hasNfc: Boolean,
        val hasBle: Boolean,
        val hasTorch: Boolean,
        val torchEnabled: Boolean,
        val bleScanEnabled: Boolean,
        val ambientDbEnabled: Boolean,
        val hrmEnabled: Boolean,
        val lastNfcTagSummary: String?,
        val lastSnapshotSummary: String?,
    )

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val accel = FloatArray(3)
    private val gyro = FloatArray(3)
    private val mag = FloatArray(3)
    @Volatile private var peakVibrationG: Double = 0.0
    @Volatile private var barometerHpa: Double? = null
    @Volatile private var ambientLux: Double? = null
    @Volatile private var proximityCm: Double? = null
    @Volatile private var heartRateBpm: Double? = null
    @Volatile private var stepCount: Long? = null
    @Volatile private var ambientDb: Double? = null
    @Volatile private var pinned100StartMs: Long = 0L

    @Volatile var bleScanEnabled: Boolean = false
        private set
    @Volatile var ambientDbEnabled: Boolean = false
        private set
    @Volatile var hrmEnabled: Boolean = false
        private set
    @Volatile var torchEnabled: Boolean = false
        private set
    @Volatile var lastNfcTagSummary: String? = null
    @Volatile var lastSnapshotSummary: String? = null

    private val running = AtomicBoolean(false)
    private val bleDevicesSeen = ConcurrentHashMap<String, Pair<Int, Long>>()
    private var bleCallback: ScanCallback? = null
    private var audioDbThread: Thread? = null
    private val audioDbRunning = AtomicBoolean(false)
    private var backFlashCameraId: String? = null

    val hasBarometer: Boolean get() = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
    val hasHeartRate: Boolean get() = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE) != null
    val hasNfc: Boolean get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)
    val hasBle: Boolean get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val hasTorch: Boolean get() = resolveBackFlashCameraId() != null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val sensorTypes = listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PROXIMITY,
            Sensor.TYPE_STEP_COUNTER,
        )
        for (type in sensorTypes) {
            sensorManager.getDefaultSensor(type)?.let { s ->
                sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        sensorManager.unregisterListener(this)
        setBleScanEnabled(false)
        setAmbientDbEnabled(false)
        setHeartRateEnabled(false)
        setTorchEnabled(false)
    }

    fun setHeartRateEnabled(enable: Boolean): Boolean {
        val hrmSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE) ?: return false
        if (enable) {
            if (!hasPermission(Manifest.permission.BODY_SENSORS)) return false
            sensorManager.registerListener(this, hrmSensor, SensorManager.SENSOR_DELAY_NORMAL)
            hrmEnabled = true
        } else {
            sensorManager.unregisterListener(this, hrmSensor)
            hrmEnabled = false
            heartRateBpm = null
        }
        return hrmEnabled
    }

    @SuppressLint("MissingPermission")
    fun setBleScanEnabled(enable: Boolean): Boolean {
        if (!hasBle) return false
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (enable) {
            if (adapter == null || !adapter.isEnabled || scanner == null) return false
            val permOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                hasPermission(Manifest.permission.BLUETOOTH_SCAN)
            } else {
                hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (!permOk) return false
            bleDevicesSeen.clear()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    val dev = result?.device?.address ?: return
                    // Keyed only in-memory by hash-like map to count unique beacons; MAC never emitted!
                    bleDevicesSeen[dev] = Pair(result.rssi, System.currentTimeMillis())
                }
            }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build()
            try {
                scanner.startScan(null, settings, cb)
                bleCallback = cb
                bleScanEnabled = true
            } catch (_: Exception) {
                bleScanEnabled = false
            }
        } else {
            bleCallback?.let { cb ->
                try {
                    scanner?.stopScan(cb)
                } catch (_: Exception) {
                }
            }
            bleCallback = null
            bleDevicesSeen.clear()
            bleScanEnabled = false
        }
        return bleScanEnabled
    }

    /**
     * Opt-in ambient sound pressure level meter (AudioRecord RMS dB).
     * Automatically pauses when VoiceCommsController opens the mic for Push-to-Talk.
     */
    @SuppressLint("MissingPermission")
    fun setAmbientDbEnabled(enable: Boolean): Boolean {
        if (enable) {
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) return false
            if (!audioDbRunning.compareAndSet(false, true)) return true
            ambientDbEnabled = true
            audioDbThread = Thread({
                val sampleRate = 16_000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(2048)
                var recorder: AudioRecord? = null
                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf,
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        audioDbRunning.set(false)
                        ambientDbEnabled = false
                        return@Thread
                    }
                    val buf = ShortArray(minBuf / 2)
                    recorder.startRecording()
                    while (audioDbRunning.get()) {
                        val read = recorder.read(buf, 0, buf.size)
                        if (read > 0) {
                            var sumSq = 0.0
                            for (i in 0 until read) {
                                val v = buf[i].toDouble()
                                sumSq += v * v
                            }
                            val rms = sqrt(sumSq / read)
                            // Approximate dB SPL relative to 16-bit full scale
                            val dbFs = if (rms > 1.0) 20.0 * log10(rms / 32767.0) else -90.0
                            ambientDb = (dbFs + 96.0).coerceIn(20.0, 115.0)
                        }
                        Thread.sleep(250)
                    }
                } catch (_: Exception) {
                } finally {
                    try {
                        recorder?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        recorder?.release()
                    } catch (_: Exception) {
                    }
                    ambientDb = null
                }
            }, "sp-ambient-db").apply {
                isDaemon = true
                start()
            }
        } else {
            audioDbRunning.set(false)
            ambientDbEnabled = false
            ambientDb = null
            audioDbThread?.interrupt()
            audioDbThread = null
        }
        return ambientDbEnabled
    }

    fun setTorchEnabled(enable: Boolean): Boolean {
        val camId = resolveBackFlashCameraId() ?: return false
        return try {
            cameraManager?.setTorchMode(camId, enable)
            torchEnabled = enable
            true
        } catch (_: Exception) {
            false
        }
    }

    fun vibratePulse(ms: Long = 35L) {
        try {
            @Suppress("DEPRECATION")
            val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!v.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (_: Exception) {
        }
    }

    private fun resolveBackFlashCameraId(): String? {
        if (backFlashCameraId != null) return backFlashCameraId
        val mgr = cameraManager ?: return null
        return try {
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    backFlashCameraId = id
                    return id
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun hasPermission(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onSensorChanged(event: SensorEvent?) {
        val e = event ?: return
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                accel[0] = e.values[0]
                accel[1] = e.values[1]
                accel[2] = e.values[2]
                val magG = sqrt(
                    (e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble(),
                )
                val deltaG = abs(magG - 9.80665) / 9.80665
                peakVibrationG = max(peakVibrationG * 0.92, deltaG)
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyro[0] = e.values[0]
                gyro[1] = e.values[1]
                gyro[2] = e.values[2]
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                mag[0] = e.values[0]
                mag[1] = e.values[1]
                mag[2] = e.values[2]
            }
            Sensor.TYPE_PRESSURE -> barometerHpa = e.values[0].toDouble()
            Sensor.TYPE_LIGHT -> ambientLux = e.values[0].toDouble()
            Sensor.TYPE_PROXIMITY -> proximityCm = e.values[0].toDouble()
            Sensor.TYPE_HEART_RATE -> {
                if (e.values[0] > 0f) heartRateBpm = e.values[0].toDouble()
            }
            Sensor.TYPE_STEP_COUNTER -> stepCount = e.values[0].toLong()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @SuppressLint("MissingPermission")
    fun snapshot(): Snapshot {
        val batIntent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val voltageMv = batIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val now = System.currentTimeMillis()
        val pinnedMin = if (charging && pct >= 100) {
            if (pinned100StartMs == 0L) pinned100StartMs = now
            ((now - pinned100StartMs) / 60_000L).toInt()
        } else {
            pinned100StartMs = 0L
            0
        }

        // Prune BLE entries older than 30s
        bleDevicesSeen.entries.removeIf { now - it.value.second > 30_000L }
        val bleCount = bleDevicesSeen.size
        val bleBest = bleDevicesSeen.values.maxOfOrNull { it.first }

        @Suppress("DEPRECATION")
        val wifiInfo = wifiManager?.connectionInfo
        val rssi = wifiInfo?.rssi?.takeIf { it > -120 && it < 0 }
        val freq = wifiInfo?.frequency?.takeIf { it > 0 }
        val linkMbps = wifiInfo?.linkSpeed?.takeIf { it > 0 }
        val apCount = if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            try {
                @Suppress("DEPRECATION")
                wifiManager?.scanResults?.size ?: 0
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }

        return Snapshot(
            totalSensorsCount = sensorManager.getSensorList(Sensor.TYPE_ALL).size,
            accelXyz = accel.copyOf(),
            vibrationSpikeG = peakVibrationG,
            gyroXyz = gyro.copyOf(),
            magUtXyz = mag.copyOf(),
            barometerHpa = barometerHpa,
            ambientLux = ambientLux,
            proximityCm = proximityCm,
            heartRateBpm = heartRateBpm,
            stepCount = stepCount,
            wifiRssiDbm = rssi,
            wifiFreqMhz = freq,
            wifiLinkMbps = linkMbps,
            wifiApCount = apCount,
            bleBeaconCount = bleCount,
            bleStrongestRssi = bleBest,
            ambientDb = ambientDb,
            batteryPct = pct,
            batteryVoltageMv = voltageMv,
            batteryTempC = tempC,
            batteryCharging = charging,
            pinnedAt100Min = pinnedMin,
            hasBarometer = hasBarometer,
            hasHeartRate = hasHeartRate,
            hasNfc = hasNfc,
            hasBle = hasBle,
            hasTorch = hasTorch,
            torchEnabled = torchEnabled,
            bleScanEnabled = bleScanEnabled,
            ambientDbEnabled = ambientDbEnabled,
            hrmEnabled = hrmEnabled,
            lastNfcTagSummary = lastNfcTagSummary,
            lastSnapshotSummary = lastSnapshotSummary,
        )
    }

    fun toTelemetryPayloadJson(
        nodeId: String,
        voiceState: String,
        hasIrEmitter: Boolean,
        kioskActive: Boolean = false,
    ): JSONObject {
        val snap = snapshot()
        val sensorsJson = JSONObject().apply {
            put("vibration_spike_g", snap.vibrationSpikeG)
            put("accel_xyz", JSONArray(snap.accelXyz.map { it.toDouble() }))
            put("gyro_xyz", JSONArray(snap.gyroXyz.map { it.toDouble() }))
            put("mag_ut_xyz", JSONArray(snap.magUtXyz.map { it.toDouble() }))
            if (snap.barometerHpa != null) put("barometer_hpa", snap.barometerHpa)
            if (snap.ambientLux != null) put("ambient_lux", snap.ambientLux)
            if (snap.proximityCm != null) put("proximity_cm", snap.proximityCm)
            if (snap.heartRateBpm != null) put("heart_rate_bpm", snap.heartRateBpm)
            if (snap.stepCount != null) put("step_count", snap.stepCount)
            if (snap.wifiRssiDbm != null) put("wifi_rssi_dbm", snap.wifiRssiDbm)
            if (snap.wifiFreqMhz != null) put("wifi_freq_mhz", snap.wifiFreqMhz)
            put("wifi_ap_count", snap.wifiApCount)
            put("ble_beacon_count", snap.bleBeaconCount)
            put("nfc_present", snap.hasNfc)
            put("nfc_last_tag_present", !snap.lastNfcTagSummary.isNullOrBlank())
            put("ir_emitter_verified", hasIrEmitter)
            put("torch_enabled", snap.torchEnabled)
            put("voice_state", voiceState)
        }
        val batteryJson = JSONObject().apply {
            put("level_pct", snap.batteryPct.toDouble())
            put("voltage_mv", snap.batteryVoltageMv)
            put("temp_c", snap.batteryTempC)
            put("charging", snap.batteryCharging)
            put("pinned_at_100_minutes", snap.pinnedAt100Min)
        }
        val mediaJson = JSONObject().apply {
            put("approval_granted", snap.ambientDbEnabled)
            if (snap.ambientDbEnabled && snap.ambientDb != null) {
                put("ambient_db", snap.ambientDb)
            }
        }
        val displayJson = JSONObject().apply {
            put("kiosk_mode", kioskActive)
            put("pixel_shift_enabled", true)
            put("auto_dim_enabled", true)
        }
        return JSONObject().apply {
            put("node_id", nodeId)
            put("app_version", "0.2.0-api24")
            put("android_sdk", Build.VERSION.SDK_INT)
            put("sensors", sensorsJson)
            put("battery", batteryJson)
            put("media", mediaJson)
            put("display", displayJson)
        }
    }
}
