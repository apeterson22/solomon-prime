package com.solomonprime.android.tricorder

import android.Manifest
import android.content.Context
import androidx.core.content.edit
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

data class ContactMatchResult(
  val contactName: String?,
  val matchReason: String,
)

/**
 * Decodes standard Bluetooth SIG advertisement metadata (Company IDs, 16-bit Service UUIDs,
 * device category hints) and maps discovered BLE devices to local on-device Contacts / operator
 * aliases using available advertisement metadata (100% local on-device, zero cloud upload).
 */
object BleMetadataAndContactMapper {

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
    0x00D2 to "Dialog Semiconductor",
    0x00E0 to "Google",
    0x010F to "HiSilicon",
    0x012D to "Sony",
    0x0131 to "Cypress",
    0x0157 to "Anhui Huami / Amazfit",
    0x0171 to "Amazon / Tile",
    0x0206 to "Fitbit",
    0x027D to "Huawei",
    0x02E5 to "Espressif",
    0x038F to "Xiaomi",
    0x0499 to "Ruuvi",
    0x060F to "Signify / Hue",
    0x0765 to "Oura",
    0x0822 to "Shenzhen Goodix",
  )

  private val SIG_SERVICE_SHORT_UUIDS: Map<String, String> = mapOf(
    "1800" to "Generic Access",
    "1801" to "Generic Attribute",
    "180A" to "Device Info",
    "180D" to "Heart Rate",
    "180F" to "Battery",
    "1810" to "Blood Pressure",
    "1812" to "HID Input",
    "1814" to "Running Speed",
    "1816" to "Cycling Speed",
    "181A" to "Environmental",
    "181C" to "User Data",
    "1822" to "Pulse Oximeter",
    "184E" to "Audio Stream",
    "184F" to "Broadcast Audio",
    "FD5A" to "Samsung SmartTag",
    "FD6F" to "Proximity Tag",
    "FE9F" to "Google Fast Pair",
    "FEAA" to "Eddystone Beacon",
    "FEED" to "Tile Tracker",
    "FEF5" to "Dialog OTA",
  )

  fun companyName(companyId: Int?): String? = companyId?.let { SIG_COMPANY_IDS[it] }

  fun decodeServiceUuid(rawUuid: String): String {
    val upper = rawUuid.trim().uppercase(Locale.US)
    val short4 = if (upper.length >= 8 && upper.startsWith("0000")) {
      upper.substring(4, 8)
    } else if (upper.length == 4) {
      upper
    } else {
      upper.take(8)
    }
    return SIG_SERVICE_SHORT_UUIDS[short4] ?: "0x$short4"
  }

  fun inferDeviceCategory(
    deviceName: String,
    manufacturerName: String?,
    serviceLabels: List<String>,
    isConnectable: Boolean,
  ): String {
    val combined = "${deviceName.lowercase(Locale.US)} ${(manufacturerName ?: "").lowercase(Locale.US)} ${serviceLabels.joinToString(" ").lowercase(Locale.US)}"
    return when {
      combined.contains("ring") || combined.contains("oura") || combined.contains("rwfit") || combined.contains("heart rate") || combined.contains("pulse oximeter") ->
        "WEARABLE / BIOMETRIC"
      combined.contains("buds") || combined.contains("airpod") || combined.contains("headphone") || combined.contains("bose") || combined.contains("sony") || combined.contains("audio") || combined.contains("speaker") ->
        "AUDIO / HEADSET"
      combined.contains("watch") || combined.contains("band") || combined.contains("fitbit") || combined.contains("garmin") || combined.contains("amazfit") ->
        "WATCH / FITNESS"
      combined.contains("smarttag") || combined.contains("tile") || combined.contains("airtag") || combined.contains("eddystone") || combined.contains("tracker") ->
        "TRACKER / BEACON"
      combined.contains("tv") || combined.contains("roku") || combined.contains("shield") || combined.contains("chromecast") ->
        "DISPLAY / MEDIA"
      combined.contains("phone") || combined.contains("galaxy") || combined.contains("iphone") || combined.contains("pixel") || combined.contains("macbook") || combined.contains("ipad") ->
        "PHONE / COMPUTE"
      combined.contains("esp") || combined.contains("nordic") || combined.contains("ruuvi") || combined.contains("environmental") || combined.contains("sensor") ->
        "IOT / SENSOR"
      combined.contains("hid") || combined.contains("keyboard") || combined.contains("mouse") ->
        "HID PERIPHERAL"
      isConnectable -> "CONNECTABLE BLE"
      else -> "BROADCAST BEACON"
    }
  }

  /**
   * Matches a discovered BLE device against local operator-assigned aliases first,
   * then against local on-device Contacts display names using tokens extracted from
   * advertised device names (e.g. "Alex's Galaxy Buds", "Sarah Ring", "Jordan Watch").
   */
  fun matchDeviceToContact(
    runtimeAddress: String,
    deviceName: String,
    gattModelOrManufacturer: String? = null,
    localAliases: Map<String, String> = emptyMap(),
    contactDisplayNames: List<String> = emptyList(),
  ): ContactMatchResult {
    val cleanAddr = runtimeAddress.trim().uppercase(Locale.US)
    val explicitAlias = localAliases[cleanAddr]?.trim()
    if (!explicitAlias.isNullOrBlank()) {
      return ContactMatchResult(contactName = explicitAlias, matchReason = "LOCAL_ALIAS")
    }

    val candidateText = listOf(deviceName, gattModelOrManufacturer.orEmpty())
      .joinToString(" ")
      .trim()
    if (candidateText.isBlank() || candidateText.equals("BLE-NODE", ignoreCase = true) || candidateText.equals("UNNAMED BLE", ignoreCase = true)) {
      return ContactMatchResult(contactName = null, matchReason = "NO_NAME_METADATA")
    }

    // Normalize possessive forms ("Alex's Buds" -> ["alex", "buds"])
    val normalized = candidateText
      .replace("’s", " ")
      .replace("'s", " ")
      .replace(Regex("[^A-Za-z0-9 ]"), " ")
      .lowercase(Locale.US)
    val deviceTokens = normalized.split(Regex("\\s+")).filter { it.length >= 3 }.toSet()
    if (deviceTokens.isEmpty()) {
      return ContactMatchResult(contactName = null, matchReason = "UNMAPPED")
    }

    // Ignore generic hardware nouns so we don't false-match a contact named "Galaxy" or "Apple"
    val genericHardwareWords = setOf(
      "galaxy", "samsung", "apple", "iphone", "ipad", "macbook", "airpods", "buds", "watch",
      "ring", "ble", "node", "sensor", "beacon", "smart", "device", "speaker", "headset",
      "audio", "bose", "sony", "garmin", "tile", "oura", "pixel", "flip", "fold", "pro",
      "ultra", "max", "mini", "plus", "tracker", "tag", "fitbit", "tv", "roku",
    )
    val meaningfulTokens = deviceTokens - genericHardwareWords
    if (meaningfulTokens.isEmpty()) {
      return ContactMatchResult(contactName = null, matchReason = "GENERIC_HARDWARE_NAME")
    }

    for (contact in contactDisplayNames) {
      val cleanContact = contact.trim()
      if (cleanContact.isBlank()) continue
      val contactTokens = cleanContact
        .replace(Regex("[^A-Za-z0-9 ]"), " ")
        .lowercase(Locale.US)
        .split(Regex("\\s+"))
        .filter { it.length >= 3 }
      if (contactTokens.isEmpty()) continue

      // Full display name substring match first
      if (normalized.contains(cleanContact.lowercase(Locale.US))) {
        return ContactMatchResult(contactName = cleanContact, matchReason = "CONTACT_FULL_NAME")
      }
      // First/last name token match against meaningful advertised device tokens
      val hit = contactTokens.firstOrNull { it in meaningfulTokens }
      if (hit != null) {
        return ContactMatchResult(contactName = cleanContact, matchReason = "METADATA_TOKEN($hit)")
      }
    }

    return ContactMatchResult(contactName = null, matchReason = "UNMAPPED")
  }

  /** Reads local contact display names read-only if READ_CONTACTS is granted; returns empty list otherwise. */
  fun loadLocalContactNames(context: Context): List<String> {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
      return emptyList()
    }
    val names = LinkedHashSet<String>()
    try {
      context.contentResolver.query(
        ContactsContract.Contacts.CONTENT_URI,
        arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
        null,
        null,
        null,
      )?.use { cursor ->
        val idx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
        if (idx >= 0) {
          while (cursor.moveToNext() && names.size < 500) {
            cursor.getString(idx)?.trim()?.takeIf { it.length >= 3 }?.let { names.add(it) }
          }
        }
      }
    } catch (_: Throwable) {
    }
    return names.toList()
  }

  private const val ALIAS_PREFS = "solomonprime_ble_contact_aliases"

  fun loadLocalAliases(context: Context): Map<String, String> {
    val prefs = context.getSharedPreferences(ALIAS_PREFS, Context.MODE_PRIVATE)
    return prefs.all.mapNotNull { (k, v) ->
      val s = (v as? String)?.trim()
      if (k.isNotBlank() && !s.isNullOrBlank()) k.uppercase(Locale.US) to s else null
    }.toMap()
  }

  fun saveLocalAlias(context: Context, runtimeAddress: String, contactLabel: String) {
    val key = runtimeAddress.trim().uppercase(Locale.US)
    if (key.isEmpty()) return
    val prefs = context.getSharedPreferences(ALIAS_PREFS, Context.MODE_PRIVATE)
    val clean = contactLabel.trim()
    prefs.edit {
      if (clean.isEmpty()) remove(key) else putString(key, clean)
    }
  }
}
