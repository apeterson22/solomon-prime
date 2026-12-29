package com.solomonprime.android.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.solomonprime.android.tricorder.AndroidWifiRttBackend
import com.solomonprime.android.tricorder.WifiRttStatus
import com.solomonprime.android.tricorder.WifiRttSurvey
import java.util.Locale

@Composable
fun WifiRttControls() {
  val context = LocalContext.current
  val backend = remember(context) { AndroidWifiRttBackend(context) }
  val survey = remember(backend) { WifiRttSurvey(backend) }
  val state by survey.state.collectAsState()
  val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
  val active = lifecycle.isAtLeast(Lifecycle.State.STARTED)
  var dialogOpen by remember { mutableStateOf(false) }
  var permissionMessage by remember { mutableStateOf("") }
  val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    permissionMessage = if (backend.unavailableReason() == WifiRttStatus.PERMISSION_REQUIRED) {
      "Location or nearby Wi-Fi permission denied."
    } else {
      "Permission updated. Tap FIND RTT ACCESS POINTS again."
    }
  }
  DisposableEffect(survey, active) {
    if (active) survey.start()
    onDispose { survey.stop() }
  }
  fun close() {
    dialogOpen = false
    permissionMessage = ""
    survey.stop()
    if (active) survey.start()
  }
  Text(
    "WI-FI RTT RANGING",
    modifier = Modifier.clickable { dialogOpen = true }.padding(vertical = 6.dp),
    style = mobileCaption2,
    color = SolomonPrimeTokens.Cyan,
  )
  if (dialogOpen) {
    AlertDialog(
      onDismissRequest = { close() },
      title = { Text("Wi-Fi RTT ranging") },
      text = {
        Column(
          modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text("Foreground only. Scan Wi-Fi first, then select an RTT-capable access point. No connection is made.")
          Text("A range is not a verified position. AP coordinates, geometry, calibration and independent validation are required.")
          TextButton(
            enabled = active && state.status != WifiRttStatus.RANGING,
            onClick = {
              permissionMessage = ""
              if (backend.unavailableReason() == WifiRttStatus.PERMISSION_REQUIRED) {
                val requested = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requested.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                permissions.launch(requested.toTypedArray())
              } else {
                survey.refresh()
              }
            },
          ) { Text("FIND RTT ACCESS POINTS") }
          if (permissionMessage.isNotEmpty()) Text(permissionMessage)
          Text(
            when (state.status) {
              WifiRttStatus.IDLE -> "Not started."
              WifiRttStatus.UNSUPPORTED -> "Wi-Fi RTT is not supported on this phone."
              WifiRttStatus.PERMISSION_REQUIRED -> "Location and nearby Wi-Fi permissions are required."
              WifiRttStatus.LOCATION_DISABLED -> "Enable device location services and Wi-Fi scanning."
              WifiRttStatus.UNAVAILABLE -> "Wi-Fi RTT is currently unavailable. Check Wi-Fi."
              WifiRttStatus.NO_RESPONDERS -> "No fresh compatible access points found. Scan Wi-Fi and try again."
              WifiRttStatus.READY -> "Tap one access point to take a single range measurement."
              WifiRttStatus.RANGING -> "Measuring one access point..."
              WifiRttStatus.COMPLETE -> "Measurement for ${state.selectedLabel}:"
              WifiRttStatus.FAILED -> "Ranging failed or the scan is stale. Scan and try again."
            },
          )
          state.measurement?.let { result ->
            Text(
              String.format(
                Locale.US,
                "Range %.2f m; standard deviation %.2f m; samples %d/%d.",
                result.distanceMeters,
                result.standardDeviationMeters,
                result.successfulMeasurements,
                result.attemptedMeasurements,
              ),
            )
            Text("Standard deviation is not a validated accuracy bound.")
          }
          state.candidates.forEach { candidate ->
            TextButton(
              enabled = active && state.status != WifiRttStatus.RANGING,
              modifier = Modifier.fillMaxWidth(),
              onClick = { survey.range(candidate.id) },
            ) { Text(candidate.label) }
          }
        }
      },
      confirmButton = { TextButton(onClick = { close() }) { Text("CLOSE") } },
    )
  }
}
