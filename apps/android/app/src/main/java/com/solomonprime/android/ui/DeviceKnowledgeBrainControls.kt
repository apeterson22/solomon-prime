package com.solomonprime.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.solomonprime.android.tricorder.DeviceKnowledgeBrainStore
import com.solomonprime.android.tricorder.DeviceTagDraft
import com.solomonprime.android.tricorder.GeoCoordinateMath
import com.solomonprime.android.tricorder.KnowledgeSyncState
import kotlinx.coroutines.launch
import java.util.Locale

private val BRAIN_SHARP = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)

@Composable
fun DeviceKnowledgeBrainSummaryCard(
  store: DeviceKnowledgeBrainStore,
  defaultActor: String,
  controllerBaseUrl: String?,
  bearerToken: String?,
  onRequestTagNew: () -> Unit,
  localLatitude: Double? = null,
  localLongitude: Double? = null,
  localAltitudeM: Double? = null,
  localAccuracyM: Float? = null,
) {
  val state by store.state.collectAsState()
  val scope = rememberCoroutineScope()
  var syncing by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }
  val filtered = remember(state.records, searchQuery) { store.searchLocal(searchQuery) }

  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .background(SolomonPrimeTokens.Obsidian, BRAIN_SHARP)
        .border(1.dp, SolomonPrimeTokens.CyanHairline, BRAIN_SHARP)
        .padding(8.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          "KNOWLEDGE BRAIN // MAPPED DEVICES",
          style = SolomonPrimeTokens.SectionHeadingStyle,
          color = SolomonPrimeTokens.Cyan,
        )
        Text(
          "INDEXED: ${state.records.size}  |  SYNCED: ${state.syncedCount}  |  QUEUED: ${state.pendingCount}",
          style = SolomonPrimeTokens.TabularReadoutStyle,
          color = SolomonPrimeTokens.TextSecondary,
        )
        val gpsLine =
          if (GeoCoordinateMath.isValidCoordinate(localLatitude, localLongitude)) {
            val acc = localAccuracyM?.let { String.format(Locale.US, " ±%.0fm", it) } ?: ""
            String.format(Locale.US, "GPS: %.5f, %.5f%s", localLatitude, localLongitude, acc)
          } else {
            "GPS: INDOOR / NO FIX (LAN & BRAIN MAP SYNC READY)"
          }
        Text(
          gpsLine,
          style = mobileCaption2,
          color = if (GeoCoordinateMath.isValidCoordinate(localLatitude, localLongitude)) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelBlue,
        )
      }
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
          modifier = Modifier.clickable { onRequestTagNew() },
          shape = BRAIN_SHARP,
          color = SolomonPrimeTokens.CyanSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
        ) {
          Text(
            "+ TAG DEVICE",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.Cyan,
          )
        }
        Surface(
          modifier = Modifier.clickable(enabled = !syncing) {
            syncing = true
            scope.launch {
              store.syncNodeGpsAndPullMap(
                nodeLabel = defaultActor,
                nodeFingerprint = "node:$defaultActor",
                locationLabel = if (GeoCoordinateMath.isValidCoordinate(localLatitude, localLongitude)) "GPS Field Node" else "Home/Barn Node",
                latitude = localLatitude,
                longitude = localLongitude,
                altitudeMeters = localAltitudeM,
                accuracyMeters = localAccuracyM,
                controllerBaseUrl = controllerBaseUrl,
                bearerToken = bearerToken,
              )
              syncing = false
            }
          },
          shape = BRAIN_SHARP,
          color = SolomonPrimeTokens.StatusMintSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
        ) {
          Text(
            if (syncing) "SYNCING..." else "SYNC MAP+GPS",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.StatusMint,
          )
        }
      }
    }

    if (state.lastStatusMessage.isNotBlank()) {
      Text(
        state.lastStatusMessage,
        style = mobileCaption2,
        color = if (state.pendingCount == 0 && state.records.isNotEmpty()) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
      )
    }

    if (state.records.isNotEmpty()) {
      OutlinedTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("SEARCH BRAIN (LOCATION / TYPE / FOUND BY / TAGGED BY)", style = mobileCaption2) },
        singleLine = true,
      )
      filtered.take(5).forEach { rec ->
        val syncColor = when (rec.syncState) {
          KnowledgeSyncState.SYNCED -> SolomonPrimeTokens.StatusMint
          KnowledgeSyncState.PENDING_SYNC -> SolomonPrimeTokens.StatusWarn
          KnowledgeSyncState.LOCAL_ONLY -> SolomonPrimeTokens.SteelBlue
        }
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .background(SolomonPrimeTokens.SlateGlass, BRAIN_SHARP)
              .border(1.dp, SolomonPrimeTokens.SteelHairline, BRAIN_SHARP)
              .padding(horizontal = 8.dp, vertical = 5.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
              "${rec.displayName} [${rec.deviceType}]",
              style = mobileCaption1,
              color = SolomonPrimeTokens.TextPrimary,
              modifier = Modifier.weight(1f),
            )
            Text(rec.syncState.name, style = mobileCaption2, color = syncColor)
          }
          Text(
            "LOC: ${rec.locationLabel.ifBlank { "Unassigned" }}" +
              (if (rec.floorOrZone.isNotBlank()) " (${rec.floorOrZone})" else "") +
              " · FOUND: ${rec.discoveredBy} · TAGGED: ${rec.taggedBy}",
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
          if (GeoCoordinateMath.isValidCoordinate(rec.gpsLatitude, rec.gpsLongitude)) {
            val geoText =
              if (GeoCoordinateMath.isValidCoordinate(localLatitude, localLongitude)) {
                val distM = GeoCoordinateMath.haversineDistanceMeters(
                  localLatitude!!,
                  localLongitude!!,
                  rec.gpsLatitude!!,
                  rec.gpsLongitude!!,
                )
                val brg = GeoCoordinateMath.initialBearingDegrees(
                  localLatitude,
                  localLongitude,
                  rec.gpsLatitude,
                  rec.gpsLongitude,
                )
                val dir = GeoCoordinateMath.cardinalDirection(brg)
                String.format(
                  Locale.US,
                  "GPS %.5f, %.5f · %s %s (%.0f°)",
                  rec.gpsLatitude,
                  rec.gpsLongitude,
                  GeoCoordinateMath.formatDistance(distM),
                  dir,
                  brg,
                )
              } else {
                String.format(Locale.US, "GPS %.5f, %.5f", rec.gpsLatitude, rec.gpsLongitude)
              }
            Text(
              geoText,
              style = SolomonPrimeTokens.TabularReadoutStyle,
              color = SolomonPrimeTokens.Cyan,
            )
          }
        }
      }
    } else {
      Text(
        "Tap TAG -> BRAIN on any Wi-Fi/BLE signal below or + TAG DEVICE to store location, finder ($defaultActor), and vector metadata.",
        style = mobileCaption2,
        color = SolomonPrimeTokens.TextSecondary,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagDeviceBrainDialog(
  initialDraft: DeviceTagDraft,
  store: DeviceKnowledgeBrainStore,
  controllerBaseUrl: String?,
  bearerToken: String?,
  onClose: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var displayName by remember(initialDraft) { mutableStateOf(initialDraft.displayName) }
  var deviceType by remember(initialDraft) { mutableStateOf(initialDraft.deviceType.ifBlank { "IOT_BEACON" }) }
  var locationLabel by remember(initialDraft) { mutableStateOf(initialDraft.locationLabel) }
  var floorOrZone by remember(initialDraft) { mutableStateOf(initialDraft.floorOrZone) }
  var discoveredBy by remember(initialDraft) { mutableStateOf(initialDraft.discoveredBy) }
  var taggedBy by remember(initialDraft) { mutableStateOf(initialDraft.taggedBy) }
  var contactAlias by remember(initialDraft) { mutableStateOf(initialDraft.contactAlias) }
  var tagsCsv by remember(initialDraft) { mutableStateOf(initialDraft.tagsCsv) }
  var notes by remember(initialDraft) { mutableStateOf(initialDraft.notes) }
  var saving by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }

  AlertDialog(
    onDismissRequest = { if (!saving) onClose() },
    title = {
      Text("TAG DEVICE TO KNOWLEDGE BRAIN", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
    },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          "Stores device identity, room/location, finder, tagger, RF/3D provenance, and vector search keywords for SolomonPrime-wide recall.",
          style = mobileCaption2,
          color = SolomonPrimeTokens.TextSecondary,
        )
        OutlinedTextField(
          value = displayName,
          onValueChange = { displayName = it; errorText = null },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("DEVICE NAME", style = mobileCaption2) },
          singleLine = true,
        )
        Text("DEVICE ICON / TYPE", style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          DeviceIconType.entries.forEach { icon ->
            val sel = deviceType == icon.name
            Surface(
              modifier = Modifier.clickable { deviceType = icon.name },
              shape = BRAIN_SHARP,
              color = if (sel) SolomonPrimeTokens.CyanSoft else SolomonPrimeTokens.Obsidian,
              border = BorderStroke(1.dp, if (sel) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.SteelHairline),
            ) {
              Box(modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                Text(
                  icon.shortLabel,
                  style = mobileCaption2,
                  color = if (sel) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
                )
              }
            }
          }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          OutlinedTextField(
            value = locationLabel,
            onValueChange = { locationLabel = it },
            modifier = Modifier.weight(1f),
            label = { Text("LOCATION / ROOM", style = mobileCaption2) },
            singleLine = true,
          )
          OutlinedTextField(
            value = floorOrZone,
            onValueChange = { floorOrZone = it },
            modifier = Modifier.weight(1f),
            label = { Text("FLOOR / ZONE", style = mobileCaption2) },
            singleLine = true,
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          OutlinedTextField(
            value = discoveredBy,
            onValueChange = { discoveredBy = it },
            modifier = Modifier.weight(1f),
            label = { Text("FOUND BY", style = mobileCaption2) },
            singleLine = true,
          )
          OutlinedTextField(
            value = taggedBy,
            onValueChange = { taggedBy = it },
            modifier = Modifier.weight(1f),
            label = { Text("TAGGED BY", style = mobileCaption2) },
            singleLine = true,
          )
        }
        OutlinedTextField(
          value = contactAlias,
          onValueChange = { contactAlias = it },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("CONTACT / OWNER ALIAS (OPTIONAL)", style = mobileCaption2) },
          singleLine = true,
        )
        OutlinedTextField(
          value = tagsCsv,
          onValueChange = { tagsCsv = it },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("SEARCH TAGS (COMMA SEPARATED)", style = mobileCaption2) },
          singleLine = true,
        )
        OutlinedTextField(
          value = notes,
          onValueChange = { notes = it },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("NOTES / CONTEXT", style = mobileCaption2) },
        )
        if (errorText != null) {
          Text(errorText.orEmpty(), style = mobileCaption2, color = SolomonPrimeTokens.StatusError)
        }
      }
    },
    confirmButton = {
      TextButton(
        enabled = !saving,
        onClick = {
          if (displayName.trim().isEmpty()) {
            errorText = "Device name is required."
            return@TextButton
          }
          saving = true
          val finalDraft = initialDraft.copy(
            displayName = displayName.trim(),
            deviceType = deviceType,
            locationLabel = locationLabel.trim(),
            floorOrZone = floorOrZone.trim(),
            discoveredBy = discoveredBy.trim().ifEmpty { "mobile-edge-node" },
            taggedBy = taggedBy.trim().ifEmpty { discoveredBy.trim().ifEmpty { "mobile-edge-node" } },
            contactAlias = contactAlias.trim(),
            tagsCsv = tagsCsv.trim(),
            notes = notes.trim(),
          )
          scope.launch {
            try {
              store.saveAndSync(finalDraft, controllerBaseUrl, bearerToken)
              saving = false
              onClose()
            } catch (t: Throwable) {
              saving = false
              errorText = t.message ?: "Failed to save device."
            }
          }
        },
      ) {
        Text(if (saving) "SAVING..." else "SAVE TO BRAIN")
      }
    },
    dismissButton = {
      TextButton(enabled = !saving, onClick = onClose) { Text("CANCEL") }
    },
  )
}
