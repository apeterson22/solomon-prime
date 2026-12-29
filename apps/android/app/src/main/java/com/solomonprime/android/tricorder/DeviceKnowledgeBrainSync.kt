package com.solomonprime.android.tricorder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
enum class KnowledgeSyncState {
  SYNCED,
  PENDING_SYNC,
  LOCAL_ONLY,
}

@Serializable
data class MappedDeviceKnowledgeRecord(
  val deviceId: String,
  val hardwareFingerprintHash: String = "",
  val displayName: String,
  val deviceType: String = "UNKNOWN",
  val category: String = "",
  val transport: String = "unknown",
  val vendorOui: String = "",
  val locationLabel: String = "",
  val floorOrZone: String = "",
  val coordFrame: String = "home-local-v1",
  val xMeters: Double? = null,
  val yMeters: Double? = null,
  val zMeters: Double? = null,
  val uncertaintyMeters: Double? = null,
  val gpsLatitude: Double? = null,
  val gpsLongitude: Double? = null,
  val gpsAltitudeMeters: Double? = null,
  val gpsAccuracyMeters: Float? = null,
  val positionProvenance: String = "unlocated_signal",
  val positionVerified: Boolean = false,
  val discoveredBy: String,
  val discoveredAtMs: Long,
  val taggedBy: String,
  val taggedAtMs: Long,
  val lastSeenBy: String,
  val lastSeenAtMs: Long,
  val sightingCount: Int = 1,
  val contactAlias: String = "",
  val notes: String = "",
  val tags: List<String> = emptyList(),
  val serviceUuids: List<String> = emptyList(),
  val rssiDbm: Int? = null,
  val frequencyMhz: Int? = null,
  val channel: Int? = null,
  val band: String = "",
  val searchKeywords: List<String> = emptyList(),
  val syncState: KnowledgeSyncState = KnowledgeSyncState.PENDING_SYNC,
  val lastSyncStatus: String = "",
)

data class DeviceTagDraft(
  val displayName: String = "",
  val deviceType: String = "UNKNOWN",
  val category: String = "",
  val transport: String = "unknown",
  val rawFingerprint: String = "",
  val vendorOui: String = "",
  val locationLabel: String = "",
  val floorOrZone: String = "",
  val xMeters: Double? = null,
  val yMeters: Double? = null,
  val zMeters: Double? = null,
  val uncertaintyMeters: Double? = null,
  val gpsLatitude: Double? = null,
  val gpsLongitude: Double? = null,
  val gpsAltitudeMeters: Double? = null,
  val gpsAccuracyMeters: Float? = null,
  val positionProvenance: String? = null,
  val positionVerified: Boolean = false,
  val discoveredBy: String = "",
  val taggedBy: String = "",
  val contactAlias: String = "",
  val notes: String = "",
  val tagsCsv: String = "",
  val serviceUuids: List<String> = emptyList(),
  val rssiDbm: Int? = null,
  val frequencyMhz: Int? = null,
  val channel: Int? = null,
  val band: String = "",
)

data class DeviceKnowledgeBrainState(
  val records: List<MappedDeviceKnowledgeRecord> = emptyList(),
  val lastStatusMessage: String = "",
) {
  val syncedCount: Int get() = records.count { it.syncState == KnowledgeSyncState.SYNCED }
  val pendingCount: Int get() = records.count { it.syncState == KnowledgeSyncState.PENDING_SYNC }
}

/**
 * Pure JVM helper matching SolomonPrime's controller DeviceKnowledgeBrain schema
 * (canonical ID derivation, SHA-256 fingerprint hashing, vector keyword expansion, and JSON payload).
 */
object DeviceKnowledgeBrainFormatter {
  private val slugRegex = Regex("[^a-z0-9]+")

  private val typeSynonyms: Map<String, List<String>> = mapOf(
    "PHONE_NODE" to listOf("phone", "smartphone", "mobile", "handset", "android"),
    "BIOMETRIC_RING" to listOf("ring", "smart-ring", "wearable", "biometric", "health"),
    "WIFI_ROUTER" to listOf("router", "access-point", "ap", "wifi", "wireless", "mesh"),
    "TV_DISPLAY" to listOf("tv", "television", "display", "screen", "roku"),
    "AUDIO_SPEAKER" to listOf("speaker", "audio", "soundbar", "headphones", "earbuds"),
    "IOT_BEACON" to listOf("iot", "beacon", "tracker", "sensor", "smart-home"),
    "CONTROLLER_SERVER" to listOf("controller", "server", "host", "workstation"),
    "MANUAL_ANCHOR" to listOf("anchor", "reference", "calibration-point", "landmark"),
    "TRIANGULATED_TARGET" to listOf("target", "triangulated", "localized", "bearing"),
  )

  fun slug(value: String): String =
    slugRegex.replace(value.trim().lowercase(Locale.US), "-").trim('-').take(48)

  fun sha256Hex(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
  }

  fun hashFingerprint(rawIdentifier: String): String {
    val clean = rawIdentifier.trim().lowercase(Locale.US)
    return if (clean.isEmpty()) "" else sha256Hex(clean).take(24)
  }

  fun deriveCanonicalDeviceId(
    rawFingerprint: String = "",
    deviceType: String = "UNKNOWN",
    displayName: String = "",
    transport: String = "unknown",
  ): String {
    val fp = rawFingerprint.trim().lowercase(Locale.US)
    val normType = deviceType.trim().uppercase(Locale.US).replace('-', '_').replace(' ', '_')
    val normTr = transport.trim().lowercase(Locale.US).replace('-', '_').replace(' ', '_')
    val seed = if (fp.isNotEmpty()) "fp|$fp" else "name|$normType|$normTr|${slug(displayName)}"
    return "dev-${sha256Hex(seed).take(12)}"
  }

  fun buildVectorSearchKeywords(record: MappedDeviceKnowledgeRecord): List<String> {
    val out = linkedSetOf(
      "mapped-device",
      "device-knowledge",
      "type:${record.deviceType.lowercase(Locale.US)}",
      "transport:${record.transport.lowercase(Locale.US)}",
      "discovered-by:${slug(record.discoveredBy)}",
      "tagged-by:${slug(record.taggedBy)}",
      "provenance:${record.positionProvenance}",
      if (record.positionVerified) "position:verified" else "position:unverified",
    )
    typeSynonyms[record.deviceType]?.let { out.addAll(it) }
    if (record.locationLabel.isNotBlank()) out.add("location:${slug(record.locationLabel)}")
    if (record.floorOrZone.isNotBlank()) out.add("zone:${slug(record.floorOrZone)}")
    if (record.vendorOui.isNotBlank()) out.add("vendor:${slug(record.vendorOui)}")
    if (record.contactAlias.isNotBlank()) out.add("contact:${slug(record.contactAlias)}")
    if (record.band.isNotBlank()) out.add("band:${slug(record.band)}")
    record.tags.mapNotNull { slug(it).ifBlank { null } }.forEach { out.add(it) }
    return out.toList()
  }

  fun toControllerPayloadJson(record: MappedDeviceKnowledgeRecord): JsonObject =
    buildJsonObject {
      put("device_id", JsonPrimitive(record.deviceId))
      put("hardware_fingerprint_hash", JsonPrimitive(record.hardwareFingerprintHash))
      put("display_name", JsonPrimitive(record.displayName))
      put("device_type", JsonPrimitive(record.deviceType))
      put("category", JsonPrimitive(record.category))
      put("transport", JsonPrimitive(record.transport))
      put("vendor_oui", JsonPrimitive(record.vendorOui))
      put("location_label", JsonPrimitive(record.locationLabel))
      put("floor_or_zone", JsonPrimitive(record.floorOrZone))
      put("coord_frame", JsonPrimitive(record.coordFrame))
      record.xMeters?.let { put("x_meters", JsonPrimitive(it)) }
      record.yMeters?.let { put("y_meters", JsonPrimitive(it)) }
      record.zMeters?.let { put("z_meters", JsonPrimitive(it)) }
      record.uncertaintyMeters?.let { put("uncertainty_meters", JsonPrimitive(it)) }
      put("position_provenance", JsonPrimitive(record.positionProvenance))
      put("position_verified", JsonPrimitive(record.positionVerified))
      put("discovered_by", JsonPrimitive(record.discoveredBy))
      put("discovered_at", JsonPrimitive(record.discoveredAtMs / 1000.0))
      put("tagged_by", JsonPrimitive(record.taggedBy))
      put("tagged_at", JsonPrimitive(record.taggedAtMs / 1000.0))
      put("last_seen_by", JsonPrimitive(record.lastSeenBy))
      put("last_seen_at", JsonPrimitive(record.lastSeenAtMs / 1000.0))
      put("sighting_count", JsonPrimitive(record.sightingCount))
      put("contact_alias", JsonPrimitive(record.contactAlias))
      put("notes", JsonPrimitive(record.notes))
      put("tags", JsonArray(record.tags.map { JsonPrimitive(it) }))
      put("service_uuids", JsonArray(record.serviceUuids.map { JsonPrimitive(it) }))
      put("search_keywords", JsonArray(record.searchKeywords.map { JsonPrimitive(it) }))
      put(
        "rf_metadata",
        buildJsonObject {
          record.rssiDbm?.let { put("rssi_dbm", JsonPrimitive(it)) }
          record.frequencyMhz?.let { put("frequency_mhz", JsonPrimitive(it)) }
          record.channel?.let { put("channel", JsonPrimitive(it)) }
          if (record.band.isNotBlank()) put("band", JsonPrimitive(record.band))
          record.gpsLatitude?.let { put("gps_lat", JsonPrimitive(it)) }
          record.gpsLongitude?.let { put("gps_lon", JsonPrimitive(it)) }
          record.gpsAltitudeMeters?.let { put("gps_altitude_m", JsonPrimitive(it)) }
          record.gpsAccuracyMeters?.let { put("gps_accuracy_m", JsonPrimitive(it)) }
        },
      )
    }
}

/**
 * Durable local store + HTTPS Knowledge Brain sync client for mapped/identified devices.
 * Preserves original discoverer attribution, enforces spatial provenance honesty, and
 * syncs queued records cleanly to the SolomonPrime controller whenever reachable.
 */
class DeviceKnowledgeBrainStore(
  private val read: () -> String?,
  private val write: (String) -> Boolean,
  private val httpClient: OkHttpClient =
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(10, TimeUnit.SECONDS)
      .writeTimeout(10, TimeUnit.SECONDS)
      .build(),
) {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }
  private val _state = MutableStateFlow(loadInitial())
  val state: StateFlow<DeviceKnowledgeBrainState> = _state.asStateFlow()

  private fun loadInitial(): DeviceKnowledgeBrainState {
    val raw = read()?.trim().orEmpty()
    if (raw.isEmpty()) return DeviceKnowledgeBrainState()
    return try {
      val list = json.decodeFromString<List<MappedDeviceKnowledgeRecord>>(raw)
      DeviceKnowledgeBrainState(records = list)
    } catch (_: Throwable) {
      DeviceKnowledgeBrainState(lastStatusMessage = "Local brain store unreadable; preserving existing file.")
    }
  }

  private fun persist(records: List<MappedDeviceKnowledgeRecord>, status: String): Boolean {
    val ok = write(json.encodeToString(records))
    _state.value = DeviceKnowledgeBrainState(
      records = records,
      lastStatusMessage = if (ok) status else "Local persistence failed; check storage.",
    )
    return ok
  }

  fun upsertLocal(draft: DeviceTagDraft, nowMs: Long = System.currentTimeMillis()): MappedDeviceKnowledgeRecord {
    val cleanName = draft.displayName.trim().ifEmpty { throw IllegalArgumentException("Device name is required") }
    val cleanDiscoverer = draft.discoveredBy.trim().ifEmpty { "mobile-edge-node" }
    val cleanTagger = draft.taggedBy.trim().ifEmpty { cleanDiscoverer }
    val normType = draft.deviceType.trim().uppercase(Locale.US).replace('-', '_').replace(' ', '_').ifEmpty { "UNKNOWN" }
    val normTr = draft.transport.trim().lowercase(Locale.US).replace('-', '_').replace(' ', '_').ifEmpty { "unknown" }
    val fpHash = DeviceKnowledgeBrainFormatter.hashFingerprint(draft.rawFingerprint)
    val id = DeviceKnowledgeBrainFormatter.deriveCanonicalDeviceId(
      rawFingerprint = draft.rawFingerprint,
      deviceType = normType,
      displayName = cleanName,
      transport = normTr,
    )

    val existing = _state.value.records.firstOrNull {
      it.deviceId == id || (fpHash.isNotEmpty() && it.hardwareFingerprintHash == fpHash)
    }
    val hasCoords = draft.xMeters != null && draft.yMeters != null
    val cleanLoc = draft.locationLabel.trim()
    val prov = draft.positionProvenance?.trim()?.lowercase(Locale.US)?.ifBlank { null }
      ?: when {
        hasCoords -> "triangulated_estimate"
        cleanLoc.isNotEmpty() -> "room_tagged"
        else -> "unlocated_signal"
      }
    val verified = draft.positionVerified && hasCoords && (prov == "calibrated_3d" || prov == "manual_anchor")

    val parsedTags = draft.tagsCsv
      .split(",")
      .map { it.trim() }
      .filter { it.isNotEmpty() }

    val mergedTags = ((existing?.tags.orEmpty()) + parsedTags).distinct()
    val mergedUuids = ((existing?.serviceUuids.orEmpty()) + draft.serviceUuids).distinct()

    val base = MappedDeviceKnowledgeRecord(
      deviceId = existing?.deviceId ?: id,
      hardwareFingerprintHash = fpHash.ifEmpty { existing?.hardwareFingerprintHash.orEmpty() },
      displayName = cleanName,
      deviceType = normType,
      category = draft.category.trim().ifEmpty { existing?.category.orEmpty().ifEmpty { normType.lowercase(Locale.US) } },
      transport = normTr,
      vendorOui = draft.vendorOui.trim().ifEmpty { existing?.vendorOui.orEmpty() },
      locationLabel = cleanLoc.ifEmpty { existing?.locationLabel.orEmpty() },
      floorOrZone = draft.floorOrZone.trim().ifEmpty { existing?.floorOrZone.orEmpty() },
      xMeters = draft.xMeters ?: existing?.xMeters,
      yMeters = draft.yMeters ?: existing?.yMeters,
      zMeters = draft.zMeters ?: existing?.zMeters,
      uncertaintyMeters = draft.uncertaintyMeters ?: existing?.uncertaintyMeters,
      gpsLatitude = draft.gpsLatitude ?: existing?.gpsLatitude,
      gpsLongitude = draft.gpsLongitude ?: existing?.gpsLongitude,
      gpsAltitudeMeters = draft.gpsAltitudeMeters ?: existing?.gpsAltitudeMeters,
      gpsAccuracyMeters = draft.gpsAccuracyMeters ?: existing?.gpsAccuracyMeters,
      positionProvenance = prov,
      positionVerified = verified,
      // Always preserve original discoverer & discovery timestamp on updates!
      discoveredBy = existing?.discoveredBy ?: cleanDiscoverer,
      discoveredAtMs = existing?.discoveredAtMs ?: nowMs,
      taggedBy = cleanTagger,
      taggedAtMs = nowMs,
      lastSeenBy = cleanDiscoverer,
      lastSeenAtMs = nowMs,
      sightingCount = (existing?.sightingCount ?: 0) + 1,
      contactAlias = draft.contactAlias.trim().ifEmpty { existing?.contactAlias.orEmpty() },
      notes = draft.notes.trim().ifEmpty { existing?.notes.orEmpty() },
      tags = mergedTags,
      serviceUuids = mergedUuids,
      rssiDbm = draft.rssiDbm ?: existing?.rssiDbm,
      frequencyMhz = draft.frequencyMhz ?: existing?.frequencyMhz,
      channel = draft.channel ?: existing?.channel,
      band = draft.band.trim().ifEmpty { existing?.band.orEmpty() },
      syncState = KnowledgeSyncState.PENDING_SYNC,
      lastSyncStatus = "Saved locally; pending SolomonPrime Brain sync",
    )
    val enriched = base.copy(searchKeywords = DeviceKnowledgeBrainFormatter.buildVectorSearchKeywords(base))
    val updatedList = listOf(enriched) + _state.value.records.filterNot { it.deviceId == enriched.deviceId }
    persist(updatedList, "Tagged ${enriched.displayName} locally (${updatedList.size} in Brain index)")
    return enriched
  }

  suspend fun saveAndSync(
    draft: DeviceTagDraft,
    controllerBaseUrl: String?,
    bearerToken: String?,
    nowMs: Long = System.currentTimeMillis(),
  ): MappedDeviceKnowledgeRecord {
    val saved = upsertLocal(draft, nowMs = nowMs)
    return syncRecordToController(saved, controllerBaseUrl, bearerToken)
  }

  suspend fun syncPending(controllerBaseUrl: String?, bearerToken: String?): Int {
    val pending = _state.value.records.filter { it.syncState == KnowledgeSyncState.PENDING_SYNC }
    var synced = 0
    for (rec in pending) {
      val res = syncRecordToController(rec, controllerBaseUrl, bearerToken)
      if (res.syncState == KnowledgeSyncState.SYNCED) synced++
    }
    return synced
  }

  /**
   * Wide-area GPS + Map sync over Wi-Fi LAN or Tailscale VPN:
   * 1. Upserts this phone/barn-tablet node with its live GPS coordinates (when available),
   * 2. Pushes any locally queued tagged devices,
   * 3. Pulls all synced remote nodes/barns/devices from the controller Knowledge Brain.
   */
  suspend fun syncNodeGpsAndPullMap(
    nodeLabel: String,
    nodeFingerprint: String,
    locationLabel: String,
    latitude: Double?,
    longitude: Double?,
    altitudeMeters: Double?,
    accuracyMeters: Float?,
    controllerBaseUrl: String?,
    bearerToken: String?,
  ): Int {
    if (GeoCoordinateMath.isValidCoordinate(latitude, longitude)) {
      saveAndSync(
        DeviceTagDraft(
          displayName = nodeLabel.ifBlank { "SolomonPrime Mobile Node" },
          deviceType = "PHONE_NODE",
          category = "mesh_node",
          transport = "gps_mesh",
          rawFingerprint = nodeFingerprint.ifBlank { "node:$nodeLabel" },
          locationLabel = locationLabel.ifBlank { "GPS Mesh Node" },
          gpsLatitude = latitude,
          gpsLongitude = longitude,
          gpsAltitudeMeters = altitudeMeters,
          gpsAccuracyMeters = accuracyMeters,
          positionProvenance = "gps_fix",
          positionVerified = (accuracyMeters != null && accuracyMeters <= 25f),
          discoveredBy = nodeLabel,
          taggedBy = nodeLabel,
          tagsCsv = "mesh-node,gps-synced",
        ),
        controllerBaseUrl = controllerBaseUrl,
        bearerToken = bearerToken,
      )
    }
    syncPending(controllerBaseUrl, bearerToken)
    return pullFromController(controllerBaseUrl, bearerToken)
  }

  suspend fun pullFromController(
    controllerBaseUrl: String?,
    bearerToken: String?,
    limit: Int = 50,
  ): Int =
    withContext(Dispatchers.IO) {
      val base = controllerBaseUrl?.trim()?.trimEnd('/').orEmpty()
      if (base.isEmpty() || (!base.startsWith("https://") && !base.startsWith("http://"))) {
        persist(_state.value.records, "Controller offline — using local cached map (${_state.value.records.size})")
        return@withContext 0
      }
      val reqBuilder = Request.Builder().url("$base/api/v1/knowledge/devices/search?q=&limit=$limit").get()
      val token = bearerToken?.trim().orEmpty()
      if (token.isNotEmpty()) {
        reqBuilder.header("Authorization", "Bearer $token")
      }
      try {
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
          if (!resp.isSuccessful) {
            persist(_state.value.records, "Map pull HTTP ${resp.code} — local cache preserved")
            return@withContext 0
          }
          val body = resp.body.string()
          val root = json.parseToJsonElement(body).jsonObject
          val arr = root["results"]?.jsonArray ?: return@withContext 0
          val byId = _state.value.records.associateBy { it.deviceId }.toMutableMap()
          var merged = 0
          for (el in arr) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val id = obj["device_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val name = obj["display_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            val rf = runCatching { obj["rf_metadata"]?.jsonObject }.getOrNull()
            val existing = byId[id]
            val lat = rf?.get("gps_lat")?.jsonPrimitive?.doubleOrNull ?: existing?.gpsLatitude
            val lon = rf?.get("gps_lon")?.jsonPrimitive?.doubleOrNull ?: existing?.gpsLongitude
            val alt = rf?.get("gps_altitude_m")?.jsonPrimitive?.doubleOrNull ?: existing?.gpsAltitudeMeters
            val acc = rf?.get("gps_accuracy_m")?.jsonPrimitive?.floatOrNull ?: existing?.gpsAccuracyMeters
            val rec = MappedDeviceKnowledgeRecord(
              deviceId = id,
              hardwareFingerprintHash = obj["hardware_fingerprint_hash"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              displayName = name,
              deviceType = obj["device_type"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN",
              category = obj["category"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              transport = obj["transport"]?.jsonPrimitive?.contentOrNull ?: "unknown",
              vendorOui = obj["vendor_oui"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              locationLabel = obj["location_label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              floorOrZone = obj["floor_or_zone"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              coordFrame = obj["coord_frame"]?.jsonPrimitive?.contentOrNull ?: "home-local-v1",
              xMeters = obj["x_meters"]?.jsonPrimitive?.doubleOrNull ?: existing?.xMeters,
              yMeters = obj["y_meters"]?.jsonPrimitive?.doubleOrNull ?: existing?.yMeters,
              zMeters = obj["z_meters"]?.jsonPrimitive?.doubleOrNull ?: existing?.zMeters,
              uncertaintyMeters = obj["uncertainty_meters"]?.jsonPrimitive?.doubleOrNull ?: existing?.uncertaintyMeters,
              gpsLatitude = lat,
              gpsLongitude = lon,
              gpsAltitudeMeters = alt,
              gpsAccuracyMeters = acc,
              positionProvenance = obj["position_provenance"]?.jsonPrimitive?.contentOrNull ?: "unlocated_signal",
              positionVerified = existing?.positionVerified ?: false,
              discoveredBy = obj["discovered_by"]?.jsonPrimitive?.contentOrNull ?: "controller",
              discoveredAtMs = ((obj["discovered_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000.0).toLong().takeIf { it > 0L }
                ?: existing?.discoveredAtMs ?: System.currentTimeMillis(),
              taggedBy = obj["tagged_by"]?.jsonPrimitive?.contentOrNull ?: "controller",
              taggedAtMs = ((obj["tagged_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000.0).toLong().takeIf { it > 0L }
                ?: existing?.taggedAtMs ?: System.currentTimeMillis(),
              lastSeenBy = obj["last_seen_by"]?.jsonPrimitive?.contentOrNull ?: "controller",
              lastSeenAtMs = ((obj["last_seen_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000.0).toLong().takeIf { it > 0L }
                ?: System.currentTimeMillis(),
              sightingCount = obj["sighting_count"]?.jsonPrimitive?.intOrNull ?: (existing?.sightingCount ?: 1),
              contactAlias = obj["contact_alias"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
              rssiDbm = rf?.get("rssi_dbm")?.jsonPrimitive?.intOrNull ?: existing?.rssiDbm,
              band = rf?.get("band")?.jsonPrimitive?.contentOrNull ?: existing?.band.orEmpty(),
              syncState = KnowledgeSyncState.SYNCED,
              lastSyncStatus = "Synced from SolomonPrime Knowledge Brain",
            )
            byId[id] = rec
            merged++
          }
          val sorted = byId.values.sortedByDescending { it.lastSeenAtMs }
          persist(sorted, "Wide-area GPS/Map synced ($merged controller record(s))")
          merged
        }
      } catch (t: Throwable) {
        persist(_state.value.records, "Map pull failed (${t.javaClass.simpleName})")
        0
      }
    }

  private suspend fun syncRecordToController(
    record: MappedDeviceKnowledgeRecord,
    controllerBaseUrl: String?,
    bearerToken: String?,
  ): MappedDeviceKnowledgeRecord =
    withContext(Dispatchers.IO) {
      val base = controllerBaseUrl?.trim()?.trimEnd('/').orEmpty()
      if (base.isEmpty() || (!base.startsWith("https://") && !base.startsWith("http://"))) {
        return@withContext updateSyncStatus(
          record.deviceId,
          KnowledgeSyncState.PENDING_SYNC,
          "Controller offline — queued locally for Brain sync",
        ) ?: record
      }
      val payload = DeviceKnowledgeBrainFormatter.toControllerPayloadJson(record).toString()
      val reqBuilder =
        Request.Builder()
          .url("$base/api/v1/knowledge/devices/upsert")
          .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
      val token = bearerToken?.trim().orEmpty()
      if (token.isNotEmpty()) {
        reqBuilder.header("Authorization", "Bearer $token")
      }
      try {
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
          if (resp.isSuccessful) {
            updateSyncStatus(
              record.deviceId,
              KnowledgeSyncState.SYNCED,
              "Synced to SolomonPrime Knowledge Brain (HTTP ${resp.code})",
            ) ?: record
          } else {
            updateSyncStatus(
              record.deviceId,
              KnowledgeSyncState.PENDING_SYNC,
              "Queued locally (controller HTTP ${resp.code})",
            ) ?: record
          }
        }
      } catch (t: Throwable) {
        updateSyncStatus(
          record.deviceId,
          KnowledgeSyncState.PENDING_SYNC,
          "Queued locally (${t.javaClass.simpleName})",
        ) ?: record
      }
    }

  private fun updateSyncStatus(
    deviceId: String,
    syncState: KnowledgeSyncState,
    message: String,
  ): MappedDeviceKnowledgeRecord? {
    val current = _state.value.records
    var updatedRecord: MappedDeviceKnowledgeRecord? = null
    val next = current.map { item ->
      if (item.deviceId == deviceId) {
        item.copy(syncState = syncState, lastSyncStatus = message).also { updatedRecord = it }
      } else {
        item
      }
    }
    if (updatedRecord != null) {
      persist(next, message)
    }
    return updatedRecord
  }

  fun searchLocal(query: String): List<MappedDeviceKnowledgeRecord> {
    val tokens = query.trim().lowercase(Locale.US).split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return _state.value.records
    return _state.value.records.filter { rec ->
      val hay = buildString {
        append(rec.displayName).append(' ')
        append(rec.deviceType).append(' ')
        append(rec.locationLabel).append(' ')
        append(rec.floorOrZone).append(' ')
        append(rec.discoveredBy).append(' ')
        append(rec.taggedBy).append(' ')
        append(rec.contactAlias).append(' ')
        append(rec.vendorOui).append(' ')
        append(rec.notes).append(' ')
        append(rec.tags.joinToString(" ")).append(' ')
        append(rec.searchKeywords.joinToString(" "))
      }.lowercase(Locale.US)
      tokens.all { hay.contains(it) }
    }
  }
}
