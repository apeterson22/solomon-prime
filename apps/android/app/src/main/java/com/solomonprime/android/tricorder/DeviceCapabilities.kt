package com.solomonprime.android.tricorder

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.nfc.NfcAdapter

/**
 * Runtime hardware capability inventory probed via SensorManager & PackageManager.
 * Ensures graceful zero-crash degradation across Galaxy Z Flip 5, ASUS Z01RD, and Galaxy S6.
 */
data class DeviceHardwareCapabilities(
  val hasAccelerometer: Boolean = false,
  val hasGyroscope: Boolean = false,
  val hasMagnetometer: Boolean = false,
  val hasBarometer: Boolean = false,
  val hasAmbientLight: Boolean = false,
  val hasProximity: Boolean = false,
  val hasHeartRate: Boolean = false,
  val hasIrBlaster: Boolean = false,
  val hasNfc: Boolean = false,
  val hasBle: Boolean = false,
  val hasCamera: Boolean = false,
  val hasMicrophone: Boolean = false,
  val isLikelyAmoled: Boolean = false,
  val totalSensorCount: Int = 0,
) {
  fun availableFeatureTags(): List<String> = buildList {
    if (hasMagnetometer) add("EMF")
    if (hasBarometer) add("BARO")
    if (hasHeartRate) add("HRM")
    if (hasIrBlaster) add("IR")
    if (hasNfc) add("NFC")
    if (hasBle) add("BLE")
    if (hasCamera) add("CAM")
    if (hasMicrophone) add("MIC")
  }

  companion object {
    fun probe(context: Context): DeviceHardwareCapabilities {
      val pm = context.packageManager
      val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
      val ir = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
      val nfc = try {
        NfcAdapter.getDefaultAdapter(context) != null
      } catch (_: Throwable) {
        false
      }
      val manufacturer = android.os.Build.MANUFACTURER.orEmpty().lowercase()
      val likelyAmoled = manufacturer.contains("samsung") || manufacturer.contains("google")
      return DeviceHardwareCapabilities(
        hasAccelerometer = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null,
        hasGyroscope = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null,
        hasMagnetometer = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null,
        hasBarometer = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null,
        hasAmbientLight = sm?.getDefaultSensor(Sensor.TYPE_LIGHT) != null,
        hasProximity = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null,
        hasHeartRate = sm?.getDefaultSensor(Sensor.TYPE_HEART_RATE) != null,
        hasIrBlaster = try {
          ir?.hasIrEmitter() == true
        } catch (_: Throwable) {
          false
        },
        hasNfc = nfc || pm.hasSystemFeature(PackageManager.FEATURE_NFC),
        hasBle = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
        hasCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
        hasMicrophone = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE),
        isLikelyAmoled = likelyAmoled,
        totalSensorCount = sm?.getSensorList(Sensor.TYPE_ALL)?.size ?: 0,
      )
    }
  }
}
