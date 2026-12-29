package com.solomonprime.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.solomonprime.android.MainViewModel
import com.solomonprime.android.tricorder.BleRingGattClient
import com.solomonprime.android.tricorder.BluetoothPeerMesh
import com.solomonprime.android.tricorder.DeviceHardwareCapabilities
import com.solomonprime.android.tricorder.TricorderSensorController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

private enum class HomeTab(
  val label: String,
  val icon: ImageVector,
) {
  Connect(label = "Connect", icon = Icons.Default.CheckCircle),
  Comms(label = "Comms", icon = Icons.Default.ChatBubble),
  Tricorder(label = "Scan", icon = Icons.Default.Sensors),
  Map(label = "Map", icon = Icons.Default.Map),
  Settings(label = "Settings", icon = Icons.Default.Settings),
}

private enum class CommsMode(val label: String) {
  TEXT("TEXT CHAT"),
  VOICE("VOICE"),
}

private enum class StatusVisual {
  Connected,
  Connecting,
  Warning,
  Error,
  Offline,
}

@Composable
fun PostOnboardingTabs(viewModel: MainViewModel, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val defaultAmoled = remember(context) { DeviceHardwareCapabilities.probe(context).isLikelyAmoled }
  var activeTab by rememberSaveable { mutableStateOf(HomeTab.Tricorder) }
  var commsMode by rememberSaveable { mutableStateOf(CommsMode.TEXT) }
  var showRemoteCanvas by rememberSaveable { mutableStateOf(false) }
  var amoledSafeMode by rememberSaveable { mutableStateOf(defaultAmoled) }
  val sensorController = remember(context) { TricorderSensorController(context.applicationContext) }
  val ringGatt = remember(context) { BleRingGattClient(context.applicationContext) }
  val peerMesh = remember(context) { BluetoothPeerMesh(context.applicationContext) }
  val meshState by peerMesh.state.collectAsState()
  val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
  val surveyActive =
    (activeTab == HomeTab.Tricorder || activeTab == HomeTab.Map) &&
      lifecycleState.isAtLeast(Lifecycle.State.STARTED)
  DisposableEffect(sensorController, ringGatt, surveyActive) {
    if (surveyActive) sensorController.start()
    onDispose {
      if (surveyActive) {
        sensorController.stop()
        ringGatt.disconnect()
      }
    }
  }
  DisposableEffect(peerMesh) {
    onDispose { peerMesh.stopAll() }
  }
  // Broadcast live sensor/camera/acoustic packet to connected BT peer phones every 2s
  LaunchedEffect(meshState.connectedPeers.size, surveyActive) {
    if (meshState.connectedPeers.isEmpty() || !surveyActive) return@LaunchedEffect
    while (true) {
      peerMesh.broadcastPacket(sensorController.buildLocalMeshPacket())
      delay(2_000L)
    }
  }

  val statusText by viewModel.statusText.collectAsState()
  val isConnected by viewModel.isConnected.collectAsState()
  val remoteAddress by viewModel.remoteAddress.collectAsState()
  val gatewayToken by viewModel.gatewayToken.collectAsState()
  val displayName by viewModel.displayName.collectAsState()

  val statusVisual =
    remember(statusText, isConnected) {
      val lower = statusText.lowercase()
      when {
        isConnected -> StatusVisual.Connected
        lower.contains("connecting") || lower.contains("reconnecting") -> StatusVisual.Connecting
        lower.contains("pairing") || lower.contains("approval") || lower.contains("auth") -> StatusVisual.Warning
        lower.contains("error") || lower.contains("failed") -> StatusVisual.Error
        else -> StatusVisual.Offline
      }
    }

  val density = LocalDensity.current
  val imeVisible = WindowInsets.ime.getBottom(density) > 0
  val hideBottomTabBar = activeTab == HomeTab.Comms && commsMode == CommsMode.TEXT && imeVisible

  Scaffold(
    modifier = modifier,
    containerColor = Color.Transparent,
    contentWindowInsets = WindowInsets(0, 0, 0, 0),
    topBar = {
      TopStatusBar(
        statusText = statusText,
        statusVisual = statusVisual,
      )
    },
    bottomBar = {
      if (!hideBottomTabBar) {
        BottomTabBar(
          activeTab = activeTab,
          onSelect = {
            showRemoteCanvas = false
            activeTab = it
          },
        )
      }
    },
  ) { innerPadding ->
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .padding(innerPadding)
          .consumeWindowInsets(innerPadding)
          .background(mobileBackgroundGradient),
    ) {
      if (showRemoteCanvas) {
        Column(modifier = Modifier.fillMaxSize()) {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            color = SolomonPrimeTokens.SlateGlass,
            border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                "REMOTE A2UI CANVAS (CONTROLLER SCREEN)",
                style = SolomonPrimeTokens.SectionHeadingStyle,
                color = SolomonPrimeTokens.Cyan,
              )
              Text(
                "CLOSE",
                modifier = Modifier.clickable { showRemoteCanvas = false }.padding(horizontal = 8.dp, vertical = 4.dp),
                style = mobileCaption1.copy(fontWeight = FontWeight.Bold),
                color = SolomonPrimeTokens.Cyan,
              )
            }
          }
          Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            ScreenTabScreen(viewModel = viewModel)
          }
        }
      } else {
        when (activeTab) {
          HomeTab.Connect -> ConnectTabScreen(viewModel = viewModel)
          HomeTab.Comms ->
            UnifiedCommsScreen(
              viewModel = viewModel,
              mode = commsMode,
              onModeChange = { commsMode = it },
            )
          HomeTab.Tricorder ->
            TricorderDeckScreen(
              amoledSafeMode = amoledSafeMode,
              onAmoledSafeModeChange = { amoledSafeMode = it },
              controller = sensorController,
              ringGatt = ringGatt,
              peerMesh = peerMesh,
              manualReferences = viewModel.manualReferences,
              deviceKnowledgeBrain = viewModel.deviceKnowledgeBrain,
              localActorName = displayName,
              controllerBaseUrl = remoteAddress,
              controllerBearerToken = gatewayToken,
            )
          HomeTab.Map ->
            TricorderDeckScreen(
              amoledSafeMode = amoledSafeMode,
              onAmoledSafeModeChange = { amoledSafeMode = it },
              controller = sensorController,
              ringGatt = ringGatt,
              initialMap = true,
              manualReferences = viewModel.manualReferences,
              peerMesh = peerMesh,
              deviceKnowledgeBrain = viewModel.deviceKnowledgeBrain,
              localActorName = displayName,
              controllerBaseUrl = remoteAddress,
              controllerBearerToken = gatewayToken,
            )
          HomeTab.Settings ->
            Column(modifier = Modifier.fillMaxSize()) {
              Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp),
                color = SolomonPrimeTokens.SlateGlass,
                border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
              ) {
                Row(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                      "REMOTE A2UI CANVAS",
                      style = SolomonPrimeTokens.SectionHeadingStyle,
                      color = SolomonPrimeTokens.Cyan,
                    )
                    Text(
                      "Displays interactive web dashboards pushed by the SolomonPrime controller (formerly the Screen tab).",
                      style = mobileCaption2,
                      color = SolomonPrimeTokens.TextSecondary,
                    )
                  }
                  Surface(
                    onClick = { showRemoteCanvas = true },
                    shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp),
                    color = SolomonPrimeTokens.CyanSoft,
                    border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
                  ) {
                    Text(
                      "OPEN",
                      modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                      style = mobileCaption1.copy(fontWeight = FontWeight.Bold),
                      color = SolomonPrimeTokens.Cyan,
                    )
                  }
                }
              }
              Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                SettingsSheet(viewModel = viewModel)
              }
            }
        }
      }
    }
  }
}

@Composable
private fun UnifiedCommsScreen(
  viewModel: MainViewModel,
  mode: CommsMode,
  onModeChange: (CommsMode) -> Unit,
) {
  val micEnabled by viewModel.micEnabled.collectAsState()
  val sharpShape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)
  Column(modifier = Modifier.fillMaxSize()) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      CommsMode.entries.forEach { item ->
        val selected = mode == item
        val label = if (item == CommsMode.VOICE && micEnabled) "VOICE · LIVE" else item.label
        Surface(
          onClick = { onModeChange(item) },
          modifier = Modifier.weight(1f),
          shape = sharpShape,
          color = if (selected) SolomonPrimeTokens.CyanSoft else SolomonPrimeTokens.SlateGlass,
          border = BorderStroke(1.dp, if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.SteelHairline),
        ) {
          Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(
              text = label,
              style = SolomonPrimeTokens.SectionHeadingStyle,
              color = if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
            )
          }
        }
      }
    }
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
      when (mode) {
        CommsMode.TEXT -> ChatSheet(viewModel = viewModel)
        CommsMode.VOICE -> VoiceTabScreen(viewModel = viewModel)
      }
    }
  }
}

@Composable
private fun ScreenTabScreen(viewModel: MainViewModel) {
  val isConnected by viewModel.isConnected.collectAsState()
  val isNodeConnected by viewModel.isNodeConnected.collectAsState()
  val canvasUrl by viewModel.canvasCurrentUrl.collectAsState()
  val canvasA2uiHydrated by viewModel.canvasA2uiHydrated.collectAsState()
  val canvasRehydratePending by viewModel.canvasRehydratePending.collectAsState()
  val canvasRehydrateErrorText by viewModel.canvasRehydrateErrorText.collectAsState()
  val isA2uiUrl = canvasUrl?.contains("/__solomonprime__/a2ui/") == true
  val showRestoreCta = isConnected && isNodeConnected && (canvasUrl.isNullOrBlank() || (isA2uiUrl && !canvasA2uiHydrated))
  val restoreCtaText =
    when {
      canvasRehydratePending -> "Restore requested. Waiting for agent…"
      !canvasRehydrateErrorText.isNullOrBlank() -> canvasRehydrateErrorText!!
      else -> "Canvas reset. Tap to restore dashboard."
    }

  Box(modifier = Modifier.fillMaxSize()) {
    CanvasScreen(viewModel = viewModel, modifier = Modifier.fillMaxSize())

    if (showRestoreCta) {
      Surface(
        onClick = {
          if (canvasRehydratePending) return@Surface
          viewModel.requestCanvasRehydrate(source = "screen_tab_cta")
        },
        modifier = Modifier.align(Alignment.TopCenter).padding(horizontal = 16.dp, vertical = 16.dp),
        shape = RoundedCornerShape(12.dp),
        color = mobileSurface.copy(alpha = 0.9f),
        border = BorderStroke(1.dp, mobileBorder),
        shadowElevation = 4.dp,
      ) {
        Text(
          text = restoreCtaText,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
          style = mobileCallout.copy(fontWeight = FontWeight.Medium),
          color = mobileText,
        )
      }
    }
  }
}

@Composable
private fun TopStatusBar(
  statusText: String,
  statusVisual: StatusVisual,
) {
  val safeInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)

  val (chipBg, chipDot, chipText, chipBorder) =
    when (statusVisual) {
      StatusVisual.Connected ->
        listOf(
          mobileSuccessSoft,
          mobileSuccess,
          mobileSuccess,
          SolomonPrimeTokens.StatusMint,
        )
      StatusVisual.Connecting ->
        listOf(
          mobileAccentSoft,
          mobileAccent,
          mobileAccent,
          SolomonPrimeTokens.Cyan,
        )
      StatusVisual.Warning ->
        listOf(
          mobileWarningSoft,
          mobileWarning,
          mobileWarning,
          SolomonPrimeTokens.StatusWarn,
        )
      StatusVisual.Error ->
        listOf(
          mobileDangerSoft,
          mobileDanger,
          mobileDanger,
          SolomonPrimeTokens.StatusError,
        )
      StatusVisual.Offline ->
        listOf(
          mobileSurface,
          mobileTextTertiary,
          mobileTextSecondary,
          mobileBorder,
        )
    }

  Surface(
    modifier = Modifier.fillMaxWidth().windowInsetsPadding(safeInsets),
    color = SolomonPrimeTokens.Obsidian,
    border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
    shadowElevation = 0.dp,
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(
        text = "SOLOMONPRIME",
        style = mobileTitle2,
        color = SolomonPrimeTokens.Cyan,
      )
      Surface(
        shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp),
        color = chipBg,
        border = BorderStroke(1.dp, chipBorder),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Surface(
            modifier = Modifier.padding(top = 1.dp),
            color = chipDot,
            shape = RoundedCornerShape(1.dp),
          ) {
            Box(modifier = Modifier.padding(3.dp))
          }
          Text(
            text = statusText.trim().ifEmpty { "OFFLINE" }.uppercase(),
            style = mobileCaption1,
            color = chipText,
            maxLines = 1,
          )
        }
      }
    }
  }
}

@Composable
private fun BottomTabBar(
  activeTab: HomeTab,
  onSelect: (HomeTab) -> Unit,
) {
  val safeInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

  Box(
    modifier =
      Modifier
        .fillMaxWidth(),
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth(),
      color = SolomonPrimeTokens.SlateGlass,
      shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp),
      border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
      shadowElevation = 0.dp,
    ) {
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .windowInsetsPadding(safeInsets)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        HomeTab.entries.forEach { tab ->
          val active = tab == activeTab
          Surface(
            onClick = { onSelect(tab) },
            modifier = Modifier.weight(1f).heightIn(min = 54.dp),
            shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp),
            color = if (active) mobileAccentSoft else Color.Transparent,
            border = if (active) BorderStroke(1.dp, SolomonPrimeTokens.Cyan) else null,
            shadowElevation = 0.dp,
          ) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Icon(
                imageVector = tab.icon,
                contentDescription = tab.label,
                tint = if (active) mobileAccent else mobileTextTertiary,
              )
              Text(
                text = tab.label.uppercase(),
                color = if (active) mobileAccent else mobileTextSecondary,
                style = mobileCaption2.copy(fontWeight = if (active) FontWeight.Bold else FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }
}
