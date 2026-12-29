package com.solomonprime.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.solomonprime.android.MainViewModel

/**
 * Unified root composable for SolomonPrime Mobile + Tricorder Prime.
 * Routes into PostOnboardingTabs (Connect, Chat, Tricorder Scan Deck, Voice, Screen, Settings)
 * and opens the @tactical_cyan_hud Guided Onboarding Wizard whenever onboardingCompleted is false
 * (e.g., when the operator taps "Run onboarding again" in Connect -> Advanced controls).
 */
@Composable
fun RootScreen(viewModel: MainViewModel) {
  val onboardingCompleted by viewModel.onboardingCompleted.collectAsState()
  val cameraFlashToken by viewModel.cameraFlashToken.collectAsState()

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(SolomonPrimeTokens.Obsidian),
  ) {
    if (!onboardingCompleted) {
      SolomonPrimeOnboardingWizard(
        viewModel = viewModel,
        onFinished = { viewModel.setOnboardingCompleted(true) },
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      PostOnboardingTabs(
        viewModel = viewModel,
        modifier = Modifier.fillMaxSize(),
      )
    }
    CameraFlashOverlay(
      token = cameraFlashToken,
      modifier = Modifier.fillMaxSize(),
    )
  }
}

@Composable
private fun SolomonPrimeOnboardingWizard(
  viewModel: MainViewModel,
  onFinished: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val manualHost by viewModel.manualHost.collectAsState()
  val manualPort by viewModel.manualPort.collectAsState()
  val manualTls by viewModel.manualTls.collectAsState()
  val probeStatus by viewModel.controllerProbeStatus.collectAsState()
  val probeOk by viewModel.controllerProbeOk.collectAsState()
  val probing by viewModel.controllerProbing.collectAsState()

  var hostInput by rememberSaveable { mutableStateOf(manualHost) }
  var portInput by rememberSaveable { mutableStateOf(if (manualPort == 18789) "443" else manualPort.toString()) }
  var tlsInput by rememberSaveable { mutableStateOf(manualTls) }
  var permRefreshTick by rememberSaveable { mutableIntStateOf(0) }

  val requestedPerms = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.CAMERA)
    add(Manifest.permission.RECORD_AUDIO)
    add(Manifest.permission.READ_CONTACTS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      add(Manifest.permission.BLUETOOTH_SCAN)
      add(Manifest.permission.BLUETOOTH_CONNECT)
    }
  }
  val permLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
      permRefreshTick += 1
    }

  fun hasPerm(perm: String): Boolean {
    @Suppress("UNUSED_EXPRESSION")
    permRefreshTick
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
  }

  val shape = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)
  val safeInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

  Column(
    modifier =
      modifier
        .background(SolomonPrimeTokens.Obsidian)
        .windowInsetsPadding(safeInsets)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(
        "SOLOMONPRIME // DEVICE ONBOARDING",
        style = SolomonPrimeTokens.SectionHeadingStyle,
        color = SolomonPrimeTokens.Cyan,
      )
      Text("Tactical Controller & Tricorder Setup", style = mobileTitle1, color = SolomonPrimeTokens.TextPrimary)
      Text(
        "Verify your Tailscale Serve HTTPS or LAN mTLS controller link and grant sensor permissions for the integrated Tricorder Prime deck.",
        style = mobileCallout,
        color = SolomonPrimeTokens.TextSecondary,
      )
    }

    // Step 1: Controller Endpoint Verification
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = SolomonPrimeTokens.SlateGlass,
      border = BorderStroke(1.dp, if (probeOk) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelHairline),
    ) {
      Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("1 // CONTROLLER ENDPOINT (TAILSCALE SERVE / LAN HTTPS)", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
        OutlinedTextField(
          value = hostInput,
          onValueChange = { hostInput = it },
          label = { Text("Controller Host (e.g. host.tailnet.ts.net)", style = mobileCaption1) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
          textStyle = mobileBody.copy(fontFamily = FontFamily.Monospace, color = SolomonPrimeTokens.TextPrimary),
          shape = shape,
          colors = onboardingTextFieldColors(),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
          OutlinedTextField(
            value = portInput,
            onValueChange = { portInput = it },
            label = { Text("Port", style = mobileCaption1) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
            textStyle = mobileBody.copy(fontFamily = FontFamily.Monospace, color = SolomonPrimeTokens.TextPrimary),
            shape = shape,
            colors = onboardingTextFieldColors(),
          )
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("HTTPS/TLS", style = mobileCaption1, color = SolomonPrimeTokens.TextSecondary)
            Switch(
              checked = tlsInput,
              onCheckedChange = { tlsInput = it },
              colors = SwitchDefaults.colors(checkedTrackColor = SolomonPrimeTokens.Cyan),
            )
          }
        }
        Button(
          onClick = {
            val portNum = portInput.trim().toIntOrNull() ?: if (tlsInput) 443 else 8765
            viewModel.setManualEnabled(true)
            viewModel.setManualHost(hostInput.trim())
            viewModel.setManualPort(portNum)
            viewModel.setManualTls(tlsInput)
            viewModel.probeAndConnectHttpController(hostInput.trim(), portNum, tlsInput)
          },
          modifier = Modifier.fillMaxWidth().height(46.dp),
          shape = shape,
          colors =
            ButtonDefaults.buttonColors(
              containerColor = if (probeOk) SolomonPrimeTokens.StatusMintSoft else SolomonPrimeTokens.CyanSoft,
              contentColor = if (probeOk) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan,
            ),
        ) {
          Text(
            if (probing) "VERIFYING HTTPS /HEALTH..." else if (probeOk) "CONTROLLER VERIFIED (RE-CHECK)" else "VERIFY & LINK CONTROLLER",
            style = mobileHeadline.copy(fontWeight = FontWeight.Bold),
          )
        }
        Text(
          text = probeStatus,
          style = SolomonPrimeTokens.TabularReadoutStyle,
          color = if (probeOk) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
        )
      }
    }

    // Step 2: Tricorder & Sensor Permissions
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = shape,
      color = SolomonPrimeTokens.SlateGlass,
      border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
    ) {
      Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("2 // TRICORDER SENSOR & PERIPHERAL PERMISSIONS", style = SolomonPrimeTokens.SectionHeadingStyle, color = SolomonPrimeTokens.Cyan)
        PermissionRow("FINE LOCATION (WI-FI / BLE EM SPECTRUM)", hasPerm(Manifest.permission.ACCESS_FINE_LOCATION))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          PermissionRow("BLUETOOTH SCAN & GATT (BIOMETRIC RING)", hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT))
        }
        PermissionRow("CAMERA (OPT-IN VISION SNAPSHOT)", hasPerm(Manifest.permission.CAMERA))
        PermissionRow("MICROPHONE (OPT-IN PTT VOICE)", hasPerm(Manifest.permission.RECORD_AUDIO))
        PermissionRow("CONTACTS (LOCAL BLE METADATA MAPPING)", hasPerm(Manifest.permission.READ_CONTACTS))
        HorizontalDivider(color = SolomonPrimeTokens.SteelHairline)
        OutlinedButton(
          onClick = { permLauncher.launch(requestedPerms.toTypedArray()) },
          modifier = Modifier.fillMaxWidth().height(44.dp),
          shape = shape,
          border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
        ) {
          Text("REQUEST / REFRESH PERMISSIONS", style = mobileCaption1.copy(fontWeight = FontWeight.Bold), color = SolomonPrimeTokens.Cyan)
        }
      }
    }

    Button(
      onClick = onFinished,
      modifier = Modifier.fillMaxWidth().height(52.dp),
      shape = shape,
      colors =
        ButtonDefaults.buttonColors(
          containerColor = SolomonPrimeTokens.Cyan,
          contentColor = SolomonPrimeTokens.Obsidian,
        ),
    ) {
      Text("ENTER SOLOMONPRIME TRICORDER HUD", style = mobileHeadline.copy(fontWeight = FontWeight.Bold))
    }
  }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(label, style = mobileCaption1, color = SolomonPrimeTokens.TextSecondary)
    Text(
      text = if (granted) "GRANTED" else "NOT GRANTED",
      style = SolomonPrimeTokens.TabularReadoutStyle,
      color = if (granted) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
    )
  }
}

@Composable
private fun onboardingTextFieldColors() =
  OutlinedTextFieldDefaults.colors(
    focusedContainerColor = SolomonPrimeTokens.Obsidian,
    unfocusedContainerColor = SolomonPrimeTokens.Obsidian,
    focusedBorderColor = SolomonPrimeTokens.Cyan,
    unfocusedBorderColor = SolomonPrimeTokens.SteelHairline,
    focusedTextColor = SolomonPrimeTokens.TextPrimary,
    unfocusedTextColor = SolomonPrimeTokens.TextPrimary,
    cursorColor = SolomonPrimeTokens.Cyan,
  )
