package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

data class GattCharacteristicSummary(
  val serviceUuid: String,
  val characteristicUuid: String,
  val propertiesLabel: String,
  val standardName: String?,
)

data class BleRingGattState(
  val connected: Boolean = false,
  val deviceAddress: String = "",
  val deviceLabel: String = "NO BLE DEVICE CONNECTED",
  val statusText: String = "STANDBY (TAP ANY CONNECTABLE BLE SIGNAL)",
  val manufacturerName: String? = null,
  val modelNumber: String? = null,
  val firmwareRevision: String? = null,
  val heartRateBpm: Int? = null,
  val batteryPct: Int? = null,
  val discoveredCharacteristics: List<GattCharacteristicSummary> = emptyList(),
)

/**
 * Open-standards universal Bluetooth Low Energy GATT client & inspector for ANY connectable
 * BLE peripheral (biometric rings, wearables, headsets, sensors, beacons, IoT nodes).
 * Enumerates exposed GATT services and characteristics without reading their values.
 */
object BleRingGattParser {
  val SERVICE_HEART_RATE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
  val CHAR_HEART_RATE_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
  val SERVICE_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
  val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
  val SERVICE_PULSE_OXIMETER: UUID = UUID.fromString("00001822-0000-1000-8000-00805f9b34fb")
  val SERVICE_DEVICE_INFO: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
  val CHAR_MANUFACTURER_NAME: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
  val CHAR_MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
  val CHAR_FIRMWARE_REV: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
  val CLIENT_CHARACTERISTIC_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

  /** Parses Bluetooth SIG Heart Rate Measurement (0x2A37) payload (8-bit or 16-bit BPM format). */
  fun parseHeartRateMeasurement(bytes: ByteArray): Int? {
    if (bytes.size < 2) return null
    val flags = bytes[0].toInt() and 0xFF
    val isUint16 = (flags and 0x01) != 0
    return if (isUint16) {
      if (bytes.size < 3) null
      else (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
    } else {
      bytes[1].toInt() and 0xFF
    }
  }

  /** Parses Bluetooth SIG Battery Level (0x2A19) single-byte percentage (0..100). */
  fun parseBatteryLevel(bytes: ByteArray): Int? {
    if (bytes.isEmpty()) return null
    return (bytes[0].toInt() and 0xFF).coerceIn(0, 100)
  }

  fun describeProperties(props: Int): String = buildList {
    if (props and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("READ")
    if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("NOTIFY")
    if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("INDICATE")
    if (props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("WRITE")
    if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WRITE_NR")
  }.joinToString("/").ifBlank { "NONE" }

  fun standardUuidName(uuid: UUID): String? = when (uuid) {
    SERVICE_HEART_RATE -> "SIG_HEART_RATE_SERVICE"
    CHAR_HEART_RATE_MEASUREMENT -> "SIG_HEART_RATE_BPM"
    SERVICE_BATTERY -> "SIG_BATTERY_SERVICE"
    CHAR_BATTERY_LEVEL -> "SIG_BATTERY_LEVEL"
    SERVICE_PULSE_OXIMETER -> "SIG_PULSE_OXIMETER"
    SERVICE_DEVICE_INFO -> "SIG_DEVICE_INFO"
    CHAR_MANUFACTURER_NAME -> "SIG_MANUFACTURER_NAME"
    CHAR_MODEL_NUMBER -> "SIG_MODEL_NUMBER"
    CHAR_FIRMWARE_REV -> "SIG_FIRMWARE_REV"
    else -> null
  }
}

class BleRingGattClient(private val appContext: Context) {
  private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  private val _state = MutableStateFlow(BleRingGattState())
  val state: StateFlow<BleRingGattState> = _state.asStateFlow()
  private var activeGatt: BluetoothGatt? = null

  @SuppressLint("MissingPermission")
  fun connectAndInspect(address: String, displayName: String) {
    val permOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    }
    if (!permOk) {
      _state.value = _state.value.copy(statusText = "GRANT BLUETOOTH_CONNECT PERMISSION")
      return
    }
    disconnect()
    val device = try {
      btManager?.adapter?.getRemoteDevice(address)
    } catch (_: Throwable) {
      null
    }
    if (device == null) {
      _state.value = _state.value.copy(statusText = "BLE DEVICE UNAVAILABLE")
      return
    }
    _state.value = BleRingGattState(
      connected = false,
      deviceAddress = address,
      deviceLabel = displayName.ifBlank { "BLE-DEVICE" },
      statusText = "CONNECTING GATT...",
    )
    activeGatt = try {
      device.connectGatt(appContext, false, gattCallback)
    } catch (_: SecurityException) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH PERMISSION REQUIRED")
      null
    }
  }

  @SuppressLint("MissingPermission")
  fun disconnect() {
    try {
      activeGatt?.disconnect()
      activeGatt?.close()
    } catch (_: Throwable) {
    }
    activeGatt = null
    _state.value = BleRingGattState()
  }

  private val gattCallback = object : BluetoothGattCallback() {
    @SuppressLint("MissingPermission")
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
      if (newState == BluetoothProfile.STATE_CONNECTED) {
        _state.value = _state.value.copy(connected = true, statusText = "DISCOVERING GATT SERVICES...")
        runCatching { gatt.discoverServices() }.onFailure {
          _state.value = _state.value.copy(connected = false, statusText = "GATT DISCOVERY ERROR: ${it.javaClass.simpleName}")
        }
      } else {
        _state.value = _state.value.copy(connected = false, statusText = "DISCONNECTED (STATUS $status)")
      }
    }

    @SuppressLint("MissingPermission")
    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
      if (status != BluetoothGatt.GATT_SUCCESS) {
        _state.value = _state.value.copy(statusText = "GATT DISCOVERY FAILED ($status)")
        return
      }
      val found = mutableListOf<GattCharacteristicSummary>()
      val services = runCatching { gatt.services.orEmpty() }.getOrDefault(emptyList())
      for (svc in services) {
        for (ch in svc.characteristics.orEmpty()) {
          val shortSvc = svc.uuid.toString().substring(0, 8).uppercase(Locale.US)
          val shortCh = ch.uuid.toString().substring(0, 8).uppercase(Locale.US)
          found.add(
            GattCharacteristicSummary(
              serviceUuid = shortSvc,
              characteristicUuid = shortCh,
              propertiesLabel = BleRingGattParser.describeProperties(ch.properties),
              standardName = BleRingGattParser.standardUuidName(ch.uuid)
                ?: BleRingGattParser.standardUuidName(svc.uuid),
            ),
          )
        }
      }

      _state.value = _state.value.copy(
        statusText = "GATT READY (${services.size} SVC / ${found.size} CHARS)",
        discoveredCharacteristics = found.take(28),
      )
    }
  }
}
