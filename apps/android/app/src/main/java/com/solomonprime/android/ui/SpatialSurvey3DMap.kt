package com.solomonprime.android.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.solomonprime.android.tricorder.BluetoothMeshPeerInfo
import com.solomonprime.android.tricorder.CameraBearingObservation
import com.solomonprime.android.tricorder.GeoCoordinateMath
import com.solomonprime.android.tricorder.LiveMotionTrack4D
import com.solomonprime.android.tricorder.LocalPositionResult
import com.solomonprime.android.tricorder.ManualReference
import com.solomonprime.android.tricorder.MappedDeviceKnowledgeRecord
import com.solomonprime.android.tricorder.MultiModalTriangulationEngine
import com.solomonprime.android.tricorder.Reconstructed3DObject
import com.solomonprime.android.tricorder.SonarPingFrame
import com.solomonprime.android.tricorder.TricorderLiveTelemetry
import com.solomonprime.android.tricorder.WallProvenance
import com.solomonprime.android.tricorder.WireframeWallSegment
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class DeviceIconType(val shortLabel: String) {
  PHONE_NODE("PHONE"),
  BIOMETRIC_RING("RING"),
  WIFI_ROUTER("WI-FI"),
  TV_DISPLAY("TV"),
  AUDIO_SPEAKER("AUDIO"),
  IOT_BEACON("IOT"),
  CONTROLLER_SERVER("SERVER"),
  MANUAL_ANCHOR("ANCHOR"),
  TRIANGULATED_TARGET("TARGET"),
}

data class Spatial3DNode(
  val id: String,
  val label: String,
  val iconType: DeviceIconType,
  val xMeters: Double,
  val yMeters: Double,
  val zMeters: Double,
  val isCalibratedCoordinate: Boolean,
  val uncertaintyMeters: Double? = null,
  val bearingDeg: Double? = null,
  val accentColorHex: Long = 0xFF00E5FFL,
)

data class Projected3DPoint(
  val sx: Float,
  val sy: Float,
  val depth: Float,
  val scale: Float,
)

/**
 * Pure 3-D perspective/isometric projection and custom device-type icon classifier
 * for the SolomonPrime Mobile Tactical 3-D Map (100% JVM unit-testable).
 */
object Spatial3DMath {
  private const val CAMERA_DISTANCE = 22.0

  fun project3D(
    x: Double,
    y: Double,
    z: Double,
    yawDeg: Float,
    pitchDeg: Float,
    zoom: Float,
    centerX: Float,
    centerY: Float,
    pixelsPerMeter: Float,
  ): Projected3DPoint {
    val yaw = yawDeg.toDouble() * (PI / 180.0)
    val pitch = pitchDeg.coerceIn(12f, 85f).toDouble() * (PI / 180.0)

    // Rotate around vertical Z axis by yaw
    val xr = x * cos(yaw) - y * sin(yaw)
    val yr = x * sin(yaw) + y * cos(yaw)

    // Tilt by pitch around screen X axis (pitch=85 is near top-down, pitch=38 is tactical 3D isometric)
    val sinP = sin(pitch)
    val cosP = cos(pitch)
    val yScreenWorld = yr * sinP + z * cosP
    val depthWorld = yr * cosP - z * sinP

    // Gentle perspective foreshortening clamped safely
    val persp = (CAMERA_DISTANCE / (CAMERA_DISTANCE - depthWorld).coerceAtLeast(6.0)).toFloat().coerceIn(0.55f, 1.8f)
    val scale = pixelsPerMeter * zoom.coerceIn(0.5f, 2.5f) * persp
    val sx = centerX + (xr.toFloat() * scale)
    val sy = centerY - (yScreenWorld.toFloat() * scale)
    return Projected3DPoint(sx = sx, sy = sy, depth = depthWorld.toFloat(), scale = persp)
  }

  fun classifyDeviceType(
    label: String,
    category: String = "",
    serviceLabels: List<String> = emptyList(),
  ): DeviceIconType {
    val text = "$label $category ${serviceLabels.joinToString(" ")}".lowercase(Locale.US)
    return when {
      text.contains("ring") || text.contains("rwfit") || text.contains("heart") || text.contains("wearable") || text.contains("watch") || text.contains("band") ->
        DeviceIconType.BIOMETRIC_RING
      text.contains("tv") || text.contains("roku") || text.contains("hisense") || text.contains("chromecast") || text.contains("bravia") || text.contains("webos") || text.contains("tizen") || text.contains("display") ->
        DeviceIconType.TV_DISPLAY
      text.contains("phone") || text.contains("flip") || text.contains("galaxy") || text.contains("sm-") || text.contains("asus") || text.contains("z01r") || text.contains("pixel") || text.contains("iphone") || text.contains("android") ->
        DeviceIconType.PHONE_NODE
      text.contains("speaker") || text.contains("audio") || text.contains("buds") || text.contains("airpods") || text.contains("headphone") || text.contains("soundbar") || text.contains("bose") || text.contains("sonos") || text.contains("jbl") ->
        DeviceIconType.AUDIO_SPEAKER
      text.contains("jarvis") || text.contains("homecore") || text.contains("controller") || text.contains("server") || text.contains("solomonprime") ->
        DeviceIconType.CONTROLLER_SERVER
      text.contains("wi-fi") || text.contains("wifi") || text.contains("router") || text.contains("ap") || text.contains("mesh") ->
        DeviceIconType.WIFI_ROUTER
      else -> DeviceIconType.IOT_BEACON
    }
  }

  /**
   * Builds the full list of 3-D map nodes cleanly separating:
   *  - Local phone + saved manual anchors + triangulated target (calibrated/local-frame 3-D space)
   *  - Unlocated Wi-Fi APs & BLE devices placed honestly along the outer 7.4m perimeter signal ring
   *    (explicitly marked isCalibratedCoordinate = false so RSSI is never misread as a position fix).
   */
  fun buildMapNodes(
    telemetry: TricorderLiveTelemetry,
    savedAnchors: List<ManualReference>,
    connectedPeers: List<BluetoothMeshPeerInfo>,
    triangulatedEstimate: LocalPositionResult.Estimate?,
  ): List<Spatial3DNode> {
    val nodes = mutableListOf<Spatial3DNode>()

    // 1. Local phone at origin (0, 0, barometer ΔZ)
    val localZ = telemetry.relativeAltitudeMeters?.toDouble() ?: 0.0
    val localBearing = telemetry.azimuthDeg?.let { az ->
      val base = if (telemetry.selectedCameraFacing.equals("FRONT", ignoreCase = true)) az + 180.0 else az.toDouble()
      ((base % 360.0) + 360.0) % 360.0
    }
    nodes.add(
      Spatial3DNode(
        id = "local-phone",
        label = "THIS PHONE",
        iconType = DeviceIconType.PHONE_NODE,
        xMeters = 0.0,
        yMeters = 0.0,
        zMeters = localZ,
        isCalibratedCoordinate = true,
        bearingDeg = localBearing,
        accentColorHex = 0xFF00E5FFL,
      ),
    )

    // 2. Saved manual anchors (and linked BT peers mapped to anchor slots 1, 2)
    savedAnchors.forEachIndexed { idx, anchor ->
      val peer = if (idx > 0) connectedPeers.getOrNull(idx - 1) else null
      val peerBearing = peer?.lastPacket?.azimuthDeg?.let { az ->
        val base = if (peer.lastPacket.cameraFacing.equals("FRONT", ignoreCase = true)) az + 180.0 else az.toDouble()
        ((base % 360.0) + 360.0) % 360.0
      }
      nodes.add(
        Spatial3DNode(
          id = "anchor-$idx",
          label = peer?.name ?: anchor.label,
          iconType = if (peer != null) DeviceIconType.PHONE_NODE else DeviceIconType.MANUAL_ANCHOR,
          xMeters = anchor.xMeters,
          yMeters = anchor.yMeters,
          zMeters = peer?.lastPacket?.relativeAltitudeMeters?.toDouble() ?: anchor.zMeters,
          isCalibratedCoordinate = true,
          uncertaintyMeters = anchor.uncertaintyMeters,
          bearingDeg = peerBearing,
          accentColorHex = if (peer != null) 0xFF5CC896L else 0xFFFFB020L,
        ),
      )
    }

    // 3. Active multi-modal triangulated estimate (explicitly unverified)
    if (triangulatedEstimate != null) {
      nodes.add(
        Spatial3DNode(
          id = "triangulated-target",
          label = "ESTIMATE",
          iconType = DeviceIconType.TRIANGULATED_TARGET,
          xMeters = triangulatedEstimate.xMeters,
          yMeters = triangulatedEstimate.yMeters,
          zMeters = triangulatedEstimate.zMeters ?: 0.0,
          isCalibratedCoordinate = true,
          uncertaintyMeters = triangulatedEstimate.uncertaintyMeters,
          accentColorHex = 0xFF5CC896L,
        ),
      )
    }

    // 4. Unlocated Wi-Fi APs & BLE devices on the outer 7.4m perimeter ring (deterministic angle by index, never fake XY!)
    val perimeterItems = mutableListOf<Triple<String, DeviceIconType, Int>>()
    telemetry.emSpectrum.wifiObservations.take(8).forEach { ap ->
      val icon = classifyDeviceType(ap.ssidLabel, "wifi")
      perimeterItems.add(Triple(ap.ssidLabel, if (icon == DeviceIconType.IOT_BEACON) DeviceIconType.WIFI_ROUTER else icon, ap.rssiDbm))
    }
    telemetry.emSpectrum.bleObservations.take(12).forEach { ble ->
      val icon = classifyDeviceType(ble.label, ble.category, ble.serviceLabels)
      perimeterItems.add(Triple(ble.label, icon, ble.rssiDbm))
    }
    // Also show connected BT mesh peers that don't yet have an anchor slot on the perimeter ring
    val unanchoredPeers = connectedPeers.drop((savedAnchors.size - 1).coerceAtLeast(0))
    unanchoredPeers.forEach { p ->
      perimeterItems.add(Triple(p.name, DeviceIconType.PHONE_NODE, -45))
    }

    val ringRadius = 7.4
    val totalRing = perimeterItems.size.coerceAtLeast(1)
    perimeterItems.forEachIndexed { idx, (label, iconType, rssi) ->
      val angle = (2.0 * PI * idx) / totalRing
      // Subtle Z lift by signal band (5GHz/stronger slightly elevated visually on perimeter ring, clearly marked unlocated)
      val zHint = ((rssi + 95).coerceIn(0, 60) / 60.0) * 1.4
      nodes.add(
        Spatial3DNode(
          id = "ring-$idx-${label.take(8)}",
          label = label.take(14),
          iconType = iconType,
          xMeters = ringRadius * sin(angle),
          yMeters = ringRadius * cos(angle),
          zMeters = zHint,
          isCalibratedCoordinate = false,
          accentColorHex = colorForIconType(iconType),
        ),
      )
    }

    return nodes
  }

  fun colorForIconType(type: DeviceIconType): Long =
    when (type) {
      DeviceIconType.PHONE_NODE -> 0xFF00E5FFL
      DeviceIconType.BIOMETRIC_RING -> 0xFF5CC896L
      DeviceIconType.WIFI_ROUTER -> 0xFF38BDF8L
      DeviceIconType.TV_DISPLAY -> 0xFFA78BFAL
      DeviceIconType.AUDIO_SPEAKER -> 0xFFF472B6L
      DeviceIconType.IOT_BEACON -> 0xFF5B738CL
      DeviceIconType.CONTROLLER_SERVER -> 0xFF00E5FFL
      DeviceIconType.MANUAL_ANCHOR -> 0xFFFFB020L
      DeviceIconType.TRIANGULATED_TARGET -> 0xFF5CC896L
    }
}

private val MAP_SHARP_SHAPE = RoundedCornerShape(SolomonPrimeTokens.CornerRadiusSharp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpatialSurvey3DMapCanvas(
  telemetry: TricorderLiveTelemetry,
  savedAnchors: List<ManualReference>,
  connectedPeers: List<BluetoothMeshPeerInfo>,
  modifier: Modifier = Modifier,
  wireframeWalls: List<WireframeWallSegment> = emptyList(),
  syncedBrainDevices: List<MappedDeviceKnowledgeRecord> = emptyList(),
  reconstructedObjects: List<Reconstructed3DObject> = emptyList(),
  controllerMotionTracks: List<LiveMotionTrack4D> = emptyList(),
  sonarFrame: SonarPingFrame? = null,
  sonarVisionEnabled: Boolean = true,
  onToggleSonarVision: () -> Unit = {},
  timeFraction: Float = 1.0f,
  onTimeFractionChange: (Float) -> Unit = {},
) {
  var yawDeg by remember { mutableFloatStateOf(32f) }
  var pitchDeg by remember { mutableFloatStateOf(38f) }
  var zoom by remember { mutableFloatStateOf(1.0f) }
  var panX by remember { mutableFloatStateOf(0f) }
  var panY by remember { mutableFloatStateOf(0f) }
  var freeOrbit by remember { mutableStateOf(false) }
  var expanded by remember { mutableStateOf(false) }
  // 0 = ROOM (10m), 1 = HOUSE (30m), 2 = PROPERTY GPS (auto-fit)
  var scaleMode by remember { mutableIntStateOf(0) }
  var showWalls by remember { mutableStateOf(true) }
  var showRf by remember { mutableStateOf(true) }
  var selectedInspection by remember { mutableStateOf<String?>(null) }
  var selectedId by remember { mutableStateOf<String?>(null) }

  // Smooth Dark Knight volumetric sonar wavefront pulse (0..1) when Sonar Vision is active
  val infiniteTransition = rememberInfiniteTransition(label = "sonar-pulse")
  val sonarPulseProgress by infiniteTransition.animateFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 2600, easing = LinearEasing),
      repeatMode = RepeatMode.Restart,
    ),
    label = "sonar-wavefront",
  )

  // Compute honest multi-modal triangulation if >= 2 anchored phone bearings exist
  val bearingObs = buildList {
    if (savedAnchors.isNotEmpty() && telemetry.azimuthDeg != null) {
      add(
        CameraBearingObservation(
          anchor = savedAnchors[0],
          compassAzimuthDeg = telemetry.azimuthDeg.toDouble(),
          cameraFacing = telemetry.selectedCameraFacing,
          opticalWavelengthNm = telemetry.lastOpticalSample?.dominantWavelengthNm,
          acousticPeakHz = telemetry.acousticPeakHz,
          acousticWavelengthM = telemetry.acousticWavelengthM,
        ),
      )
    }
    connectedPeers.forEachIndexed { idx, peer ->
      val pkt = peer.lastPacket
      val anchor = savedAnchors.getOrNull(idx + 1)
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
  val triEstimate = triSummary.position as? LocalPositionResult.Estimate
  val baseNodes = Spatial3DMath.buildMapNodes(telemetry, savedAnchors, connectedPeers, triEstimate)
  // Project GPS-synced remote barn/property nodes into local East/North meters when GPS is available
  val gpsPropertyNodes = remember(syncedBrainDevices, telemetry.gpsLatitude, telemetry.gpsLongitude) {
    val oLat = telemetry.gpsLatitude
    val oLon = telemetry.gpsLongitude
    if (!GeoCoordinateMath.isValidCoordinate(oLat, oLon)) {
      emptyList()
    } else {
      syncedBrainDevices.mapNotNull { rec ->
        if (!GeoCoordinateMath.isValidCoordinate(rec.gpsLatitude, rec.gpsLongitude)) return@mapNotNull null
        val (eastM, northM) = GeoCoordinateMath.relativeEastNorthMeters(oLat!!, oLon!!, rec.gpsLatitude!!, rec.gpsLongitude!!)
        val distM = GeoCoordinateMath.haversineDistanceMeters(oLat, oLon, rec.gpsLatitude, rec.gpsLongitude)
        val icon = runCatching { DeviceIconType.valueOf(rec.deviceType) }.getOrDefault(DeviceIconType.IOT_BEACON)
        Spatial3DNode(
          id = "gps:${rec.deviceId}",
          label = "${rec.displayName} (${GeoCoordinateMath.formatDistance(distM)})",
          iconType = icon,
          xMeters = eastM,
          yMeters = northM,
          zMeters = (rec.zMeters ?: 0.5),
          isCalibratedCoordinate = true,
          accentColorHex = Spatial3DMath.colorForIconType(icon),
        )
      }
    }
  }
  val nodes = remember(baseNodes, gpsPropertyNodes, showRf) {
    val filteredBase = if (showRf) baseNodes else baseNodes.filter { it.isCalibratedCoordinate }
    filteredBase + gpsPropertyNodes
  }
  val perimeterCount = nodes.count { !it.isCalibratedCoordinate }

  // Compute grid extent based on ROOM (6m half), HOUSE (18m half), or PROPERTY GPS (auto-fit up to miles!)
  val maxCoordExtent = remember(nodes, wireframeWalls, scaleMode) {
    when (scaleMode) {
      0 -> 6.5
      1 -> 18.0
      else -> {
        val nodeMax = nodes.filter { it.isCalibratedCoordinate }.maxOfOrNull { maxOf(kotlin.math.abs(it.xMeters), kotlin.math.abs(it.yMeters)) } ?: 25.0
        val wallMax = wireframeWalls.maxOfOrNull { maxOf(kotlin.math.abs(it.x1Meters), kotlin.math.abs(it.y1Meters), kotlin.math.abs(it.x2Meters), kotlin.math.abs(it.y2Meters)) } ?: 10.0
        maxOf(25.0, maxOf(nodeMax, wallMax) * 1.25)
      }
    }
  }
  val scaleLabel = when (scaleMode) {
    0 -> "ROOM"
    1 -> "HOUSE"
    else -> "PROP"
  }
  val lastHitTargets = remember { mutableListOf<Triple<String, Offset, String>>() }

  Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    // Interactive 3-D/4-D Canvas Header + Controls
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = String.format(Locale.US, "4D WIREFRAME · YAW %.0f° · TILT %.0f° · %.1fx", yawDeg, pitchDeg, zoom),
        style = SolomonPrimeTokens.TabularReadoutStyle,
        color = SolomonPrimeTokens.Cyan,
        modifier = Modifier.weight(1f),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        MapControlChip("-") { zoom = (zoom - 0.25f).coerceIn(0.4f, 3.5f) }
        MapControlChip("+") { zoom = (zoom + 0.25f).coerceIn(0.4f, 3.5f) }
        MapControlChip(if (pitchDeg > 72f) "SIDE" else if (pitchDeg < 22f) "3D" else "TOP") {
          pitchDeg = when {
            pitchDeg > 72f -> 18f
            pitchDeg < 22f -> 38f
            else -> 82f
          }
        }
        MapControlChip(if (freeOrbit) "SCROLL" else "ORBIT") { freeOrbit = !freeOrbit }
        MapControlChip(if (expanded) "MINI" else "MAX") { expanded = !expanded }
        MapControlChip("RST") {
          yawDeg = 32f
          pitchDeg = 38f
          zoom = 1.0f
          panX = 0f
          panY = 0f
          freeOrbit = false
        }
      }
    }

    // Scale & Layer Filter Chips (Room / House / Property GPS + Sonar Vision / Walls / RF toggles)
    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      MapControlChip("SCALE: $scaleLabel") { scaleMode = (scaleMode + 1) % 3 }
      MapControlChip(if (sonarVisionEnabled) "SONAR: ON" else "SONAR: OFF") { onToggleSonarVision() }
      MapControlChip(if (showWalls) "WALLS: ON (${wireframeWalls.size})" else "WALLS: OFF") { showWalls = !showWalls }
      MapControlChip(if (showRf) "RF RING: ON" else "RF RING: OFF") { showRf = !showRf }
    }

    // Interactive 3-D/4-D Wireframe Canvas (Tap any wall/node to inspect; ORBIT unlocks pinch-zoom + pan + 2-axis tilt!)
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .height(if (expanded) 430.dp else 245.dp)
          .background(SolomonPrimeTokens.ObsidianPure, MAP_SHARP_SHAPE)
          .border(
            1.dp,
            if (freeOrbit) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.CyanHairline,
            MAP_SHARP_SHAPE,
          )
          .pointerInput(Unit) {
            detectTapGestures { tapOffset ->
              var best: Triple<String, Offset, String>? = null
              var bestDist = 56f
              for (t in lastHitTargets) {
                val d = hypot(tapOffset.x - t.second.x, tapOffset.y - t.second.y)
                if (d < bestDist) {
                  bestDist = d
                  best = t
                }
              }
              if (best != null) {
                selectedId = best.first
                selectedInspection = best.third
              } else {
                selectedId = null
                selectedInspection = null
              }
            }
          }
          .pointerInput(freeOrbit) {
            if (freeOrbit) {
              detectTransformGestures { _, pan, gestureZoom, _ ->
                if (kotlin.math.abs(gestureZoom - 1f) > 0.005f) {
                  zoom = (zoom * gestureZoom).coerceIn(0.4f, 3.5f)
                }
                yawDeg = ((yawDeg + pan.x * 0.42f) % 360f + 360f) % 360f
                pitchDeg = (pitchDeg + pan.y * 0.32f).coerceIn(14f, 86f)
              }
            } else {
              detectHorizontalDragGestures { change, dragAmount ->
                change.consume()
                yawDeg = ((yawDeg + dragAmount * 0.45f) % 360f + 360f) % 360f
              }
            }
          },
    ) {
      Canvas(modifier = Modifier.matchParentSize()) {
        val cx = size.width / 2f + panX
        val cy = size.height * 0.56f + panY
        val ppm = (size.minDimension / (maxCoordExtent.toFloat() * 2.5f))
        val gridHalf = maxCoordExtent
        val gridStep = maxCoordExtent / 3.0

        fun proj(x: Double, y: Double, z: Double): Projected3DPoint =
          Spatial3DMath.project3D(x, y, z, yawDeg, pitchDeg, zoom, cx, cy, ppm)

        lastHitTargets.clear()

        // 1. 3-D Floor Grid (auto-scaled across Room / House / Property)
        val gridColor = SolomonPrimeTokens.SteelBlue.copy(alpha = 0.28f)
        for (idx in -3..3) {
          val v = idx * gridStep
          val a = proj(v, -gridHalf, 0.0)
          val b = proj(v, gridHalf, 0.0)
          drawLine(gridColor, Offset(a.sx, a.sy), Offset(b.sx, b.sy), strokeWidth = 1f)

          val c = proj(-gridHalf, v, 0.0)
          val d = proj(gridHalf, v, 0.0)
          drawLine(gridColor, Offset(c.sx, c.sy), Offset(d.sx, d.sy), strokeWidth = 1f)
        }

        // 2. Concentric 3-D Range Rings + Dashed UNLOCATED SIGNAL RING
        val ringSteps = 48
        val rings = listOf(gridStep to false, (gridStep * 2.0) to false, gridHalf to false, (gridHalf * 1.18) to true)
        for ((r, isOuter) in rings) {
          val path = Path()
          for (s in 0..ringSteps) {
            val ang = (2.0 * PI * s) / ringSteps
            val p = proj(r * sin(ang), r * cos(ang), 0.0)
            if (s == 0) path.moveTo(p.sx, p.sy) else path.lineTo(p.sx, p.sy)
          }
          drawPath(
            path = path,
            color = if (isOuter) SolomonPrimeTokens.StatusWarn.copy(alpha = 0.45f) else SolomonPrimeTokens.Cyan.copy(alpha = 0.24f),
            style =
              Stroke(
                width = if (isOuter) 1.4f else 1f,
                pathEffect = if (isOuter) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null,
              ),
          )
        }

        // 2B. 3-D / 4-D Wireframe House & Property Wall Planes (Depth/LiDAR, Sonic, Wi-Fi λ, Manual Trace)
        if (showWalls && wireframeWalls.isNotEmpty()) {
          val sortedWalls = wireframeWalls.sortedBy { w ->
            proj((w.x1Meters + w.x2Meters) / 2.0, (w.y1Meters + w.y2Meters) / 2.0, w.heightZMeters / 2.0).depth
          }
          for (w in sortedWalls) {
            val b1 = proj(w.x1Meters, w.y1Meters, w.baseZMeters)
            val b2 = proj(w.x2Meters, w.y2Meters, w.baseZMeters)
            val t1 = proj(w.x1Meters, w.y1Meters, w.baseZMeters + w.heightZMeters)
            val t2 = proj(w.x2Meters, w.y2Meters, w.baseZMeters + w.heightZMeters)
            val midB = proj((w.x1Meters + w.x2Meters) / 2.0, (w.y1Meters + w.y2Meters) / 2.0, w.baseZMeters)
            val midT = proj((w.x1Meters + w.x2Meters) / 2.0, (w.y1Meters + w.y2Meters) / 2.0, w.baseZMeters + w.heightZMeters)
            val isSel = selectedId == w.id
            val baseColor = when {
              isSel -> SolomonPrimeTokens.Cyan
              sonarVisionEnabled -> SolomonPrimeTokens.Cyan
              else -> Color(w.provenance.accentHex)
            }
            val alpha = (0.45f + w.confidence * 0.5f).coerceIn(0.45f, 0.98f)
            val dashed = if (w.provenance == WallProvenance.WIFI_ATTENUATION) PathEffect.dashPathEffect(floatArrayOf(7f, 5f)) else null

            // Translucent wireframe wall face (intensified cyan glow in Dark Knight Sonar Vision mode)
            val face = Path().apply {
              moveTo(b1.sx, b1.sy)
              lineTo(b2.sx, b2.sy)
              lineTo(t2.sx, t2.sy)
              lineTo(t1.sx, t1.sy)
              close()
            }
            drawPath(face, color = baseColor.copy(alpha = if (isSel) 0.28f else if (sonarVisionEnabled) 0.16f else 0.11f))

            // Outer sonar halo pass when Sonar Vision is enabled
            if (sonarVisionEnabled) {
              drawLine(SolomonPrimeTokens.Cyan.copy(alpha = 0.24f), Offset(b1.sx, b1.sy), Offset(b2.sx, b2.sy), strokeWidth = 5.5f)
              drawLine(SolomonPrimeTokens.Cyan.copy(alpha = 0.20f), Offset(t1.sx, t1.sy), Offset(t2.sx, t2.sy), strokeWidth = 4.5f)
            }

            // Floor edge, ceiling roofline, corner studs, and center wireframe rib
            val strokeW = if (isSel) 2.8f else if (sonarVisionEnabled) 2.1f else 1.8f
            drawLine(baseColor.copy(alpha = alpha), Offset(b1.sx, b1.sy), Offset(b2.sx, b2.sy), strokeWidth = strokeW, pathEffect = dashed)
            drawLine(baseColor.copy(alpha = alpha * 0.9f), Offset(t1.sx, t1.sy), Offset(t2.sx, t2.sy), strokeWidth = strokeW, pathEffect = dashed)
            drawLine(baseColor.copy(alpha = alpha * 0.85f), Offset(b1.sx, b1.sy), Offset(t1.sx, t1.sy), strokeWidth = 1.4f, pathEffect = dashed)
            drawLine(baseColor.copy(alpha = alpha * 0.85f), Offset(b2.sx, b2.sy), Offset(t2.sx, t2.sy), strokeWidth = 1.4f, pathEffect = dashed)
            drawLine(baseColor.copy(alpha = alpha * 0.45f), Offset(midB.sx, midB.sy), Offset(midT.sx, midT.sy), strokeWidth = 1.0f)

            val hitCenter = Offset((midB.sx + midT.sx) / 2f, (midB.sy + midT.sy) / 2f)
            lastHitTargets.add(
              Triple(
                w.id,
                hitCenter,
                "${w.label} [${w.provenance.shortTag} · ${(w.confidence * 100).toInt()}%] · ${w.zone} · ${w.detailNote}",
              ),
            )
          }
        }

        // 2C. Expanding Volumetric Sonar Pulse Rings from THIS PHONE + Anchored Mesh Peers (Dark Knight Sonar Vision)
        if (sonarVisionEnabled) {
          val pulseRadius = maxCoordExtent * sonarPulseProgress.toDouble()
          val pulseAlpha = ((1f - sonarPulseProgress) * 0.65f).coerceIn(0f, 0.65f)
          val emitters = buildList {
            add(0.0 to 0.0)
            savedAnchors.drop(1).take(connectedPeers.size).forEach { a -> add(a.xMeters to a.yMeters) }
          }
          for ((ex, ey) in emitters) {
            val pulsePath = Path()
            for (s in 0..36) {
              val ang = (2.0 * PI * s) / 36
              val p = proj(ex + pulseRadius * sin(ang), ey + pulseRadius * cos(ang), 0.15)
              if (s == 0) pulsePath.moveTo(p.sx, p.sy) else pulsePath.lineTo(p.sx, p.sy)
            }
            drawPath(pulsePath, color = SolomonPrimeTokens.Cyan.copy(alpha = pulseAlpha), style = Stroke(2.0f))
          }

          // Render real sonar echo arcs along phone compass azimuth when an actual ping returned echoes
          val frame = sonarFrame
          val az = telemetry.azimuthDeg?.toDouble()
          if (frame != null && frame.ok && frame.echoes.isNotEmpty() && az != null) {
            val rad = az * (PI / 180.0)
            for (pk in frame.echoes) {
              val ex = sin(rad) * pk.distanceMeters
              val ey = cos(rad) * pk.distanceMeters
              val pFloor = proj(ex, ey, 0.0)
              val pMid = proj(ex, ey, 1.3)
              drawLine(SolomonPrimeTokens.StatusMint.copy(alpha = 0.85f), Offset(pFloor.sx, pFloor.sy), Offset(pMid.sx, pMid.sy), 2.2f)
              drawCircle(SolomonPrimeTokens.Cyan.copy(alpha = 0.85f), radius = (5f + pk.normalizedAmplitude * 6f), center = Offset(pMid.sx, pMid.sy), style = Stroke(1.8f))
            }
          }
        }

        // 2D. Reconstructed 3-D Wireframe Objects from SolomonPrime Distributed Knowledge Brain (/api/v1/spatial/scene4d)
        for (obj in reconstructedObjects) {
          val hw = (obj.widthMeters / 2.0).coerceIn(0.18, 2.5)
          val hd = (obj.depthMeters / 2.0).coerceIn(0.18, 2.5)
          val z0 = (obj.zMeters - obj.heightMeters / 2.0).coerceAtLeast(0.0)
          val z1 = z0 + obj.heightMeters.coerceIn(0.25, 2.4)
          val cornersB = listOf(
            proj(obj.xMeters - hw, obj.yMeters - hd, z0),
            proj(obj.xMeters + hw, obj.yMeters - hd, z0),
            proj(obj.xMeters + hw, obj.yMeters + hd, z0),
            proj(obj.xMeters - hw, obj.yMeters + hd, z0),
          )
          val cornersT = listOf(
            proj(obj.xMeters - hw, obj.yMeters - hd, z1),
            proj(obj.xMeters + hw, obj.yMeters - hd, z1),
            proj(obj.xMeters + hw, obj.yMeters + hd, z1),
            proj(obj.xMeters - hw, obj.yMeters + hd, z1),
          )
          val isSel = selectedId == "obj:${obj.objectId}"
          val objColor = if (isSel) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.StatusMint
          val wStroke = if (isSel) 2.4f else 1.5f
          for (i in 0 until 4) {
            val j = (i + 1) % 4
            drawLine(objColor.copy(alpha = 0.85f), Offset(cornersB[i].sx, cornersB[i].sy), Offset(cornersB[j].sx, cornersB[j].sy), wStroke)
            drawLine(objColor.copy(alpha = 0.90f), Offset(cornersT[i].sx, cornersT[i].sy), Offset(cornersT[j].sx, cornersT[j].sy), wStroke)
            drawLine(objColor.copy(alpha = 0.70f), Offset(cornersB[i].sx, cornersB[i].sy), Offset(cornersT[i].sx, cornersT[i].sy), 1.2f)
          }
          val centerPt = proj(obj.xMeters, obj.yMeters, (z0 + z1) / 2.0)
          lastHitTargets.add(
            Triple(
              "obj:${obj.objectId}",
              Offset(centerPt.sx, centerPt.sy),
              String.format(
                Locale.US,
                "3D OBJECT: %s [%s] · %.1fx%.1fx%.1fm · conf=%d%% · zone=%s",
                obj.label,
                obj.category,
                obj.widthMeters,
                obj.depthMeters,
                obj.heightMeters,
                (obj.confidence * 100).toInt(),
                obj.zone,
              ),
            ),
          )
        }

        // 2E. Live Moving Target Indicator (MTI) Acoustic Targets & Controller 4D Motion Tracks
        val mtiList = sonarFrame?.mtiTargets.orEmpty()
        for (mt in mtiList) {
          val p = proj(mt.xMeters, mt.yMeters, mt.zMeters)
          val pos = Offset(p.sx, p.sy)
          drawCircle(SolomonPrimeTokens.StatusWarn.copy(alpha = 0.30f), radius = 15f, center = pos)
          drawCircle(SolomonPrimeTokens.StatusWarn, radius = 9f, center = pos, style = Stroke(2.2f))
          drawCircle(SolomonPrimeTokens.StatusError, radius = 3.5f, center = pos)
          lastHitTargets.add(
            Triple(
              mt.id,
              pos,
              String.format(Locale.US, "LIVE SONAR MTI MOTION @ %.2fm · az=%.0f° · Δ=%.2f", mt.distanceMeters, mt.azimuthDeg, mt.deltaEnergy),
            ),
          )
        }
        for (trk in controllerMotionTracks) {
          val pts = trk.waypoints.map { wp -> proj(wp.xMeters, wp.yMeters, wp.zMeters) }
          for (i in 0 until pts.size - 1) {
            drawLine(
              SolomonPrimeTokens.StatusError.copy(alpha = 0.90f),
              Offset(pts[i].sx, pts[i].sy),
              Offset(pts[i + 1].sx, pts[i + 1].sy),
              strokeWidth = 2.6f,
            )
          }
          val head = pts.lastOrNull()
          if (head != null) {
            val pos = Offset(head.sx, head.sy)
            drawCircle(SolomonPrimeTokens.StatusError.copy(alpha = 0.28f), radius = 16f, center = pos)
            drawCircle(SolomonPrimeTokens.StatusWarn, radius = 8f, center = pos, style = Stroke(2.0f))
            lastHitTargets.add(
              Triple(
                "trk:${trk.trackId}",
                pos,
                String.format(
                  Locale.US,
                  "4D MOTION TRACK %s · %.2f m/s · %s · conf=%d%%",
                  trk.trackId,
                  trk.estimatedSpeedMps,
                  trk.modalities.joinToString("+"),
                  (trk.confidence * 100).toInt(),
                ),
              ),
            )
          }
        }

        // 3. 3-D Coordinate Axes (X East, Y North, Z Altitude)
        val origin = proj(0.0, 0.0, 0.0)
        val north = proj(0.0, 6.6, 0.0)
        val east = proj(6.6, 0.0, 0.0)
        val upZ = proj(0.0, 0.0, 3.6)
        drawLine(SolomonPrimeTokens.Cyan.copy(alpha = 0.65f), Offset(origin.sx, origin.sy), Offset(north.sx, north.sy), 2f)
        drawLine(SolomonPrimeTokens.SteelBlue.copy(alpha = 0.65f), Offset(origin.sx, origin.sy), Offset(east.sx, east.sy), 1.6f)
        drawLine(SolomonPrimeTokens.StatusMint.copy(alpha = 0.7f), Offset(origin.sx, origin.sy), Offset(upZ.sx, upZ.sy), 1.8f)

        // 4. Depth-sort all 3-D nodes so nearer nodes render cleanly on top
        val projectedNodes =
          nodes.map { node ->
            val top = proj(node.xMeters, node.yMeters, node.zMeters)
            val base = proj(node.xMeters, node.yMeters, 0.0)
            Triple(node, top, base)
          }.sortedBy { it.second.depth }

        for ((node, top, base) in projectedNodes) {
          val accent = Color(node.accentColorHex)

          // Vertical Z-elevation pillar + floor shadow dot
          drawCircle(accent.copy(alpha = 0.35f), radius = 3.2f * base.scale, center = Offset(base.sx, base.sy))
          if (kotlin.math.abs(node.zMeters) > 0.05) {
            drawLine(
              color = accent.copy(alpha = 0.55f),
              start = Offset(base.sx, base.sy),
              end = Offset(top.sx, top.sy),
              strokeWidth = 1.4f,
              pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)),
            )
          }

          // Uncertainty footprint ring for calibrated anchors & triangulated estimates
          val unc = node.uncertaintyMeters
          if (node.isCalibratedCoordinate && unc != null && unc > 0.0) {
            val uPath = Path()
            for (s in 0..24) {
              val ang = (2.0 * PI * s) / 24
              val p = proj(node.xMeters + unc * sin(ang), node.yMeters + unc * cos(ang), node.zMeters)
              if (s == 0) uPath.moveTo(p.sx, p.sy) else uPath.lineTo(p.sx, p.sy)
            }
            drawPath(uPath, color = accent.copy(alpha = 0.38f), style = Stroke(1.2f))
          }

          // Camera/Compass Bearing Ray vector for active phone nodes
          val bearing = node.bearingDeg
          if (bearing != null) {
            val rad = bearing * (PI / 180.0)
            val tip = proj(node.xMeters + 4.8 * sin(rad), node.yMeters + 4.8 * cos(rad), node.zMeters)
            drawLine(
              color = accent.copy(alpha = 0.85f),
              start = Offset(top.sx, top.sy),
              end = Offset(tip.sx, tip.sy),
              strokeWidth = 2.2f,
            )
          }

          // Draw custom vector icon per device type + register tap target for inspection!
          val nodePos = Offset(top.sx, top.sy)
          if (selectedId == node.id) {
            drawCircle(SolomonPrimeTokens.Cyan, radius = 18f, center = nodePos, style = Stroke(2.2f))
          }
          drawCustomDeviceIcon(
            type = node.iconType,
            center = nodePos,
            radius = (10.5f * top.scale).coerceIn(7f, 15f),
            color = accent,
          )
          lastHitTargets.add(
            Triple(
              node.id,
              nodePos,
              String.format(
                Locale.US,
                "%s [%s] · XYZ=(%.1f, %.1f, %.1fm) · %s",
                node.label,
                node.iconType.shortLabel,
                node.xMeters,
                node.yMeters,
                node.zMeters,
                if (node.isCalibratedCoordinate) "CALIBRATED" else "UNLOCATED RF RING",
              ),
            ),
          )
        }
      }

      // Corner HUD Overlays
      Text(
        text = if (freeOrbit) "ORBIT+PINCH ZOOM · TAP TO INSPECT" else "H:YAW · V:SCROLL · TAP NODE/WALL",
        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        style = mobileCaption2,
        color = if (freeOrbit) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
      )
      Text(
        text = "WALLS:${wireframeWalls.size} · OBJ:${reconstructedObjects.size} · MOT:${controllerMotionTracks.size + (sonarFrame?.mtiTargets?.size ?: 0)} · RING:$perimeterCount",
        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        style = SolomonPrimeTokens.TabularReadoutStyle,
        color = SolomonPrimeTokens.Cyan,
      )
      Text(
        text = if (triEstimate != null) "TRIANGULATED" else "SCALE:${scaleLabel} (${String.format(Locale.US, "%.0fm", maxCoordExtent * 2)})",
        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
        style = mobileCaption2,
        color = if (triEstimate != null) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
      )
    }

    // Compact Live Sonar Range-Echo Oscilloscope Bar (0.5m - 8.0m matched-filter + MTI delta)
    if (sonarVisionEnabled) {
      val bins = sonarFrame?.rangeBins.orEmpty()
      val mtiBins = sonarFrame?.mtiDeltaBins.orEmpty()
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MAP_SHARP_SHAPE,
        color = SolomonPrimeTokens.ObsidianPure,
        border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
      ) {
        if (bins.isEmpty()) {
          Text(
            text = "SONAR OSCILLOSCOPE STANDBY (0.5m–8.0m) · TAP SONAR PING OR AUTO SWEEP",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = mobileCaption2,
            color = SolomonPrimeTokens.TextSecondary,
          )
        } else {
          Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
              Text(
                text = "FMCW ECHO [${sonarFrame?.band?.shortTag ?: "SONAR"}] · ${sonarFrame?.echoes?.size ?: 0} PEAK(S)",
                style = mobileCaption2,
                color = SolomonPrimeTokens.Cyan,
              )
              Text(
                text = "0.5m ──── 4.2m ──── 8.0m",
                style = mobileCaption2,
                color = SolomonPrimeTokens.TextSecondary,
              )
            }
            Canvas(modifier = Modifier.fillMaxWidth().height(34.dp)) {
              val n = bins.size
              if (n >= 2) {
                val dx = size.width / (n - 1).toFloat()
                val echoPath = Path()
                bins.forEachIndexed { idx, v ->
                  val px = idx * dx
                  val py = size.height - (v.coerceIn(0f, 1f) * (size.height - 4f)) - 2f
                  if (idx == 0) echoPath.moveTo(px, py) else echoPath.lineTo(px, py)
                }
                drawPath(echoPath, color = SolomonPrimeTokens.Cyan, style = Stroke(1.8f))

                if (mtiBins.size == n) {
                  val mtiPath = Path()
                  mtiBins.forEachIndexed { idx, v ->
                    val px = idx * dx
                    val py = size.height - (v.coerceIn(0f, 1f) * (size.height - 4f)) - 2f
                    if (idx == 0) mtiPath.moveTo(px, py) else mtiPath.lineTo(px, py)
                  }
                  drawPath(mtiPath, color = SolomonPrimeTokens.StatusWarn, style = Stroke(1.4f))
                }
              }
            }
          }
        }
      }
    }

    // Selected Wall / Node Tactical Inspector Readout (appears on tap!)
    if (!selectedInspection.isNullOrBlank()) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MAP_SHARP_SHAPE,
        color = SolomonPrimeTokens.SlateGlass,
        border = BorderStroke(1.dp, SolomonPrimeTokens.Cyan),
      ) {
        Text(
          text = "INSPECT // $selectedInspection",
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
          style = SolomonPrimeTokens.TabularReadoutStyle,
          color = SolomonPrimeTokens.Cyan,
        )
      }
    }

    // 4-D Timeline Scrubber (X, Y, Z, T replay across recorded wall & environment scans)
    if (wireframeWalls.isNotEmpty()) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = if (timeFraction >= 0.99f) "4D T:LIVE" else String.format(Locale.US, "4D T:%d%%", (timeFraction * 100).toInt()),
          style = SolomonPrimeTokens.TabularReadoutStyle,
          color = SolomonPrimeTokens.StatusMint,
        )
        Slider(
          value = timeFraction,
          onValueChange = onTimeFractionChange,
          valueRange = 0f..1f,
          modifier = Modifier.weight(1f),
          colors = SliderDefaults.colors(
            thumbColor = SolomonPrimeTokens.Cyan,
            activeTrackColor = SolomonPrimeTokens.Cyan,
            inactiveTrackColor = SolomonPrimeTokens.SteelHairline,
          ),
        )
      }
    }

    // Custom Device Icon Legend
    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      listOf(
        DeviceIconType.PHONE_NODE,
        DeviceIconType.BIOMETRIC_RING,
        DeviceIconType.WIFI_ROUTER,
        DeviceIconType.TV_DISPLAY,
        DeviceIconType.AUDIO_SPEAKER,
        DeviceIconType.IOT_BEACON,
        DeviceIconType.MANUAL_ANCHOR,
      ).forEach { iconType ->
        val c = Color(Spatial3DMath.colorForIconType(iconType))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          Canvas(modifier = Modifier.size(14.dp)) {
            drawCustomDeviceIcon(iconType, center = Offset(size.width / 2f, size.height / 2f), radius = 5.5f, color = c)
          }
          Text(text = iconType.shortLabel, style = mobileCaption2, color = SolomonPrimeTokens.TextSecondary)
        }
      }
    }
  }
}

@Composable
private fun MapControlChip(label: String, onClick: () -> Unit) {
  Surface(
    modifier = Modifier.clickable(onClick = onClick),
    shape = MAP_SHARP_SHAPE,
    color = SolomonPrimeTokens.SlateGlass,
    border = BorderStroke(1.dp, SolomonPrimeTokens.SteelHairline),
  ) {
    Text(
      text = label,
      modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
      style = mobileCaption2,
      color = SolomonPrimeTokens.Cyan,
    )
  }
}

/** Draws crisp @tactical_cyan_hud geometric vector icons tailored to each device class. */
private fun DrawScope.drawCustomDeviceIcon(
  type: DeviceIconType,
  center: Offset,
  radius: Float,
  color: Color,
) {
  val bg = Color(0xE6060B12)
  val stroke = Stroke(width = (radius * 0.16f).coerceIn(1.3f, 2.4f))

  when (type) {
    DeviceIconType.PHONE_NODE -> {
      val w = radius * 1.15f
      val h = radius * 1.85f
      drawRoundRect(bg, Offset(center.x - w / 2f, center.y - h / 2f), Size(w, h), CornerRadius(2.5f, 2.5f))
      drawRoundRect(color, Offset(center.x - w / 2f, center.y - h / 2f), Size(w, h), CornerRadius(2.5f, 2.5f), style = stroke)
      // Top earpiece notch + bottom home indicator
      drawLine(color, Offset(center.x - w * 0.22f, center.y - h * 0.34f), Offset(center.x + w * 0.22f, center.y - h * 0.34f), 1.6f)
      drawCircle(color, radius = radius * 0.15f, center = Offset(center.x, center.y + h * 0.32f))
    }

    DeviceIconType.BIOMETRIC_RING -> {
      drawCircle(bg, radius * 0.95f, center)
      drawCircle(color, radius * 0.92f, center, style = stroke)
      drawCircle(color.copy(alpha = 0.7f), radius * 0.52f, center, style = stroke)
      // Sensor node dot on ring crown
      drawCircle(Color(0xFF00E5FF), radius * 0.22f, Offset(center.x, center.y - radius * 0.72f))
    }

    DeviceIconType.WIFI_ROUTER -> {
      // Diamond node + twin RF arcs
      val diamond = Path().apply {
        moveTo(center.x, center.y - radius * 0.8f)
        lineTo(center.x + radius * 0.8f, center.y)
        lineTo(center.x, center.y + radius * 0.8f)
        lineTo(center.x - radius * 0.8f, center.y)
        close()
      }
      drawPath(diamond, bg)
      drawPath(diamond, color, style = stroke)
      drawArc(color, -140f, 100f, false, Offset(center.x - radius * 1.1f, center.y - radius * 1.35f), Size(radius * 2.2f, radius * 1.6f), style = stroke)
    }

    DeviceIconType.TV_DISPLAY -> {
      val w = radius * 2.1f
      val h = radius * 1.25f
      drawRect(bg, Offset(center.x - w / 2f, center.y - h * 0.65f), Size(w, h))
      drawRect(color, Offset(center.x - w / 2f, center.y - h * 0.65f), Size(w, h), style = stroke)
      // Stand stem & base
      drawLine(color, Offset(center.x, center.y + h * 0.35f), Offset(center.x, center.y + h * 0.72f), 1.8f)
      drawLine(color, Offset(center.x - w * 0.32f, center.y + h * 0.72f), Offset(center.x + w * 0.32f, center.y + h * 0.72f), 1.8f)
    }

    DeviceIconType.AUDIO_SPEAKER -> {
      // Trapezoid speaker + sound wave arc
      val cone = Path().apply {
        moveTo(center.x - radius * 0.75f, center.y - radius * 0.35f)
        lineTo(center.x - radius * 0.25f, center.y - radius * 0.35f)
        lineTo(center.x + radius * 0.25f, center.y - radius * 0.85f)
        lineTo(center.x + radius * 0.25f, center.y + radius * 0.85f)
        lineTo(center.x - radius * 0.25f, center.y + radius * 0.35f)
        lineTo(center.x - radius * 0.75f, center.y + radius * 0.35f)
        close()
      }
      drawPath(cone, bg)
      drawPath(cone, color, style = stroke)
      drawArc(color, -45f, 90f, false, Offset(center.x + radius * 0.05f, center.y - radius * 0.65f), Size(radius * 0.9f, radius * 1.3f), style = stroke)
    }

    DeviceIconType.CONTROLLER_SERVER -> {
      val w = radius * 1.6f
      val h = radius * 1.7f
      drawRect(bg, Offset(center.x - w / 2f, center.y - h / 2f), Size(w, h))
      drawRect(color, Offset(center.x - w / 2f, center.y - h / 2f), Size(w, h), style = stroke)
      drawLine(color, Offset(center.x - w / 2f, center.y - h * 0.16f), Offset(center.x + w / 2f, center.y - h * 0.16f), 1.4f)
      drawLine(color, Offset(center.x - w / 2f, center.y + h * 0.18f), Offset(center.x + w / 2f, center.y + h * 0.18f), 1.4f)
    }

    DeviceIconType.IOT_BEACON -> {
      val hex = Path().apply {
        for (i in 0 until 6) {
          val a = (PI / 3.0) * i - PI / 6.0
          val px = center.x + (radius * 0.9f * cos(a)).toFloat()
          val py = center.y + (radius * 0.9f * sin(a)).toFloat()
          if (i == 0) moveTo(px, py) else lineTo(px, py)
        }
        close()
      }
      drawPath(hex, bg)
      drawPath(hex, color, style = stroke)
      drawCircle(color, radius * 0.24f, center)
    }

    DeviceIconType.MANUAL_ANCHOR -> {
      val d = Path().apply {
        moveTo(center.x, center.y - radius)
        lineTo(center.x + radius, center.y)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - radius, center.y)
        close()
      }
      drawPath(d, bg)
      drawPath(d, color, style = stroke)
      drawLine(color, Offset(center.x - radius * 1.25f, center.y), Offset(center.x + radius * 1.25f, center.y), 1.4f)
      drawLine(color, Offset(center.x, center.y - radius * 1.25f), Offset(center.x, center.y + radius * 1.25f), 1.4f)
    }

    DeviceIconType.TRIANGULATED_TARGET -> {
      drawCircle(bg, radius * 1.05f, center)
      drawCircle(color, radius * 1.05f, center, style = stroke)
      drawCircle(color, radius * 0.45f, center)
      drawLine(color, Offset(center.x - radius * 1.4f, center.y), Offset(center.x + radius * 1.4f, center.y), 1.6f)
      drawLine(color, Offset(center.x, center.y - radius * 1.4f), Offset(center.x, center.y + radius * 1.4f), 1.6f)
    }
  }
}
