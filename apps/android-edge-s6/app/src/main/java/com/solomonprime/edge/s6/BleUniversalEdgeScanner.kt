package com.solomonprime.edge.s6

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class EdgeBleSignal(
    val address: String,
    val name: String,
    val rssiDbm: Int,
    val txPowerDbm: Int?,
    val isConnectable: Boolean,
    val manufacturerName: String?,
    val serviceLabels: List<String>,
    val category: String,
    val matchedContact: String?,
    val matchReason: String,
)

data class EdgeGattSnapshot(
    val connected: Boolean = false,
    val deviceAddress: String = "",
    val deviceLabel: String = "NO BLE DEVICE CONNECTED",
    val status: String = "STANDBY (TAP ANY CONNECTABLE BLE DEVICE)",
    val manufacturer: String? = null,
    val model: String? = null,
    val firmware: String? = null,
    val batteryPct: Int? = null,
    val heartRateBpm: Int? = null,
    val serviceCount: Int = 0,
    val characteristicCount: Int = 0,
)

/**
 * Pure Kotlin SIG BLE metadata decoder & local Contact mapper for the lightweight
 * API-24+ Edge Node app (Galaxy S6, ASUS ZenFone 5Z, legacy Android peripherals).
 * 100% local on-device, zero cloud upload, zero hardcoded device serials or MACs.
 */
object EdgeBleMetadataMapper {
    fun contactDisplayLabel(name: String?, reason: String): String =
        when {
            name.isNullOrBlank() -> "UNMAPPED"
            reason == "LOCAL_ALIAS" -> "CONFIRMED ALIAS: $name"
            else -> "UNCONFIRMED SUGGESTION: $name"
        }

    private val SIG_COMPANY_IDS: Map<Int, String> = mapOf(
        0x0006 to "Microsoft",
        0x000F to "Broadcom",
        0x004C to "Apple",
        0x0059 to "Nordic Semiconductor",
        0x0075 to "Samsung",
        0x0087 to "Garmin",
        0x009E to "Bose",
        0x00E0 to "Google",
        0x012D to "Sony",
        0x0157 to "Amazfit",
        0x0171 to "Amazon / Tile",
        0x0206 to "Fitbit",
        0x027D to "Huawei",
        0x02E5 to "Espressif",
        0x038F to "Xiaomi",
        0x0499 to "Ruuvi",
        0x0765 to "Oura",
    )

    private val SIG_SERVICES: Map<String, String> = mapOf(
        "180A" to "Device Info",
        "180D" to "Heart Rate",
        "180F" to "Battery",
        "1812" to "HID Input",
        "181A" to "Environmental",
        "1822" to "Pulse Oximeter",
        "184E" to "Audio Stream",
        "FD5A" to "Samsung SmartTag",
        "FE9F" to "Google Fast Pair",
        "FEAA" to "Eddystone",
        "FEED" to "Tile",
    )

    val SERVICE_DEVICE_INFO: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val CHAR_MANUFACTURER: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
    val CHAR_MODEL: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val CHAR_FIRMWARE: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val CHAR_HEART_RATE: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun companyName(companyId: Int?): String? = companyId?.let { SIG_COMPANY_IDS[it] }

    fun decodeService(rawUuid: String): String {
        val upper = rawUuid.trim().uppercase(Locale.US)
        val short4 = if (upper.length >= 8 && upper.startsWith("0000")) upper.substring(4, 8) else upper.take(4)
        return SIG_SERVICES[short4] ?: "0x$short4"
    }

    fun inferCategory(name: String, vendor: String?, services: List<String>, connectable: Boolean): String {
        val text = "${name.lowercase(Locale.US)} ${(vendor ?: "").lowercase(Locale.US)} ${services.joinToString(" ").lowercase(Locale.US)}"
        return when {
            text.contains("ring") || text.contains("oura") || text.contains("rwfit") || text.contains("heart rate") -> "WEARABLE / BIOMETRIC"
            text.contains("buds") || text.contains("airpod") || text.contains("headphone") || text.contains("bose") || text.contains("sony") || text.contains("audio") -> "AUDIO / HEADSET"
            text.contains("watch") || text.contains("fitbit") || text.contains("garmin") -> "WATCH / FITNESS"
            text.contains("smarttag") || text.contains("tile") || text.contains("eddystone") -> "TRACKER / BEACON"
            text.contains("phone") || text.contains("galaxy") || text.contains("iphone") || text.contains("pixel") -> "PHONE / COMPUTE"
            text.contains("esp") || text.contains("nordic") || text.contains("ruuvi") || text.contains("environmental") -> "IOT / SENSOR"
            connectable -> "CONNECTABLE BLE"
            else -> "BROADCAST BEACON"
        }
    }

    fun matchContact(
        address: String,
        deviceName: String,
        aliases: Map<String, String>,
        contacts: List<String>,
    ): Pair<String?, String> {
        val key = address.trim().uppercase(Locale.US)
        aliases[key]?.trim()?.takeIf { it.isNotEmpty() }?.let { return Pair(it, "LOCAL_ALIAS") }
        val clean = deviceName.trim()
        if (clean.isEmpty() || clean.equals("UNNAMED BLE", ignoreCase = true)) return Pair(null, "NO_NAME_METADATA")

        val normalized = clean
            .replace("’s", " ")
            .replace("'s", " ")
            .replace(Regex("[^A-Za-z0-9 ]"), " ")
            .lowercase(Locale.US)
        val generic = setOf(
            "galaxy", "samsung", "apple", "iphone", "ipad", "airpods", "buds", "watch", "ring",
            "ble", "node", "sensor", "beacon", "smart", "device", "speaker", "audio", "bose",
            "sony", "garmin", "tile", "oura", "pixel", "flip", "fold", "pro", "ultra", "tracker",
        )
        val tokens = normalized.split(Regex("\\s+")).filter { it.length >= 3 }.toSet() - generic
        if (tokens.isEmpty()) return Pair(null, "GENERIC_HARDWARE_NAME")

        for (contact in contacts) {
            val c = contact.trim()
            if (c.isEmpty()) continue
            if (normalized.contains(c.lowercase(Locale.US))) return Pair(c, "CONTACT_FULL_NAME")
            val cTokens = c.replace(Regex("[^A-Za-z0-9 ]"), " ").lowercase(Locale.US).split(Regex("\\s+")).filter { it.length >= 3 }
            val hit = cTokens.firstOrNull { it in tokens }
            if (hit != null) return Pair(c, "METADATA_TOKEN($hit)")
        }
        return Pair(null, "UNMAPPED")
    }

    fun parseHeartRateBpm(bytes: ByteArray): Int? {
        if (bytes.size < 2) return null
        val uint16 = (bytes[0].toInt() and 0x01) != 0
        return if (uint16) {
            if (bytes.size < 3) null else (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        } else {
            bytes[1].toInt() and 0xFF
        }
    }

    fun isHttpRestControllerPort(port: Int, tls: Boolean): Boolean {
        if (port == 18789) return false
        return port == 8765 || (tls && (port == 443 || port == 8443))
    }
}

class BleUniversalEdgeScanner(private val context: Context) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val seen = ConcurrentHashMap<String, EdgeBleSignal>()
    private var callback: ScanCallback? = null
    private var activeGatt: BluetoothGatt? = null
    private var contactsCache: List<String> = emptyList()
    private var aliasesCache: Map<String, String> = emptyMap()

    @Volatile var scanning: Boolean = false
        private set

    @Volatile var gattSnapshot: EdgeGattSnapshot = EdgeGattSnapshot()
        private set

    private val aliasPrefs = context.getSharedPreferences("sp_edge_ble_aliases", Context.MODE_PRIVATE)

    fun snapshotSignals(): List<EdgeBleSignal> =
        seen.values
            .sortedWith(compareByDescending<EdgeBleSignal> { it.isConnectable }.thenByDescending { it.rssiDbm })
            .take(24)

    fun saveContactAlias(address: String, label: String) {
        val key = address.trim().uppercase(Locale.US)
        if (key.isEmpty()) return
        val clean = label.trim()
        if (clean.isEmpty()) aliasPrefs.edit().remove(key).apply() else aliasPrefs.edit().putString(key, clean).apply()
        reloadAliasesAndContacts()
        seen[address]?.let { existing ->
            val (contact, reason) = EdgeBleMetadataMapper.matchContact(address, existing.name, aliasesCache, contactsCache)
            seen[address] = existing.copy(matchedContact = contact, matchReason = reason)
        }
    }

    private fun reloadAliasesAndContacts() {
        aliasesCache = aliasPrefs.all.mapNotNull { (k, v) ->
            val s = (v as? String)?.trim()
            if (k.isNotBlank() && !s.isNullOrBlank()) k.uppercase(Locale.US) to s else null
        }.toMap()
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            val out = LinkedHashSet<String>()
            try {
                context.contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                    null,
                    null,
                    null,
                )?.use { cur ->
                    val idx = cur.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                    if (idx >= 0) {
                        while (cur.moveToNext() && out.size < 400) {
                            cur.getString(idx)?.trim()?.takeIf { it.length >= 3 }?.let { out.add(it) }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            contactsCache = out.toList()
        } else {
            contactsCache = emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(): Boolean {
        val scanner = btManager?.adapter?.bluetoothLeScanner ?: return false
        val hasPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasPerm) return false
        stopScan()
        seen.clear()
        reloadAliasesAndContacts()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val dev = result?.device ?: return
                val addr = dev.address ?: return
                val rec = result.scanRecord
                val advName = rec?.deviceName?.trim().orEmpty()
                val devName = try { dev.name?.trim().orEmpty() } catch (_: SecurityException) { "" }
                val label = advName.ifBlank { devName }.take(28).ifBlank { "UNNAMED BLE" }
                val connectable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) result.isConnectable else true
                val tx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && result.txPower != ScanResult.TX_POWER_NOT_PRESENT) {
                    result.txPower
                } else {
                    rec?.txPowerLevel?.takeIf { it != Int.MIN_VALUE }
                }
                val mfgData = rec?.manufacturerSpecificData
                val mfgId = if (mfgData != null && mfgData.size() > 0) mfgData.keyAt(0) else null
                val vendor = EdgeBleMetadataMapper.companyName(mfgId)
                val services = rec?.serviceUuids.orEmpty().map { EdgeBleMetadataMapper.decodeService(it.uuid.toString()) }.distinct().take(4)
                val category = EdgeBleMetadataMapper.inferCategory(label, vendor, services, connectable)
                val (contact, reason) = EdgeBleMetadataMapper.matchContact(addr, label, aliasesCache, contactsCache)

                seen[addr] = EdgeBleSignal(
                    address = addr,
                    name = label,
                    rssiDbm = result.rssi,
                    txPowerDbm = tx,
                    isConnectable = connectable,
                    manufacturerName = vendor,
                    serviceLabels = services,
                    category = category,
                    matchedContact = contact,
                    matchReason = reason,
                )
            }
        }
        return try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
            callback = cb
            scanning = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        callback?.let { cb ->
            try { btManager?.adapter?.bluetoothLeScanner?.stopScan(cb) } catch (_: Throwable) {}
        }
        callback = null
        scanning = false
    }

    @SuppressLint("MissingPermission")
    fun inspectGatt(address: String, label: String) {
        disconnectGatt()
        val dev = try { btManager?.adapter?.getRemoteDevice(address) } catch (_: Throwable) { null } ?: return
        gattSnapshot = EdgeGattSnapshot(
            connected = false,
            deviceAddress = address,
            deviceLabel = label,
            status = "CONNECTING GATT...",
        )
        activeGatt = try {
            dev.connectGatt(context, false, gattCb)
        } catch (_: SecurityException) {
            gattSnapshot = gattSnapshot.copy(status = "BLUETOOTH PERMISSION REQUIRED")
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectGatt() {
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (_: Throwable) {
        }
        activeGatt = null
        gattSnapshot = EdgeGattSnapshot()
    }

    private val gattCb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gattSnapshot = gattSnapshot.copy(connected = true, status = "DISCOVERING SERVICES...")
                gatt.discoverServices()
            } else {
                gattSnapshot = gattSnapshot.copy(connected = false, status = "DISCONNECTED ($status)")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                gattSnapshot = gattSnapshot.copy(status = "DISCOVERY FAILED ($status)")
                return
            }
            var totalChars = 0
            for (svc in gatt.services) {
                for (ch in svc.characteristics) {
                    totalChars++
                }
            }
            gattSnapshot = gattSnapshot.copy(
                status = "GATT READY (${gatt.services.size} SVC / $totalChars CHARS)",
                serviceCount = gatt.services.size,
                characteristicCount = totalChars,
            )
        }
    }
}
