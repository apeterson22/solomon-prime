package com.solomonprime.android.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.solomonprime.android.BuildConfig
import com.solomonprime.android.edge.AllowlistedRootAction
import com.solomonprime.android.edge.RootedEdgeController
import com.solomonprime.android.node.ControllerOtaUpdater
import com.solomonprime.android.node.MobileOtaCheckResult
import com.solomonprime.android.tricorder.AcousticSonarMatrixEngine
import com.solomonprime.android.tricorder.BleRingGattClient
import com.solomonprime.android.tricorder.BleRingGattState
import com.solomonprime.android.tricorder.BleMetadataAndContactMapper
import com.solomonprime.android.tricorder.BluetoothPeerMesh
import com.solomonprime.android.tricorder.DeviceKnowledgeBrainStore
import com.solomonprime.android.tricorder.DeviceTagDraft
import com.solomonprime.android.tricorder.EmSpectrumSnapshot
import com.solomonprime.android.tricorder.FoldablePosture
import com.solomonprime.android.tricorder.ManualReferenceStore
import com.solomonprime.android.tricorder.SonarBand
import com.solomonprime.android.tricorder.SonarPingFrame
import com.solomonprime.android.tricorder.Spatial4DControllerClient
import com.solomonprime.android.tricorder.Spatial4DSceneSnapshot
import com.solomonprime.android.tricorder.TricorderLiveTelemetry
import com.solomonprime.android.tricorder.TricorderSensorController
import com.solomonprime.android.tricorder.WifiThrottleState
import com.solomonprime.android.tricorder.WireframeStructureEngine
import com.solomonprime.android.tricorder.WireframeStructureStore
import com.solomonprime.android.tricorder.rememberFoldablePosture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private enum class TricorderSubDeck(val title: String) {
  SPECTRUM("EM / RF"),
  CAM_SOUND("CAM / SND"),
  MESH_TRIANG("MESH / TRI"),
  MAP("MAP"),
  SENSORS("SENSORS"),
  EDGE_ROOT("EDGE"),
}

private val SHARP_SHAPE = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)

/** Draws 4dp industrial cyan corner bracket ticks on primary HUD cards (zero heavy blur). */
private fun Modifier.hudCornerTicks(color: Color = SolomonPrimeTokens.Cyan): Modifier =
  this.drawBehind {
    val tick = 4.dp.toPx()
    val stroke = 1.25.dp.toPx()
    // Top-left
    drawLine(color, Offset(0f, 0f), Offset(tick, 0f), stroke)
    drawLine(color, Offset(0f, 0f), Offset(0f, tick), stroke)
    // Top-right
    drawLine(color, Offset(size.width, 0f), Offset(size.width - tick, 0f), stroke)
    drawLine(color, Offset(size.width, 0f), Offset(size.width, tick), stroke)
    // Bottom-left
    drawLine(color, Offset(0f, size.height), Offset(tick, size.height), stroke)
    drawLine(color, Offset(0f, size.height), Offset(0f, size.height - tick), stroke)
    // Bottom-right
    drawLine(color, Offset(size.width, size.height), Offset(size.width - tick, size.height), stroke)
    drawLine(color, Offset(size.width, size.height), Offset(size.width, size.height - tick), stroke)
  }

/**
 * Ported Tricorder Prime mobile UX (segmented scan deck, sweeping live FFT spectrum,
 * passive Wi-Fi/BLE channel survey, native sensor fusion, foldable tabletop/flex adaptation,
 * AMOLED burn-in safe mode, and allowlisted libsu edge controls) styled strictly in
 * SolomonPrime @tactical_cyan_hud tokens.
 */
@Composable
fun TricorderDeckScreen(
  amoledSafeMode: Boolean,
  onAmoledSafeModeChange: (Boolean) -> Unit,
  controller: TricorderSensorController,
  ringGatt: BleRingGattClient,
  modifier: Modifier = Modifier,
  initialMap: Boolean = false,
  manualReferences: ManualReferenceStore? = null,
  peerMesh: BluetoothPeerMesh? = null,
  deviceKnowledgeBrain: DeviceKnowledgeBrainStore? = null,
  wireframeStore: WireframeStructureStore? = null,
  localActorName: String = "mobile-edge-node",
  controllerBaseUrl: String? = null,
  controllerBearerToken: String? = null,
) {
  val telemetry by controller.telemetry.collectAsState()
  val ringState by ringGatt.state.collectAsState()
  val posture = rememberFoldablePosture()
  val actorLabel = remember(localActorName) { localActorName.trim().ifEmpty { "mobile-edge-node" } }
  var pendingBrainDraft by remember { mutableStateOf<DeviceTagDraft?>(null) }

  var activeSubDeck by remember(initialMap) {
    mutableStateOf(if (initialMap) TricorderSubDeck.MAP else TricorderSubDeck.SPECTRUM)
  }
  var pixelShiftStep by remember { mutableIntStateOf(0) }
  var rootApprovalId by remember { mutableStateOf("") }
  var rootReviewNote by remember { mutableStateOf("") }
  var rootActionStatus by remember { mutableStateOf("ROOT POLICY: EDGE_ROOT_FEATURES_ENABLED=false") }
  val otaContext = LocalContext.current
  val otaScope = rememberCoroutineScope()
  var otaCheckResult by remember { mutableStateOf<MobileOtaCheckResult?>(null) }
  var otaBusy by remember { mutableStateOf(false) }
  var otaStatusLine by remember { mutableStateOf("WIRELESS OTA: READY TO CHECK SOLOMONPRIME") }

  // Auto-check wireless OTA manifest from SolomonPrime controller on launch & every 5 minutes
  LaunchedEffect(controllerBaseUrl, controllerBearerToken) {
    if (controllerBaseUrl.isNullOrBlank()) return@LaunchedEffect
    while (true) {
      val res = ControllerOtaUpdater.checkForUpdate(controllerBaseUrl, controllerBearerToken)
      otaCheckResult = res
      if (!otaBusy) otaStatusLine = res.statusMessage
      delay(300_000L)
    }
  }

  val rootedController = remember {
    RootedEdgeController(
      rootedProfileEnabled = BuildConfig.ROOTED_EDGE_PROFILE,
      backendRootFeaturesEnabled = BuildConfig.EDGE_ROOT_FEATURES_ENABLED_DEFAULT,
    )
  }

  // Periodic subtle AMOLED burn-in pixel shift (2dp-4dp drift every 60s when AMOLED safe mode is ON)
  LaunchedEffect(amoledSafeMode) {
    if (!amoledSafeMode) {
      pixelShiftStep = 0
      return@LaunchedEffect
    }
    while (true) {
      delay(60_000L)
      pixelShiftStep = (pixelShiftStep + 1) % 6
    }
  }

  val shiftOffsets = remember {
    listOf(0 to 0, 2 to 0, 4 to 2, 2 to 4, 0 to 2, -2 to 0)
  }
  val (shiftX, shiftY) = if (amoledSafeMode) shiftOffsets[pixelShiftStep] else (0 to 0)
  val canvasBg = if (amoledSafeMode) SolomonPrimeTokens.ObsidianPure else SolomonPrimeTokens.Obsidian

  Column(
    modifier =
      modifier
        .fillMaxSize()
        .background(canvasBg)
        .offset(x = shiftX.dp, y = shiftY.dp)
        .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    // Segmented Tricorder header + Falcor contract status pill + posture badge
    HudDeckCard {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "SOLOMONPRIME // TRICORDER DECK",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          Text(
            text = "PROFILE: ${BuildConfig.PROFILE_ID.uppercase(Locale.US)} | POSTURE: ${posture.name} | SENSORS: ${telemetry.capabilities.totalSensorCount}",
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(text = "OLED SAFE", style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
          Switch(checked = amoledSafeMode, onCheckedChange = onAmoledSafeModeChange)
        }
      }
      val readyEntry = otaCheckResult?.remoteEntry?.takeIf { otaCheckResult?.updateAvailable == true }
      if (readyEntry != null) {
        Spacer(modifier = Modifier.height(6.dp))
        Surface(
          modifier = Modifier.fillMaxWidth().clickable(enabled = !otaBusy) {
            otaBusy = true
            otaScope.launch {
              val outcome = ControllerOtaUpdater.downloadVerifyAndInstall(
                context = otaContext,
                controllerBaseUrl = controllerBaseUrl,
                bearerToken = controllerBearerToken,
                entry = readyEntry,
                onProgress = { otaStatusLine = it },
              )
              otaStatusLine = outcome.getOrElse { "OTA ERROR: ${it.message ?: it.javaClass.simpleName}" }
              otaBusy = false
            }
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.StatusMintSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
        ) {
          Text(
            text = if (otaBusy) otaStatusLine else "WIRELESS OTA READY: v${readyEntry.versionName} (#${readyEntry.versionCode}) — TAP TO UPDATE",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.StatusMint,
          )
        }
      }
    }

    if (!initialMap) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        TricorderSubDeck.entries.filter { it != TricorderSubDeck.MAP }.forEach { tab ->
          val selected = activeSubDeck == tab
          Surface(
            modifier = Modifier.weight(1f).clickable { activeSubDeck = tab },
            shape = SHARP_SHAPE,
            color = if (selected) SolomonPrimeTokens.CyanSoft else SolomonPrimeTokens.SlateGlass,
            border = BorderStroke(
              SolomonPrimeTokens.BorderHairline,
              if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.SteelHairline,
            ),
          ) {
            Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
              Text(
                text = tab.title,
                style = SolomonPrimeTokens.SectionHeadingStyle,
                color = if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
              )
            }
          }
        }
      }
    } else if (activeSubDeck != TricorderSubDeck.MAP) {
      Text(
        text = "BACK TO MAP",
        modifier = Modifier.clickable { activeSubDeck = TricorderSubDeck.MAP }.padding(vertical = 8.dp),
        style = mobileCaption1,
        color = SolomonPrimeTokens.Cyan,
      )
    }

    // Adaptive content region (splits neatly on Foldable TABLETOP/BOOK_FLEX posture)
    val contentModifier = Modifier.weight(1f).fillMaxWidth()
    when (activeSubDeck) {
      TricorderSubDeck.SPECTRUM -> {
        if (posture == FoldablePosture.BOOK_FLEX) {
          Row(modifier = contentModifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(modifier = Modifier.weight(1f)) {
              EmSpectrumSweepPanel(
                em = telemetry.emSpectrum,
                onScanWifi = { controller.triggerPassiveSafeWifiScan() },
                onToggleBle = { controller.setBleScanEnabled(!telemetry.bleScanEnabled) },
                bleActive = telemetry.bleScanEnabled,
                onToggleSensors = { controller.setSensorReadingsEnabled(!telemetry.sensorReadingsEnabled) },
                sensorsActive = telemetry.sensorReadingsEnabled,
              )
            }
            Box(modifier = Modifier.weight(1f)) {
              RfSignalsListPanel(
                em = telemetry.emSpectrum,
                onConnectBleDevice = { addr, label ->
                  if (addr.isNotBlank()) {
                    ringGatt.connectAndInspect(addr, label)
                    activeSubDeck = TricorderSubDeck.SENSORS
                  }
                },
                onTagDeviceToBrain = if (deviceKnowledgeBrain != null) { draft ->
                  pendingBrainDraft = draft.copy(discoveredBy = actorLabel, taggedBy = actorLabel)
                } else null,
              )
            }
          }
        } else {
          Column(modifier = contentModifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EmSpectrumSweepPanel(
              em = telemetry.emSpectrum,
              onScanWifi = { controller.triggerPassiveSafeWifiScan() },
              onToggleBle = { controller.setBleScanEnabled(!telemetry.bleScanEnabled) },
              bleActive = telemetry.bleScanEnabled,
              onToggleSensors = { controller.setSensorReadingsEnabled(!telemetry.sensorReadingsEnabled) },
              sensorsActive = telemetry.sensorReadingsEnabled,
            )
            Box(modifier = Modifier.weight(1f)) {
              RfSignalsListPanel(
                em = telemetry.emSpectrum,
                onConnectBleDevice = { addr, label ->
                  if (addr.isNotBlank()) {
                    ringGatt.connectAndInspect(addr, label)
                    activeSubDeck = TricorderSubDeck.SENSORS
                  }
                },
                onTagDeviceToBrain = if (deviceKnowledgeBrain != null) { draft ->
                  pendingBrainDraft = draft.copy(discoveredBy = actorLabel, taggedBy = actorLabel)
                } else null,
              )
            }
          }
        }
      }

      TricorderSubDeck.CAM_SOUND -> {
        CameraAndAcousticScanPanel(
          telemetry = telemetry,
          controller = controller,
          modifier = contentModifier,
        )
      }

      TricorderSubDeck.MESH_TRIANG -> {
        if (peerMesh != null) {
          BluetoothMeshAndTriangulationPanel(
            telemetry = telemetry,
            controller = controller,
            peerMesh = peerMesh,
            manualReferences = manualReferences,
            modifier = contentModifier,
          )
        } else {
          HudDeckCard {
            Text("BT MESH UNAVAILABLE", style = mobileCaption1, color = SolomonPrimeTokens.StatusWarn)
          }
        }
      }

      TricorderSubDeck.MAP -> {
        val peerState = peerMesh?.state?.collectAsState()?.value
        val refState = manualReferences?.state?.collectAsState()?.value
        Column(
          modifier = contentModifier.verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          SpatialSurveyPanel(
            wifiCount = telemetry.emSpectrum.wifiObservations.size,
            bleCount = telemetry.emSpectrum.bleObservations.size,
            onScanWifi = { controller.triggerPassiveSafeWifiScan() },
            onToggleBle = { controller.setBleScanEnabled(!telemetry.bleScanEnabled) },
            bleActive = telemetry.bleScanEnabled,
            manualReferences = manualReferences,
            telemetry = telemetry,
            savedAnchors = refState?.references.orEmpty().filterNotNull(),
            connectedPeers = peerState?.connectedPeers.orEmpty(),
            onToggleSensors = { controller.setSensorReadingsEnabled(!telemetry.sensorReadingsEnabled) },
            onCalibrateAltitude = { controller.calibrateRelativeAltitude() },
            deviceKnowledgeBrain = deviceKnowledgeBrain,
            wireframeStore = wireframeStore,
            localActorName = actorLabel,
            controllerBaseUrl = controllerBaseUrl,
            controllerBearerToken = controllerBearerToken,
            onRequestTagNew = {
              pendingBrainDraft = DeviceTagDraft(
                displayName = "",
                deviceType = "IOT_BEACON",
                transport = "manual_anchor",
                discoveredBy = actorLabel,
                taggedBy = actorLabel,
                zMeters = telemetry.relativeAltitudeMeters?.toDouble(),
              )
            },
          )
          Box(modifier = Modifier.fillMaxWidth().height(260.dp)) {
            RfSignalsListPanel(
              em = telemetry.emSpectrum,
              onConnectBleDevice = { address, label ->
                if (address.isNotBlank()) {
                  ringGatt.connectAndInspect(address, label)
                  activeSubDeck = TricorderSubDeck.SENSORS
                }
              },
              onTagDeviceToBrain = if (deviceKnowledgeBrain != null) { draft ->
                pendingBrainDraft = draft.copy(discoveredBy = actorLabel, taggedBy = actorLabel)
              } else null,
            )
          }
        }
      }

      TricorderSubDeck.SENSORS -> {
        SensorsFusionPanel(
          telemetry = telemetry,
          ringState = ringState,
          onDisconnectRing = { ringGatt.disconnect() },
          onSaveContactAlias = { addr, contactName -> controller.assignBleContactAlias(addr, contactName) },
          onToggleAmbientDb = { controller.setAmbientDbEnabled(!telemetry.ambientAudioEnabled) },
          onToggleSensors = { controller.setSensorReadingsEnabled(!telemetry.sensorReadingsEnabled) },
          onTestChime = { controller.speakChimeAlert("Tricorder sensor telemetry nominal.") },
          modifier = contentModifier,
        )
      }

      TricorderSubDeck.EDGE_ROOT -> {
        EdgeHardwareAndRootPanel(
          telemetry = telemetry,
          approvalId = rootApprovalId,
          onApprovalIdChange = { rootApprovalId = it },
          reviewNote = rootReviewNote,
          onReviewNoteChange = { rootReviewNote = it },
          statusText = rootActionStatus,
          onRunRootAction = { action ->
            val res = rootedController.executeAllowlisted(action, rootApprovalId, rootReviewNote)
            rootActionStatus =
              if (res.ok) {
                "OK [${action.name}]: ${res.outputLines.joinToString(" | ").ifBlank { "DONE" }}"
              } else {
                "BLOCKED [${action.name}]: ${res.errorMessage}"
              }
          },
          otaCheckResult = otaCheckResult,
          otaBusy = otaBusy,
          otaStatusLine = otaStatusLine,
          onCheckOta = {
            if (!otaBusy) {
              otaBusy = true
              otaStatusLine = "CHECKING SOLOMONPRIME OTA MANIFEST..."
              otaScope.launch {
                val res = ControllerOtaUpdater.checkForUpdate(controllerBaseUrl, controllerBearerToken)
                otaCheckResult = res
                otaStatusLine = res.statusMessage
                otaBusy = false
              }
            }
          },
          onInstallOta = {
            val entry = otaCheckResult?.remoteEntry
            if (!otaBusy && entry != null) {
              otaBusy = true
              otaScope.launch {
                val outcome = ControllerOtaUpdater.downloadVerifyAndInstall(
                  context = otaContext,
                  controllerBaseUrl = controllerBaseUrl,
                  bearerToken = controllerBearerToken,
                  entry = entry,
                  onProgress = { otaStatusLine = it },
                )
                otaStatusLine = outcome.getOrElse { "OTA ERROR: ${it.message ?: it.javaClass.simpleName}" }
                otaBusy = false
              }
            }
          },
          modifier = contentModifier,
        )
      }
    }
  }

  val brainDraft = pendingBrainDraft
  if (brainDraft != null && deviceKnowledgeBrain != null) {
    TagDeviceBrainDialog(
      initialDraft = brainDraft,
      store = deviceKnowledgeBrain,
      controllerBaseUrl = controllerBaseUrl,
      bearerToken = controllerBearerToken,
      onClose = { pendingBrainDraft = null },
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpatialSurveyPanel(
  wifiCount: Int,
  bleCount: Int,
  onScanWifi: () -> Unit,
  onToggleBle: () -> Unit,
  bleActive: Boolean,
  manualReferences: ManualReferenceStore?,
  telemetry: TricorderLiveTelemetry,
  savedAnchors: List<com.solomonprime.android.tricorder.ManualReference>,
  connectedPeers: List<com.solomonprime.android.tricorder.BluetoothMeshPeerInfo>,
  onToggleSensors: () -> Unit,
  onCalibrateAltitude: () -> Boolean,
  deviceKnowledgeBrain: DeviceKnowledgeBrainStore? = null,
  wireframeStore: WireframeStructureStore? = null,
  localActorName: String = "mobile-edge-node",
  controllerBaseUrl: String? = null,
  controllerBearerToken: String? = null,
  onRequestTagNew: () -> Unit = {},
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var calibrationMessage by remember { mutableStateOf("") }
  var timeFraction by remember { mutableFloatStateOf(1.0f) }
  var sonicBusy by remember { mutableStateOf(false) }
  var autoSonarSweep by remember { mutableStateOf(false) }
  var sonarVisionEnabled by remember { mutableStateOf(true) }
  var sonarBand by remember { mutableStateOf(SonarBand.NEAR_ULTRASONIC) }
  var lastSonarFrame by remember { mutableStateOf<SonarPingFrame?>(null) }
  var sonarBaselineBins by remember { mutableStateOf<List<Float>?>(null) }
  var brainScene4D by remember { mutableStateOf<Spatial4DSceneSnapshot?>(null) }
  var roomCounter by remember { mutableIntStateOf(1) }
  val wfState = wireframeStore?.state?.collectAsState()?.value
  val brainState = deviceKnowledgeBrain?.state?.collectAsState()?.value

  LaunchedEffect(wireframeStore) {
    wireframeStore?.setDepthCapability(WireframeStructureEngine.probeDepthHardware(context))
  }

  // Pull live fused 4D House Scene (walls, reconstructed 3D objects, motion tracks, compute cluster) on Map open
  LaunchedEffect(controllerBaseUrl, controllerBearerToken) {
    if (!controllerBaseUrl.isNullOrBlank()) {
      brainScene4D = Spatial4DControllerClient.fetchScene4D(controllerBaseUrl, controllerBearerToken)
    }
  }

  // Continuous Dark Knight multi-phone Sonar Matrix sweep loop (1.8s cadence when AUTO SWEEP is toggled ON)
  LaunchedEffect(autoSonarSweep, sonarBand, controllerBaseUrl, controllerBearerToken) {
    while (autoSonarSweep) {
      val az = telemetry.azimuthDeg?.toDouble() ?: 0.0
      val frame = AcousticSonarMatrixEngine.runFmcwSonarPing(
        context = context,
        band = sonarBand,
        originX = 0.0,
        originY = 0.0,
        azimuthDeg = az,
        sourceNode = localActorName,
        previousBaseline = sonarBaselineBins,
      )
      lastSonarFrame = frame
      if (frame.ok && frame.rangeBins.isNotEmpty()) {
        sonarBaselineBins = AcousticSonarMatrixEngine.updateStaticBaseline(sonarBaselineBins, frame.rangeBins)
      }
      if (frame.mappedWall != null) {
        wireframeStore?.addWalls(listOf(frame.mappedWall), frame.message, connectedPeers.size)
        Spatial4DControllerClient.upsertWallAndFuse(
          wall = frame.mappedWall,
          controllerBaseUrl = controllerBaseUrl,
          bearerToken = controllerBearerToken,
          gpsLat = telemetry.gpsLatitude,
          gpsLon = telemetry.gpsLongitude,
        )
      } else {
        wireframeStore?.addWalls(emptyList(), frame.message, connectedPeers.size)
      }
      val topWifiRssi = telemetry.emSpectrum.wifiObservations.maxByOrNull { it.rssiDbm }?.rssiDbm?.toDouble()
      Spatial4DControllerClient.ingestLiveSignal(
        controllerBaseUrl = controllerBaseUrl,
        bearerToken = controllerBearerToken,
        nodeId = localActorName,
        zone = "House",
        targetKey = "sonar-matrix-${sonarBand.shortTag}",
        rssiDbm = topWifiRssi,
        emfUt = telemetry.emSpectrum.emfMagnitudeUt.toDouble().takeIf { it > 0.0 },
        acousticDb = frame.peakAcousticDb,
        vibrationG = telemetry.vibrationSpikeG.toDouble(),
        xMeters = 0.0,
        yMeters = 0.0,
        zMeters = telemetry.relativeAltitudeMeters?.toDouble() ?: 1.0,
      )
      if (!controllerBaseUrl.isNullOrBlank()) {
        brainScene4D = Spatial4DControllerClient.fetchScene4D(controllerBaseUrl, controllerBearerToken)
      }
      if (!frame.ok && frame.message.contains("permission", ignoreCase = true)) {
        autoSonarSweep = false
        break
      }
      delay(1800)
    }
  }

  val localWalls = remember(wfState?.walls, timeFraction) {
    wireframeStore?.wallsAtTimeFraction(timeFraction).orEmpty()
  }
  val visibleWalls = remember(localWalls, brainScene4D?.walls) {
    val remoteWalls = brainScene4D?.walls.orEmpty()
    (localWalls + remoteWalls).distinctBy { it.id }
  }

  HudDeckCard {
    Text("3D / 4D SONAR MATRIX & WIREFRAME MAP", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
    Text(
      "Wi-Fi: $wifiCount  |  BLE: $bleCount  |  Mesh: ${connectedPeers.size}  |  Walls: ${visibleWalls.size}  |  Obj: ${brainScene4D?.objects?.size ?: 0}",
      style = SolomonPrimeTokens.TabularReadoutStyle,
      color = SolomonPrimeTokens.TextPrimary,
    )
    wfState?.depthCapability?.let { cap ->
      Text(
        cap.statusLabel,
        style = mobileCaption2,
        color = if (cap.hasDepthLidar) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelBlue,
      )
    }
    brainScene4D?.takeIf { it.ok }?.let { sc ->
      Text(
        "4D BRAIN: ${sc.objects.size} obj · ${sc.motionTracks.size} motion · ${sc.computeNodeCount} nodes · GPU:${sc.wallFusionAssignedNode.ifBlank { "local" }}",
        style = mobileCaption2,
        color = SolomonPrimeTokens.StatusMint,
      )
    }
    Spacer(modifier = Modifier.height(6.dp))
    SpatialSurvey3DMapCanvas(
      telemetry = telemetry,
      savedAnchors = savedAnchors,
      connectedPeers = connectedPeers,
      wireframeWalls = visibleWalls,
      syncedBrainDevices = brainState?.records.orEmpty(),
      reconstructedObjects = brainScene4D?.objects.orEmpty(),
      controllerMotionTracks = brainScene4D?.motionTracks.orEmpty(),
      sonarFrame = lastSonarFrame,
      sonarVisionEnabled = sonarVisionEnabled,
      onToggleSonarVision = { sonarVisionEnabled = !sonarVisionEnabled },
      timeFraction = timeFraction,
      onTimeFractionChange = { timeFraction = it },
    )
    if (wireframeStore != null) {
      Spacer(modifier = Modifier.height(6.dp))
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Surface(
          modifier = Modifier.clickable(enabled = !sonicBusy) {
            sonicBusy = true
            scope.launch {
              val az = telemetry.azimuthDeg?.toDouble() ?: 0.0
              val frame = AcousticSonarMatrixEngine.runFmcwSonarPing(
                context = context,
                band = sonarBand,
                originX = 0.0,
                originY = 0.0,
                azimuthDeg = az,
                sourceNode = localActorName,
                previousBaseline = sonarBaselineBins,
              )
              lastSonarFrame = frame
              if (frame.ok && frame.rangeBins.isNotEmpty()) {
                sonarBaselineBins = AcousticSonarMatrixEngine.updateStaticBaseline(sonarBaselineBins, frame.rangeBins)
              }
              if (frame.mappedWall != null) {
                wireframeStore.addWalls(listOf(frame.mappedWall), frame.message, connectedPeers.size)
                Spatial4DControllerClient.upsertWallAndFuse(
                  wall = frame.mappedWall,
                  controllerBaseUrl = controllerBaseUrl,
                  bearerToken = controllerBearerToken,
                  gpsLat = telemetry.gpsLatitude,
                  gpsLon = telemetry.gpsLongitude,
                )
              } else {
                wireframeStore.addWalls(emptyList(), frame.message, connectedPeers.size)
              }
              val topWifiRssi = telemetry.emSpectrum.wifiObservations.maxByOrNull { it.rssiDbm }?.rssiDbm?.toDouble()
              Spatial4DControllerClient.ingestLiveSignal(
                controllerBaseUrl = controllerBaseUrl,
                bearerToken = controllerBearerToken,
                nodeId = localActorName,
                zone = "House",
                targetKey = "sonar-matrix-${sonarBand.shortTag}",
                rssiDbm = topWifiRssi,
                emfUt = telemetry.emSpectrum.emfMagnitudeUt.toDouble().takeIf { it > 0.0 },
                acousticDb = frame.peakAcousticDb,
                vibrationG = telemetry.vibrationSpikeG.toDouble(),
                xMeters = 0.0,
                yMeters = 0.0,
                zMeters = telemetry.relativeAltitudeMeters?.toDouble() ?: 1.0,
              )
              if (!controllerBaseUrl.isNullOrBlank()) {
                brainScene4D = Spatial4DControllerClient.fetchScene4D(controllerBaseUrl, controllerBearerToken)
              }
              sonicBusy = false
            }
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.CyanSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
        ) {
          Text(
            if (sonicBusy) "PINGING..." else "SONAR PING",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.Cyan,
          )
        }
        Surface(
          modifier = Modifier.clickable { autoSonarSweep = !autoSonarSweep },
          shape = SHARP_SHAPE,
          color = if (autoSonarSweep) SolomonPrimeTokens.StatusErrorSoft else SolomonPrimeTokens.StatusMintSoft,
          border = BorderStroke(1.dp, if (autoSonarSweep) SolomonPrimeTokens.StatusError else SolomonPrimeTokens.StatusMint),
        ) {
          Text(
            if (autoSonarSweep) "STOP SWEEP" else "AUTO SWEEP",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = if (autoSonarSweep) SolomonPrimeTokens.StatusError else SolomonPrimeTokens.StatusMint,
          )
        }
        Surface(
          modifier = Modifier.clickable {
            sonarBand = if (sonarBand == SonarBand.NEAR_ULTRASONIC) SonarBand.HIGH_AUDIBLE else SonarBand.NEAR_ULTRASONIC
            sonarBaselineBins = null
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.Obsidian,
          border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
        ) {
          Text(
            "BAND: ${sonarBand.shortTag}",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.Cyan,
          )
        }
        Surface(
          modifier = Modifier.clickable {
            scope.launch {
              val fetched = Spatial4DControllerClient.fetchScene4D(controllerBaseUrl, controllerBearerToken)
              brainScene4D = fetched
              wireframeStore.addWalls(emptyList(), fetched.statusMessage, connectedPeers.size)
            }
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.StatusMintSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
        ) {
          Text(
            "PULL 4D BRAIN",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.StatusMint,
          )
        }
        Surface(
          modifier = Modifier.clickable {
            val az = telemetry.azimuthDeg?.toDouble() ?: 0.0
            val inferred = WireframeStructureEngine.inferWifiAttenuationWalls(
              wifiObservations = telemetry.emSpectrum.wifiObservations,
              originX = 0.0,
              originY = 0.0,
              azimuthDeg = az,
              sourceNode = localActorName,
            )
            val msg = if (inferred.isNotEmpty()) {
              "Mapped ${inferred.size} Wi-Fi λ wall partition(s) from 5GHz/2.4GHz loss."
            } else {
              "Need paired 2.4GHz + 5GHz Wi-Fi scans first — tap SCAN WIFI CHANNELS."
            }
            wireframeStore.addWalls(inferred, msg, connectedPeers.size)
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.Obsidian,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusWarn),
        ) {
          Text(
            "WI-FI λ WALLS",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.StatusWarn,
          )
        }
        Surface(
          modifier = Modifier.clickable {
            val idx = roomCounter++
            val box = WireframeStructureEngine.buildRoomBoxWalls(
              centerX = (idx - 1) * 5.5,
              centerY = 0.0,
              widthMeters = 5.0,
              depthMeters = 4.2,
              heightMeters = 2.6,
              roomLabel = "Zone $idx",
              zone = if (idx == 1) "House Core" else "Barn / Wing $idx",
              sourceNode = localActorName,
            )
            wireframeStore.addWalls(box, "Added 5.0m x 4.2m wireframe structure (Zone $idx).", connectedPeers.size)
          },
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.CyanSoft,
          border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
        ) {
          Text(
            "+ ROOM/BARN",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.Cyan,
          )
        }
        if (deviceKnowledgeBrain != null && (wfState?.walls?.isNotEmpty() == true)) {
          Surface(
            modifier = Modifier.clickable {
              scope.launch {
                wireframeStore.syncWallsToBrain(deviceKnowledgeBrain, controllerBaseUrl, controllerBearerToken)
              }
            },
            shape = SHARP_SHAPE,
            color = SolomonPrimeTokens.StatusMintSoft,
            border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
          ) {
            Text(
              "SYNC WALLS -> BRAIN",
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
              style = mobileCaption2,
              color = SolomonPrimeTokens.StatusMint,
            )
          }
          Surface(
            modifier = Modifier.clickable { wireframeStore.clearWalls() },
            shape = SHARP_SHAPE,
            color = SolomonPrimeTokens.Obsidian,
            border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
          ) {
            Text(
              "CLEAR WALLS",
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
              style = mobileCaption2,
              color = SolomonPrimeTokens.TextSecondary,
            )
          }
        }
      }
      if (!wfState?.lastStatusMessage.isNullOrBlank()) {
        Text(
          wfState.lastStatusMessage,
          style = mobileCaption2,
          color = SolomonPrimeTokens.Cyan,
        )
      }
    }
    Spacer(modifier = Modifier.height(6.dp))
    Text(
      "Outer dashed ring shows unlocated Wi-Fi/BLE signals by device type; calibrated 3D coordinates require anchors + RTT, GPS, sonic echo, or peer bearings.",
      style = mobileCaption2,
      color = SolomonPrimeTokens.StatusWarn,
    )
    if (manualReferences != null) {
      ManualReferenceControls(manualReferences)
    }
    if (deviceKnowledgeBrain != null) {
      Spacer(modifier = Modifier.height(6.dp))
      DeviceKnowledgeBrainSummaryCard(
        store = deviceKnowledgeBrain,
        defaultActor = localActorName,
        controllerBaseUrl = controllerBaseUrl,
        bearerToken = controllerBearerToken,
        onRequestTagNew = onRequestTagNew,
        localLatitude = telemetry.gpsLatitude,
        localLongitude = telemetry.gpsLongitude,
        localAltitudeM = telemetry.gpsAltitudeMeters,
        localAccuracyM = telemetry.gpsAccuracyMeters,
      )
    }
    WifiRttControls()
    val altitudeStatus = when {
      !telemetry.capabilities.hasBarometer -> "BAROMETER UNAVAILABLE"
      !telemetry.sensorReadingsEnabled -> "BAROMETER DISABLED"
      telemetry.pressureHpa == null -> "WAITING FOR PRESSURE"
      telemetry.relativeAltitudeMeters == null -> "RELATIVE ALTITUDE NOT CALIBRATED"
      else -> String.format(Locale.US, "RELATIVE ALTITUDE ~%.1f m", telemetry.relativeAltitudeMeters)
    }
    Text(altitudeStatus, style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
    Text(
      "Pressure altitude is approximate; drift and uncertainty are not measured.",
      style = mobileCaption2,
      color = SolomonPrimeTokens.StatusWarn,
    )
    if (calibrationMessage.isNotEmpty()) {
      Text(calibrationMessage, style = mobileCaption2, color = SolomonPrimeTokens.StatusWarn)
    }
    if (telemetry.capabilities.hasBarometer) {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          if (telemetry.sensorReadingsEnabled) "STOP SENSORS" else "ENABLE SENSORS",
          modifier = Modifier.clickable {
            calibrationMessage = ""
            onToggleSensors()
          }.padding(vertical = 6.dp),
          style = mobileCaption2,
          color = SolomonPrimeTokens.Cyan,
        )
        if (telemetry.sensorReadingsEnabled && telemetry.pressureHpa != null) {
          Text(
            "SET ALTITUDE BASELINE",
            modifier = Modifier.clickable {
              calibrationMessage = if (onCalibrateAltitude()) "" else "No fresh pressure reading; wait for a sensor update."
            }.padding(vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.Cyan,
          )
        }
      }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        "SCAN WI-FI",
        modifier = Modifier.clickable(onClick = onScanWifi).padding(vertical = 10.dp),
        style = mobileCaption1,
        color = SolomonPrimeTokens.Cyan,
      )
      Text(
        if (bleActive) "STOP BLE SCAN" else "START BLE SCAN",
        modifier = Modifier.clickable(onClick = onToggleBle).padding(vertical = 10.dp),
        style = mobileCaption1,
        color = SolomonPrimeTokens.Cyan,
      )
    }
  }
}

@Composable
private fun HudDeckCard(
  modifier: Modifier = Modifier,
  content: @Composable () -> Unit,
) {
  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .background(SolomonPrimeTokens.SlateGlass, SHARP_SHAPE)
        .border(SolomonPrimeTokens.BorderHairline, SolomonPrimeTokens.SteelHairline, SHARP_SHAPE)
        .hudCornerTicks()
        .padding(12.dp),
  ) {
    content()
  }
}

@Composable
private fun EmSpectrumSweepPanel(
  em: EmSpectrumSnapshot,
  onScanWifi: () -> Unit,
  onToggleBle: () -> Unit,
  bleActive: Boolean,
  onToggleSensors: () -> Unit,
  sensorsActive: Boolean,
) {
  HudDeckCard {
    Text(
      if (sensorsActive) "STOP DEVICE SENSORS" else "ENABLE DEVICE SENSORS",
      modifier = Modifier.clickable(onClick = onToggleSensors).padding(vertical = 8.dp),
      style = mobileCaption1,
      color = SolomonPrimeTokens.Cyan,
    )
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "EMF SPECTRUM // ${String.format(Locale.US, "%.1f uT", em.emfMagnitudeUt)}",
        style = SolomonPrimeTokens.SectionHeadingStyle,
        color = SolomonPrimeTokens.Cyan,
      )
      Text(
        text = "DELTA ${String.format(Locale.US, "%.1f uT", em.emfAnomalyDeltaUt)}",
        style = SolomonPrimeTokens.TabularReadoutStyle,
        color = if (em.emfAnomalyDeltaUt > 25f) SolomonPrimeTokens.StatusWarn else SolomonPrimeTokens.StatusMint,
      )
    }

    Spacer(modifier = Modifier.height(8.dp))

    // Real-time FFT Canvas bars (#00E5FF peaks over #060B12 obsidian with #5B738C gridlines)
    Canvas(
      modifier =
        Modifier
          .fillMaxWidth()
          .height(92.dp)
          .background(SolomonPrimeTokens.Obsidian, SHARP_SHAPE)
          .border(1.dp, SolomonPrimeTokens.SteelHairline, SHARP_SHAPE),
    ) {
      // Hairline grid
      for (i in 1..3) {
        val y = size.height * (i / 4f)
        drawLine(SolomonPrimeTokens.SteelHairline, Offset(0f, y), Offset(size.width, y), 1f)
      }
      val bins = em.emfFftBins
      if (bins.isNotEmpty()) {
        val barW = size.width / bins.size.toFloat()
        bins.forEachIndexed { idx, mag ->
          val h = (mag.coerceIn(0.04f, 1f) * (size.height - 8f))
          drawRect(
            color = if (mag > 0.78f) SolomonPrimeTokens.StatusWarn else SolomonPrimeTokens.Cyan,
            topLeft = Offset(idx * barW + 1f, size.height - h),
            size = Size((barW - 2f).coerceAtLeast(1f), h),
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(8.dp))

    // External USB/ESP32/Pico/RTL-SDR bridge status (honest standby — never fakes live RF)
    Text(
      text = "EXT RF PROBE: ${em.externalProbe.statusMessage}",
      style = mobileCaption2,
      color = if (em.externalProbe.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextSecondary,
    )

    val throttleLabel = when (em.wifiThrottleState) {
      WifiThrottleState.NOMINAL -> "WIFI SCAN: NOMINAL"
      WifiThrottleState.THROTTLED_PASSIVE_ONLY -> "WIFI THROTTLED (PASSIVE ONLY, ${em.wifiNextScanEligibleInSec}s)"
      WifiThrottleState.PERMISSION_REQUIRED -> "WIFI SCAN: GRANT LOCATION PERMISSION"
    }
    Text(
      text = "$throttleLabel | APS=${em.wifiObservations.size} | BLE=${em.bleObservations.size}",
      style = mobileCaption2,
      color = if (em.wifiThrottleState == WifiThrottleState.NOMINAL) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
    )

    Spacer(modifier = Modifier.height(8.dp))

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Surface(
        modifier = Modifier.weight(1f).clickable(onClick = onScanWifi),
        shape = SHARP_SHAPE,
        color = SolomonPrimeTokens.CyanSoft,
        border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
      ) {
        Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
          Text("SCAN WIFI CHANNELS", style = mobileCaption1, color = SolomonPrimeTokens.Cyan)
        }
      }
      Surface(
        modifier = Modifier.weight(1f).clickable(onClick = onToggleBle),
        shape = SHARP_SHAPE,
        color = if (bleActive) SolomonPrimeTokens.StatusMintSoft else SolomonPrimeTokens.Obsidian,
        border = BorderStroke(1.dp, if (bleActive) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelBlue),
      ) {
        Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
          Text(
            if (bleActive) "BLE SCAN: ACTIVE" else "BLE SCAN: OFF",
            style = mobileCaption1,
            color = if (bleActive) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextSecondary,
          )
        }
      }
    }
  }
}

@Composable
private fun RfSignalsListPanel(
  em: EmSpectrumSnapshot,
  onConnectBleDevice: (address: String, label: String) -> Unit,
  onTagDeviceToBrain: ((DeviceTagDraft) -> Unit)? = null,
) {
  val context = LocalContext.current
  val connectableCount = em.bleObservations.count { it.isConnectable && it.connectabilityKnown }
  val unknownCount = em.bleObservations.count { !it.connectabilityKnown }
  HudDeckCard(modifier = Modifier.fillMaxSize()) {
    Text(
      text = "BLE: $connectableCount CONNECTABLE / $unknownCount UNKNOWN / ${em.bleObservations.size} TOTAL · WI-FI SURVEY",
      style = SolomonPrimeTokens.SectionHeadingStyle,
      color = SolomonPrimeTokens.Cyan,
    )
    Spacer(modifier = Modifier.height(6.dp))
    LazyColumn(verticalArrangement = Arrangement.spacedBy(5.dp)) {
      items(em.bleObservations) { ble ->
        val borderColor = if (ble.isConnectable) SolomonPrimeTokens.CyanHairline else SolomonPrimeTokens.SteelHairline
        val metaBits = buildList {
          add(if (!ble.connectabilityKnown) "CONNECTABILITY UNKNOWN" else if (ble.isConnectable) "CONNECTABLE" else "BEACON")
          add(ble.category)
          ble.manufacturerName?.let { add(it) }
          if (ble.serviceLabels.isNotEmpty()) add(ble.serviceLabels.joinToString(","))
        }.joinToString(" · ")
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .background(SolomonPrimeTokens.Obsidian, SHARP_SHAPE)
              .border(1.dp, borderColor, SHARP_SHAPE)
              .padding(horizontal = 8.dp, vertical = 6.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = ble.label,
              style = mobileCaption1,
              color = if (ble.isConnectable) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextPrimary,
              modifier = Modifier.weight(1f),
            )
            Text(
              text = "${ble.rssiDbm} dBm" + (ble.txPowerDbm?.let { " / TX ${it}" } ?: ""),
              style = SolomonPrimeTokens.TabularReadoutStyle,
              color = if (ble.rssiDbm >= -65) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan,
            )
          }
          Text(
            text = metaBits,
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
          Text(
            text = BleMetadataAndContactMapper.contactDisplayLabel(ble.matchedContactName, ble.matchedContactReason),
            style = mobileCaption2,
            color = if (ble.matchedContactReason == "LOCAL_ALIAS") SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelBlue,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (ble.runtimeAddress.isNotBlank()) {
              Surface(
                modifier = Modifier.clickable { onConnectBleDevice(ble.runtimeAddress, ble.label) },
                shape = SHARP_SHAPE,
                color = SolomonPrimeTokens.CyanSoft,
                border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
              ) {
                Text(
                  text = if (ble.isConnectable) "CONNECT / INSPECT" else "CONNECT BLE",
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  style = mobileCaption2,
                  color = SolomonPrimeTokens.Cyan,
                )
              }
            }
            if (onTagDeviceToBrain != null) {
              Surface(
                modifier = Modifier.clickable {
                  onTagDeviceToBrain(
                    DeviceTagDraft(
                      displayName = ble.label,
                      deviceType = Spatial3DMath.classifyDeviceType(ble.label, ble.category).name,
                      category = ble.category,
                      transport = "ble",
                      rawFingerprint = ble.runtimeAddress.ifBlank { "ble:${ble.label}" },
                      vendorOui = ble.manufacturerName.orEmpty(),
                      contactAlias = ble.matchedContactName.orEmpty(),
                      serviceUuids = ble.serviceLabels,
                      rssiDbm = ble.rssiDbm,
                      band = "2.4GHz",
                      positionProvenance = "unlocated_signal",
                    ),
                  )
                },
                shape = SHARP_SHAPE,
                color = SolomonPrimeTokens.StatusMintSoft,
                border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
              ) {
                Text(
                  text = "TAG -> BRAIN",
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  style = mobileCaption2,
                  color = SolomonPrimeTokens.StatusMint,
                )
              }
            }
          }
        }
      }
      if (em.wifiObservations.isNotEmpty()) {
        item {
          Text(
            text = "OPEN WI-FI SETTINGS TO SELECT A NETWORK",
            modifier = Modifier.clickable {
              try {
                context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
              } catch (_: ActivityNotFoundException) {
              }
            }.padding(vertical = 8.dp),
            style = mobileCaption1,
            color = SolomonPrimeTokens.Cyan,
          )
        }
      }
      items(em.wifiObservations) { ap ->
        val rssiColor = when {
          ap.rssiDbm >= -55 -> SolomonPrimeTokens.StatusMint
          ap.rssiDbm >= -75 -> SolomonPrimeTokens.Cyan
          else -> SolomonPrimeTokens.StatusWarn
        }
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .background(SolomonPrimeTokens.Obsidian, SHARP_SHAPE)
              .border(1.dp, SolomonPrimeTokens.SteelHairline, SHARP_SHAPE)
              .padding(horizontal = 8.dp, vertical = 6.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "${ap.ssidLabel} [CH${ap.channel} ${ap.band} ${ap.encryption}]",
              style = mobileCaption1,
              color = SolomonPrimeTokens.TextPrimary,
              modifier = Modifier.weight(1f),
            )
            Text(
              text = "${ap.rssiDbm} dBm",
              style = SolomonPrimeTokens.TabularReadoutStyle,
              color = rssiColor,
            )
          }
          if (onTagDeviceToBrain != null) {
            Text(
              text = "TAG -> BRAIN",
              modifier = Modifier.clickable {
                onTagDeviceToBrain(
                  DeviceTagDraft(
                    displayName = ap.ssidLabel,
                    deviceType = Spatial3DMath.classifyDeviceType(ap.ssidLabel, "wifi").name,
                    category = "network",
                    transport = "wifi",
                    rawFingerprint = "wifi:${ap.ssidLabel}:${ap.channel}:${ap.band}",
                    rssiDbm = ap.rssiDbm,
                    frequencyMhz = ap.frequencyMhz,
                    channel = ap.channel,
                    band = ap.band,
                    positionProvenance = "unlocated_signal",
                  ),
                )
              }.padding(vertical = 4.dp),
              style = mobileCaption1,
              color = SolomonPrimeTokens.StatusMint,
            )
          }
        }
      }
      if (em.wifiObservations.isEmpty() && em.bleObservations.isEmpty()) {
        item {
          Text(
            text = "PASSIVE STANDBY — TAP SCAN WIFI CHANNELS OR ENABLE BLE",
            style = mobileCaption1,
            color = SolomonPrimeTokens.TextSecondary,
          )
        }
      }
    }
  }
}

@Composable
private fun SensorsFusionPanel(
  telemetry: TricorderLiveTelemetry,
  ringState: BleRingGattState,
  onDisconnectRing: () -> Unit,
  onSaveContactAlias: (address: String, contactName: String) -> Unit,
  onToggleAmbientDb: () -> Unit,
  onToggleSensors: () -> Unit,
  onTestChime: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var contactAliasDraft by remember(ringState.deviceAddress) { mutableStateOf("") }
  var aliasSavedMsg by remember(ringState.deviceAddress) { mutableStateOf<String?>(null) }

  LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    item {
      HudDeckCard {
        Text(
          if (telemetry.sensorReadingsEnabled) "STOP DEVICE SENSORS" else "ENABLE DEVICE SENSORS",
          modifier = Modifier.clickable(onClick = onToggleSensors).padding(vertical = 8.dp),
          style = mobileCaption1,
          color = SolomonPrimeTokens.Cyan,
        )
      }
    }
    item {
      HudDeckCard {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text("UNIVERSAL BLE // GATT & CONTACT MAPPER", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
          if (ringState.connected) {
            Text(
              text = "DISCONNECT",
              style = mobileCaption2,
              color = SolomonPrimeTokens.StatusWarn,
              modifier = Modifier.clickable(onClick = onDisconnectRing),
            )
          }
        }
        Spacer(modifier = Modifier.height(6.dp))
        SensorRow("BLE DEVICE", ringState.deviceLabel)
        SensorRow("GATT STATUS", ringState.statusText, valueColor = if (ringState.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextSecondary)
        ringState.manufacturerName?.let { SensorRow("SIG MANUFACTURER", it) }
        ringState.modelNumber?.let { SensorRow("SIG MODEL", it) }
        ringState.firmwareRevision?.let { SensorRow("SIG FIRMWARE", it) }
        SensorRow("HEART RATE", ringState.heartRateBpm?.let { "$it BPM (SIG 0x2A37)" } ?: "STANDBY")
        SensorRow("BATTERY", ringState.batteryPct?.let { "$it% (SIG 0x2A19)" } ?: "STANDBY")
        if (ringState.deviceAddress.isNotBlank()) {
          Spacer(modifier = Modifier.height(6.dp))
          OutlinedTextField(
            value = contactAliasDraft,
            onValueChange = { contactAliasDraft = it },
            label = { Text("Map device to local Contact / Owner", style = mobileCaption2) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
          Spacer(modifier = Modifier.height(6.dp))
          Surface(
            modifier =
              Modifier.fillMaxWidth().clickable {
                onSaveContactAlias(ringState.deviceAddress, contactAliasDraft)
                aliasSavedMsg =
                  if (contactAliasDraft.isBlank()) "CLEARED LOCAL CONTACT MAPPING" else "MAPPED TO CONTACT: ${contactAliasDraft.trim()}"
              },
            shape = SHARP_SHAPE,
            color = SolomonPrimeTokens.CyanSoft,
            border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
          ) {
            Box(modifier = Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
              Text("SAVE LOCAL CONTACT MAPPING", style = mobileCaption2, color = SolomonPrimeTokens.Cyan)
            }
          }
          aliasSavedMsg?.let {
            Spacer(modifier = Modifier.height(4.dp))
            Text(it, style = mobileCaption2, color = SolomonPrimeTokens.StatusMint)
          }
        }
        ringState.discoveredCharacteristics.take(10).forEach { ch ->
          SensorRow(
            label = "${ch.serviceUuid}/${ch.characteristicUuid}",
            value = ch.standardName ?: ch.propertiesLabel,
            valueColor = if (ch.standardName != null) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
          )
        }
      }
    }
    item {
      HudDeckCard {
        Text("NATIVE SENSOR FUSION", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
        Spacer(modifier = Modifier.height(6.dp))
        SensorRow("VIBRATION SPIKE", String.format(Locale.US, "%.3f g", telemetry.vibrationSpikeG))
        SensorRow(
          "BAROMETER / ALT",
          telemetry.pressureHpa?.let {
            String.format(Locale.US, "%.2f hPa (%.0f m estimated)", it, telemetry.altitudeMeters ?: 0f)
          } ?: if (!telemetry.capabilities.hasBarometer) "NOT PRESENT" else if (!telemetry.sensorReadingsEnabled) "DISABLED" else "WAITING",
        )
        SensorRow("AMBIENT LIGHT", telemetry.ambientLux?.let { String.format(Locale.US, "%.1f lux", it) } ?: "N/A")
        SensorRow("PROXIMITY", telemetry.proximityCm?.let { String.format(Locale.US, "%.1f cm", it) } ?: "N/A")
        SensorRow(
          "HEART RATE (HRM)",
          if (!telemetry.capabilities.hasHeartRate) "NOT PRESENT" else telemetry.heartRateBpm?.let { "${it.toInt()} BPM" } ?: "STANDBY",
        )
        SensorRow(
          "BATTERY / TEMP",
          "${telemetry.batteryPct}% | ${telemetry.batteryVoltageMv}mV | ${String.format(Locale.US, "%.1fC", telemetry.batteryTempC)}" +
            if (telemetry.batteryOverTempAlert) " [OVER-TEMP >=40C]" else " [NOMINAL]",
          valueColor = if (telemetry.batteryOverTempAlert) SolomonPrimeTokens.StatusError else SolomonPrimeTokens.StatusMint,
        )
        SensorRow(
          "AMBIENT AUDIO dB",
          if (telemetry.ambientAudioEnabled && telemetry.ambientDbSpl != null) {
            String.format(Locale.US, "%.1f dB SPL", telemetry.ambientDbSpl)
          } else {
            "OPT-IN OFF"
          },
        )
        SensorRow("LAST NFC CHECK-IN", telemetry.lastNfcTagUid ?: if (telemetry.capabilities.hasNfc) "READY" else "NONE")
      }
    }
    item {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
          modifier = Modifier.weight(1f).clickable(onClick = onToggleAmbientDb),
          shape = SHARP_SHAPE,
          color = if (telemetry.ambientAudioEnabled) SolomonPrimeTokens.CyanSoft else SolomonPrimeTokens.SlateGlass,
          border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
        ) {
          Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(
              if (telemetry.ambientAudioEnabled) "STOP AMBIENT dB" else "ENABLE AMBIENT dB",
              style = mobileCaption1,
              color = SolomonPrimeTokens.Cyan,
            )
          }
        }
        Surface(
          modifier = Modifier.weight(1f).clickable(onClick = onTestChime),
          shape = SHARP_SHAPE,
          color = SolomonPrimeTokens.SlateGlass,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
        ) {
          Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text("VOICE / TTS CHIME", style = mobileCaption1, color = SolomonPrimeTokens.StatusMint)
          }
        }
      }
    }
  }
}

@Composable
private fun EdgeHardwareAndRootPanel(
  telemetry: TricorderLiveTelemetry,
  approvalId: String,
  onApprovalIdChange: (String) -> Unit,
  reviewNote: String,
  onReviewNoteChange: (String) -> Unit,
  statusText: String,
  onRunRootAction: (AllowlistedRootAction) -> Unit,
  modifier: Modifier = Modifier,
  otaCheckResult: MobileOtaCheckResult? = null,
  otaBusy: Boolean = false,
  otaStatusLine: String = "",
  onCheckOta: () -> Unit = {},
  onInstallOta: () -> Unit = {},
) {
  LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    item {
      HudDeckCard {
        Text("SOLOMONPRIME WIRELESS OTA UPDATER", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
        Spacer(modifier = Modifier.height(6.dp))
        SensorRow("INSTALLED BUILD", "v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE}) · ${ControllerOtaUpdater.activeFlavorName()}")
        otaCheckResult?.remoteEntry?.let { remote ->
          SensorRow(
            "CONTROLLER OTA",
            "v${remote.versionName} (#${remote.versionCode}) · ${remote.sha256.take(8)}",
            valueColor = if (otaCheckResult.updateAvailable) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextSecondary,
          )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = otaStatusLine,
          style = mobileCaption2,
          color = if (otaCheckResult?.updateAvailable == true) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextSecondary,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Surface(
            modifier = Modifier.weight(1f).clickable(enabled = !otaBusy, onClick = onCheckOta),
            shape = SHARP_SHAPE,
            color = SolomonPrimeTokens.CyanSoft,
            border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
          ) {
            Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
              Text(if (otaBusy) "WORKING..." else "CHECK OTA", style = mobileCaption2, color = SolomonPrimeTokens.Cyan)
            }
          }
          if (otaCheckResult?.remoteEntry != null) {
            Surface(
              modifier = Modifier.weight(1f).clickable(enabled = !otaBusy, onClick = onInstallOta),
              shape = SHARP_SHAPE,
              color = SolomonPrimeTokens.StatusMintSoft,
              border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(
                  if (otaCheckResult.updateAvailable) "INSTALL UPDATE" else "REINSTALL OTA",
                  style = mobileCaption2,
                  color = SolomonPrimeTokens.StatusMint,
                )
              }
            }
          }
        }
      }
    }
    item {
      HudDeckCard {
        Text("CAPABILITY FLAGS & ALLOWLISTED ROOT", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
        Spacer(modifier = Modifier.height(6.dp))
        SensorRow("DETECTED FEATURES", telemetry.capabilities.availableFeatureTags().joinToString(" · ").ifBlank { "BASE" })
        SensorRow("IR BLASTER", if (telemetry.capabilities.hasIrBlaster) "VERIFIED (APPROVAL-GATED)" else "NOT PRESENT")
        SensorRow("ROOT PROFILE", if (BuildConfig.ROOTED_EDGE_PROFILE) "ROOTED_EDGE (LIBSU)" else "STANDARD_REMOTE (UNROOTED)")
        SensorRow("BACKEND DEFAULT", "EDGE_ROOT_FEATURES_ENABLED=${BuildConfig.EDGE_ROOT_FEATURES_ENABLED_DEFAULT}")
      }
    }
    item {
      HudDeckCard {
        Text("APPROVAL-GATED LIBSU ALLOWLIST", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.StatusWarn)
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedTextField(
          value = approvalId,
          onValueChange = onApprovalIdChange,
          label = { Text("Admin Approval ID", style = mobileCaption2) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedTextField(
          value = reviewNote,
          onValueChange = onReviewNoteChange,
          label = { Text("Required Operator Review Note", style = mobileCaption2) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          listOf(
            AllowlistedRootAction.BATTERY_ACC_STATUS to "ACC / STORE_MODE",
            AllowlistedRootAction.WIFI_THROTTLE_STATUS to "WIFI THROTTLE",
          ).forEach { (action, label) ->
            Surface(
              modifier = Modifier.weight(1f).clickable { onRunRootAction(action) },
              shape = SHARP_SHAPE,
              color = SolomonPrimeTokens.Obsidian,
              border = BorderStroke(1.dp, SolomonPrimeTokens.StatusWarn),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(label, style = mobileCaption2, color = SolomonPrimeTokens.StatusWarn)
              }
            }
          }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = statusText,
          style = mobileCaption1,
          color = if (statusText.startsWith("OK")) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
        )
      }
    }
  }
}

@Composable
private fun SensorRow(
  label: String,
  value: String,
  valueColor: Color = SolomonPrimeTokens.TextPrimary,
) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(text = label, style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
    Text(text = value, style = SolomonPrimeTokens.TabularReadoutStyle, color = valueColor)
  }
}
