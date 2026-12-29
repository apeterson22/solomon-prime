package com.solomonprime.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.solomonprime.android.tricorder.BluetoothPeerMesh
import com.solomonprime.android.tricorder.CameraAndAcousticAnalyzer
import com.solomonprime.android.tricorder.CameraBearingObservation
import com.solomonprime.android.tricorder.LocalPositionResult
import com.solomonprime.android.tricorder.ManualReference
import com.solomonprime.android.tricorder.ManualReferenceStore
import com.solomonprime.android.tricorder.MultiModalTriangulationEngine
import com.solomonprime.android.tricorder.TricorderLiveTelemetry
import com.solomonprime.android.tricorder.TricorderSensorController
import java.util.Locale

private val PANEL_SHARP_SHAPE = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)

/**
 * On-board Front & Rear Camera Optical Spectrum + Acoustic Frequency/Wavelength + Chirp Emitter panel.
 */
@Composable
fun CameraAndAcousticScanPanel(
  telemetry: TricorderLiveTelemetry,
  controller: TricorderSensorController,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  var camStatus by remember { mutableStateOf("OPT-IN: TAP FRONT OR REAR CAM TO SAMPLE OPTICAL λ") }
  var chirpStatus by remember { mutableStateOf("CHIRP READY (2000 Hz · λ=17.2 cm)") }

  val camPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      camStatus = if (granted) "CAMERA GRANTED — TAP FRONT OR REAR CAM AGAIN" else "CAMERA PERMISSION DENIED"
    }
  val micPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        controller.setAmbientDbEnabled(true)
      }
    }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    // 1. Front & Rear Camera Hardware Matrix + Opt-In Optical Wavelength Sampler
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
      ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          val frontCount = telemetry.cameraProfiles.count { it.facing == "FRONT" }
          val rearCount = telemetry.cameraProfiles.count { it.facing == "REAR" }
          Text(
            text = "FRONT & REAR CAMERAS // OPTICAL SPECTRUM ($frontCount FRONT · $rearCount REAR)",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          if (telemetry.cameraProfiles.isEmpty()) {
            Text("NO CAMERA2 SENSORS REPORTED ON THIS DEVICE", style = mobileCaption2, color = SolomonPrimeTokens.StatusWarn)
          } else {
            telemetry.cameraProfiles.forEach { cam ->
              val fovText = if (cam.horizontalFovDeg != null && cam.verticalFovDeg != null) {
                String.format(Locale.US, "FOV %.0f°×%.0f°", cam.horizontalFovDeg, cam.verticalFovDeg)
              } else {
                "FOV --"
              }
              val flText = cam.focalLengthMm?.let { String.format(Locale.US, "%.1fmm", it) } ?: "--"
              Text(
                text = "CAM[${cam.cameraId}] ${cam.facing} · $flText · $fovText · ${cam.maxPixelWidth}×${cam.maxPixelHeight} · FLASH=${if (cam.hasFlash) "YES" else "NO"}",
                style = SolomonPrimeTokens.TabularReadoutStyle,
                color = SolomonPrimeTokens.TextPrimary,
              )
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false to "SAMPLE REAR CAM", true to "SAMPLE FRONT CAM").forEach { (isFront, label) ->
              val selected = (isFront && telemetry.selectedCameraFacing == "FRONT") || (!isFront && telemetry.selectedCameraFacing == "REAR")
              Surface(
                modifier = Modifier.weight(1f).clickable {
                  val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                  if (!hasCam) {
                    camPermLauncher.launch(Manifest.permission.CAMERA)
                  } else {
                    camStatus = "SAMPLING ${if (isFront) "FRONT" else "REAR"} CAMERA..."
                    controller.sampleCameraOpticalSpectrum(preferFront = isFront) { sample ->
                      camStatus =
                        if (sample != null) {
                          String.format(
                            Locale.US,
                            "%s CAM[%s]: λ≈%.0f nm (%s) · LUMA %.0f · RGB(%.0f,%.0f,%.0f)",
                            sample.facing,
                            sample.cameraId,
                            sample.dominantWavelengthNm,
                            sample.spectralBand,
                            sample.meanLuma,
                            sample.redMean,
                            sample.greenMean,
                            sample.blueMean,
                          )
                        } else {
                          "CAMERA SAMPLE FAILED OR BUSY"
                        }
                    }
                  }
                },
                shape = PANEL_SHARP_SHAPE,
                color = if (selected) SolomonPrimeTokens.CyanSoft else SolomonPrimeTokens.Obsidian,
                border = BorderStroke(1.dp, if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.SteelBlue),
              ) {
                Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                  Text(label, style = mobileCaption1, color = if (selected) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary)
                }
              }
            }
          }

          Text(text = camStatus, style = SolomonPrimeTokens.TabularReadoutStyle, color = SolomonPrimeTokens.StatusMint)

          val azText = telemetry.azimuthDeg?.let { String.format(Locale.US, "AZ %.1f°", it) } ?: "AZ -- (ENABLE SENSORS)"
          val pitchText = telemetry.pitchDeg?.let { String.format(Locale.US, "PITCH %.1f°", it) } ?: "PITCH --"
          val rollText = telemetry.rollDeg?.let { String.format(Locale.US, "ROLL %.1f°", it) } ?: "ROLL --"
          Text(
            text = "BEARING VECTOR (${telemetry.selectedCameraFacing} CAM): $azText · $pitchText · $rollText",
            style = SolomonPrimeTokens.TabularReadoutStyle,
            color = SolomonPrimeTokens.Cyan,
          )
        }
      }
    }

    // 2. Acoustic Frequency, Wavelength & Calibration Chirp Panel
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
      ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            text = "ACOUSTIC SPECTRUM // SOUND FREQUENCY & WAVELENGTH",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          val dbText = telemetry.ambientDbSpl?.let { String.format(Locale.US, "%.1f dB", it) } ?: "-- dB"
          val hzText = telemetry.acousticPeakHz?.let { String.format(Locale.US, "%.0f Hz", it) } ?: "-- Hz"
          val wlText = telemetry.acousticWavelengthM?.let { String.format(Locale.US, "λ=%.2f m (%.0f cm)", it, it * 100f) } ?: "λ=--"
          Text(
            text = "LEVEL: $dbText  |  PEAK: $hzText  |  $wlText",
            style = SolomonPrimeTokens.TabularReadoutStyle,
            color = SolomonPrimeTokens.TextPrimary,
          )

          // 8-band acoustic spectrum bars (125 Hz .. 5 kHz)
          Canvas(
            modifier = Modifier.fillMaxWidth().height(68.dp).background(SolomonPrimeTokens.Obsidian, PANEL_SHARP_SHAPE),
          ) {
            val bands = telemetry.acousticBandLevels
            if (bands.isNotEmpty()) {
              val barW = size.width / bands.size.toFloat()
              bands.forEachIndexed { idx, v ->
                val h = (v.coerceIn(0.05f, 1f) * (size.height - 8f))
                drawRect(
                  color = if (v > 0.8f) SolomonPrimeTokens.StatusWarn else SolomonPrimeTokens.StatusMint,
                  topLeft = Offset(idx * barW + 4f, size.height - h),
                  size = Size((barW - 8f).coerceAtLeast(2f), h),
                )
              }
            }
          }
          Text(
            text = "BANDS: 125Hz · 250Hz · 500Hz · 1kHz · 1.5kHz · 2kHz · 3.2kHz · 5kHz",
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(
              modifier = Modifier.weight(1f).clickable {
                if (!telemetry.ambientAudioEnabled) {
                  val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                  if (!hasMic) {
                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                  } else {
                    controller.setAmbientDbEnabled(true)
                  }
                } else {
                  controller.setAmbientDbEnabled(false)
                }
              },
              shape = PANEL_SHARP_SHAPE,
              color = if (telemetry.ambientAudioEnabled) SolomonPrimeTokens.StatusMintSoft else SolomonPrimeTokens.CyanSoft,
              border = BorderStroke(1.dp, if (telemetry.ambientAudioEnabled) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(
                  if (telemetry.ambientAudioEnabled) "MIC SPECTRUM: LIVE" else "START MIC SPECTRUM",
                  style = mobileCaption1,
                  color = if (telemetry.ambientAudioEnabled) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan,
                )
              }
            }
            Surface(
              modifier = Modifier.weight(1f).clickable {
                val ok = controller.emitAcousticCalibrationChirp()
                chirpStatus = if (ok) "EMITTED 2000 Hz CHIRP (λ=17.2 cm)" else "AUDIO OUTPUT UNAVAILABLE"
              },
              shape = PANEL_SHARP_SHAPE,
              color = SolomonPrimeTokens.Obsidian,
              border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text("EMIT 2kHz CHIRP", style = mobileCaption1, color = SolomonPrimeTokens.Cyan)
              }
            }
          }
          Text(text = chirpStatus, style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
        }
      }
    }

    // 3. RF Wavelength Quick Readout (Wi-Fi / BLE)
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
      ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = "RF WAVELENGTHS // WI-FI & BLE BANDS",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          val topWifi = telemetry.emSpectrum.wifiObservations.take(4)
          if (topWifi.isEmpty()) {
            Text(
              "BLE 2.44 GHz: λ≈12.3 cm  |  Scan Wi-Fi on EM/RF tab for live AP frequencies & wavelengths.",
              style = mobileCaption2,
              color = SolomonPrimeTokens.TextSecondary,
            )
          } else {
            topWifi.forEach { ap ->
              val wlCm = CameraAndAcousticAnalyzer.rfFrequencyMhzToWavelengthCm(ap.frequencyMhz)
              Text(
                text = "${ap.ssidLabel.take(18)} · ${ap.frequencyMhz} MHz · λ=${wlCm?.let { String.format(Locale.US, "%.2f cm", it) } ?: "--"} · ${ap.rssiDbm} dBm",
                style = SolomonPrimeTokens.TabularReadoutStyle,
                color = SolomonPrimeTokens.TextPrimary,
              )
            }
          }
        }
      }
    }
  }
}

/**
 * Bluetooth RFCOMM Peer-to-Peer Phone Mesh (Flip 5 <-> ASUS <-> Galaxy S6)
 * + Multi-Modal Triangulation (Camera/Compass Bearings + Wi-Fi RTT + Acoustic/Optical λ + Barometer ΔZ).
 */
@Composable
fun BluetoothMeshAndTriangulationPanel(
  telemetry: TricorderLiveTelemetry,
  controller: TricorderSensorController,
  peerMesh: BluetoothPeerMesh,
  manualReferences: ManualReferenceStore?,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val meshState by peerMesh.state.collectAsState()
  val refState = manualReferences?.state?.collectAsState()?.value

  val btPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
      peerMesh.refreshPairedCandidates()
    }

  fun requestBtIfNeeded(onGranted: () -> Unit) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val needed = listOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
      ).filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
      if (needed.isNotEmpty()) {
        btPermLauncher.launch(needed.toTypedArray())
        return
      }
    }
    onGranted()
  }

  // Assemble honest camera/compass bearing observations from local phone (slot 0) + connected peers (slots 1, 2)
  val savedRefs = refState?.references.orEmpty().filterNotNull()
  val bearingObs = buildList {
    if (savedRefs.isNotEmpty() && telemetry.azimuthDeg != null) {
      add(
        CameraBearingObservation(
          anchor = savedRefs[0],
          compassAzimuthDeg = telemetry.azimuthDeg.toDouble(),
          cameraFacing = telemetry.selectedCameraFacing,
          opticalWavelengthNm = telemetry.lastOpticalSample?.dominantWavelengthNm,
          acousticPeakHz = telemetry.acousticPeakHz,
          acousticWavelengthM = telemetry.acousticWavelengthM,
        ),
      )
    }
    meshState.connectedPeers.forEachIndexed { idx, peer ->
      val pkt = peer.lastPacket
      val anchor: ManualReference? = savedRefs.getOrNull(idx + 1)
      if (pkt != null && anchor != null && pkt.azimuthDeg != null) {
        add(
          CameraBearingObservation(
            anchor = anchor,
            compassAzimuthDeg = pkt.azimuthDeg.toDouble(),
            cameraFacing = pkt.cameraFacing,
            opticalWavelengthNm = pkt.opticalWavelengthNm,
            acousticPeakHz = pkt.acousticPeakHz,
            acousticWavelengthM = pkt.acousticWavelengthM,
          ),
        )
      }
    }
  }
  val triSummary = MultiModalTriangulationEngine.fuseMultiModal(
    rttObservations = emptyList(),
    bearingObservations = bearingObs,
    relativeAltitudeMeters = telemetry.relativeAltitudeMeters?.toDouble(),
  )

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    // 1. Auto-Discovering Wi-Fi LAN + Bluetooth Phone-to-Phone Mesh Controls
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, if (meshState.connectedPeers.isNotEmpty()) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelHairline),
      ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            text = "SOLOMONPRIME MESH // AUTO LAN + BT LINK (${meshState.connectedPeers.size} CONNECTED)",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          Text(text = meshState.statusText, style = SolomonPrimeTokens.TabularReadoutStyle, color = SolomonPrimeTokens.TextPrimary)
          Text(
            text = "Auto-discovers Flip 5, ASUS, and S6 over home Wi-Fi LAN across rooms within 2s (no BT pairing required), plus scans nearby unpaired Bluetooth devices below.",
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(
              modifier = Modifier.weight(1f).clickable {
                if (meshState.serverActive) {
                  peerMesh.stopAll()
                } else {
                  peerMesh.startMeshServer()
                  peerMesh.broadcastPacket(controller.buildLocalMeshPacket())
                  requestBtIfNeeded {
                    peerMesh.refreshPairedCandidates()
                    peerMesh.startNearbyDiscovery()
                  }
                }
              },
              shape = PANEL_SHARP_SHAPE,
              color = if (meshState.serverActive) SolomonPrimeTokens.StatusMintSoft else SolomonPrimeTokens.CyanSoft,
              border = BorderStroke(1.dp, if (meshState.serverActive) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(
                  if (meshState.serverActive) "STOP MESH" else "START MESH",
                  style = mobileCaption1,
                  color = if (meshState.serverActive) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan,
                )
              }
            }
            Surface(
              modifier = Modifier.weight(1f).clickable {
                if (!meshState.serverActive) peerMesh.startMeshServer()
                peerMesh.broadcastPacket(controller.buildLocalMeshPacket())
                requestBtIfNeeded {
                  peerMesh.refreshPairedCandidates()
                  peerMesh.startNearbyDiscovery()
                }
              },
              shape = PANEL_SHARP_SHAPE,
              color = SolomonPrimeTokens.Obsidian,
              border = BorderStroke(1.dp, SolomonPrimeTokens.SteelBlue),
            ) {
              Box(modifier = Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(
                  if (meshState.btDiscovering) "SCANNING BT..." else "REFRESH / SCAN BT",
                  style = mobileCaption1,
                  color = SolomonPrimeTokens.Cyan,
                )
              }
            }
          }
        }
      }
    }

    // 2. Auto-Linked Live SolomonPrime Mesh Peers (Wi-Fi LAN + BT RFCOMM)
    if (meshState.connectedPeers.isNotEmpty()) {
      item {
        Text(
          text = "LIVE MESH PEERS (${meshState.connectedPeers.size})",
          style = SolomonPrimeTokens.SectionHeadingStyle,
          color = SolomonPrimeTokens.StatusMint,
        )
      }
      items(meshState.connectedPeers, key = { "live:${it.address}" }) { peer ->
        val transportTag = if (peer.transport == "WIFI_LAN") "WI-FI LAN" else "BT LINK"
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = PANEL_SHARP_SHAPE,
          color = SolomonPrimeTokens.Obsidian,
          border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
        ) {
          Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "${peer.name} · $transportTag",
                style = mobileCaption1,
                color = SolomonPrimeTokens.StatusMint,
                modifier = Modifier.weight(1f),
              )
              Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                  modifier = Modifier.clickable { peerMesh.broadcastPacket(controller.buildLocalMeshPacket()) },
                  shape = PANEL_SHARP_SHAPE,
                  color = SolomonPrimeTokens.StatusMintSoft,
                  border = BorderStroke(1.dp, SolomonPrimeTokens.StatusMint),
                ) {
                  Text(
                    text = "SYNC",
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    style = mobileCaption2,
                    color = SolomonPrimeTokens.StatusMint,
                  )
                }
                Surface(
                  modifier = Modifier.clickable { peerMesh.disconnectPeer(peer.address) },
                  shape = PANEL_SHARP_SHAPE,
                  color = SolomonPrimeTokens.Obsidian,
                  border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
                ) {
                  Text(
                    text = "DROP",
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    style = mobileCaption2,
                    color = SolomonPrimeTokens.TextSecondary,
                  )
                }
              }
            }
            peer.lastPacket?.let { pkt ->
              Text(
                text = formatPeerMeshTelemetryLine(pkt),
                style = SolomonPrimeTokens.TabularReadoutStyle,
                color = SolomonPrimeTokens.TextSecondary,
              )
            }
          }
        }
      }
    }

    // 3. Nearby Unpaired Bluetooth Devices (Live Discovery — phones not yet paired in Android BT!)
    if (meshState.nearbyUnpairedDevices.isNotEmpty()) {
      item {
        Text(
          text = "NEARBY UNPAIRED BLUETOOTH (${meshState.nearbyUnpairedDevices.size})",
          style = SolomonPrimeTokens.SectionHeadingStyle,
          color = SolomonPrimeTokens.Cyan,
        )
      }
      items(meshState.nearbyUnpairedDevices, key = { "near:${it.address}" }) { peer ->
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = PANEL_SHARP_SHAPE,
          color = SolomonPrimeTokens.Obsidian,
          border = BorderStroke(1.dp, SolomonPrimeTokens.CyanHairline),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "${peer.name} (${peer.address.takeLast(5)})",
              style = mobileCaption1,
              color = SolomonPrimeTokens.TextPrimary,
              modifier = Modifier.weight(1f),
            )
            Surface(
              modifier = Modifier.clickable {
                requestBtIfNeeded { peerMesh.pairAndConnectPeer(peer.address, peer.name) }
              },
              shape = PANEL_SHARP_SHAPE,
              color = SolomonPrimeTokens.CyanSoft,
              border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
            ) {
              Text(
                text = "PAIR & CONNECT",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                style = mobileCaption2,
                color = SolomonPrimeTokens.Cyan,
              )
            }
          }
        }
      }
    }

    // 4. Paired Bluetooth Devices (Phones prioritized at top)
    if (meshState.pairedCandidates.isNotEmpty()) {
      item {
        Text(
          text = "PAIRED BLUETOOTH DEVICES (${meshState.pairedCandidates.size})",
          style = SolomonPrimeTokens.SectionHeadingStyle,
          color = SolomonPrimeTokens.SteelBlue,
        )
      }
    }
    items(meshState.pairedCandidates, key = { "paired:${it.address}" }) { peer ->
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.Obsidian,
        border = BorderStroke(1.dp, if (peer.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.SteelHairline),
      ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "${peer.name} (${peer.address.takeLast(5)})",
              style = mobileCaption1,
              color = if (peer.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.TextPrimary,
              modifier = Modifier.weight(1f),
            )
            Surface(
              modifier = Modifier.clickable {
                requestBtIfNeeded {
                  if (peer.connected) {
                    peerMesh.disconnectPeer(peer.address)
                  } else {
                    peerMesh.connectToPeer(peer.address, peer.name)
                  }
                }
              },
              shape = PANEL_SHARP_SHAPE,
              color = if (peer.connected) SolomonPrimeTokens.StatusMintSoft else SolomonPrimeTokens.CyanSoft,
              border = BorderStroke(1.dp, if (peer.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan),
            ) {
              Text(
                text = if (peer.connected) "LINKED" else "CONNECT",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                style = mobileCaption2,
                color = if (peer.connected) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.Cyan,
              )
            }
          }
          peer.lastPacket?.let { pkt ->
            Text(
              text = formatPeerMeshTelemetryLine(pkt),
              style = SolomonPrimeTokens.TabularReadoutStyle,
              color = SolomonPrimeTokens.TextSecondary,
            )
          }
        }
      }
    }

    // 3. Multi-Modal Triangulation Output (Strictly Honest — Zero Fabricated Positions)
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PANEL_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, SolomonPrimeTokens.CyanHairline),
      ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(
            text = "MULTI-MODAL TRIANGULATION // CAMERA + SOUND + SENSORS",
            style = SolomonPrimeTokens.SectionHeadingStyle,
            color = SolomonPrimeTokens.Cyan,
          )
          Text(
            text = "ACTIVE RAYS: ${bearingObs.size} (SAVED ANCHORS: ${savedRefs.size}/3 · LINKED PEERS: ${meshState.connectedPeers.size})",
            style = SolomonPrimeTokens.TabularReadoutStyle,
            color = SolomonPrimeTokens.TextPrimary,
          )
          when (val pos = triSummary.position) {
            is LocalPositionResult.Estimate -> {
              val zTxt = pos.zMeters?.let { String.format(Locale.US, " · ΔZ=%.2fm", it) } ?: ""
              Text(
                text = String.format(
                  Locale.US,
                  "ESTIMATE (UNVERIFIED): X=%.2fm · Y=%.2fm%s · RESID=%.2fm · ±%.2fm",
                  pos.xMeters,
                  pos.yMeters,
                  zTxt,
                  pos.residualMeters,
                  pos.uncertaintyMeters,
                ),
                style = SolomonPrimeTokens.TabularReadoutStyle,
                color = SolomonPrimeTokens.StatusMint,
              )
            }
            is LocalPositionResult.Unavailable -> {
              Text(
                text = "STANDBY [${pos.reason.name}]: ${pos.detail}",
                style = mobileCaption2,
                color = SolomonPrimeTokens.StatusWarn,
              )
            }
          }
          if (triSummary.modalitiesUsed.isNotEmpty()) {
            Text(
              text = "MODALITIES: ${triSummary.modalitiesUsed.joinToString(" + ")}",
              style = mobileCaption2,
              color = SolomonPrimeTokens.Cyan,
            )
          }
          triSummary.opticalSummary?.let {
            Text(text = "OPTICAL: $it", style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
          }
          triSummary.acousticSummary?.let {
            Text(text = "ACOUSTIC: $it", style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
          }
          Text(
            text = "Enable Sensors on each phone, enter 2–3 anchor coordinates on the Map tab, link phones via BT Mesh above, and point each phone's Front or Rear camera at the target.",
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
        }
      }
    }
  }
}

internal fun formatPeerMeshTelemetryLine(pkt: com.solomonprime.android.tricorder.PeerMeshTelemetryPacket): String {
  val az = pkt.azimuthDeg?.let { String.format(Locale.US, "AZ %.0f° (%s)", it, pkt.cameraFacing) } ?: "AZ --"
  val snd = pkt.acousticPeakHz?.let { String.format(Locale.US, "%.0fHz/λ%.2fm", it, pkt.acousticWavelengthM ?: 0f) } ?: "SND --"
  val opt = pkt.opticalWavelengthNm?.let { String.format(Locale.US, "OPT %.0fnm", it) } ?: "OPT --"
  val emf = String.format(Locale.US, "%.1f", pkt.emfUt)
  return "$az · $snd · $opt · EMF ${emf}μT · BAT ${pkt.batteryPct}%"
}
