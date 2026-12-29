package com.solomonprime.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import com.solomonprime.android.tricorder.LocalPositionResult
import com.solomonprime.android.tricorder.ManualReference
import com.solomonprime.android.tricorder.MultiModalTriangulationEngine
import com.solomonprime.android.tricorder.TricorderLiveTelemetry
import java.util.Locale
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
) {
  var yawDeg by remember { mutableFloatStateOf(32f) }
  var pitchDeg by remember { mutableFloatStateOf(38f) }
  var zoom by remember { mutableFloatStateOf(1.0f) }
  var freeOrbit by remember { mutableStateOf(false) }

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
  val nodes = Spatial3DMath.buildMapNodes(telemetry, savedAnchors, connectedPeers, triEstimate)
  val perimeterCount = nodes.count { !it.isCalibratedCoordinate }

  Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    // Interactive 3-D Canvas Header + Controls
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = String.format(Locale.US, "3D TACTICAL MAP · YAW %.0f° · TILT %.0f° · %.1fx", yawDeg, pitchDeg, zoom),
        style = SolomonPrimeTokens.TabularReadoutStyle,
        color = SolomonPrimeTokens.Cyan,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        MapControlChip("-") { zoom = (zoom - 0.2f).coerceIn(0.6f, 2.2f) }
        MapControlChip("+") { zoom = (zoom + 0.2f).coerceIn(0.6f, 2.2f) }
        MapControlChip(if (pitchDeg > 72f) "3D" else "TOP") {
          pitchDeg = if (pitchDeg > 72f) 38f else 82f
        }
        MapControlChip(if (freeOrbit) "SCROLL" else "ORBIT") {
          freeOrbit = !freeOrbit
        }
        MapControlChip("RST") {
          yawDeg = 32f
          pitchDeg = 38f
          zoom = 1.0f
          freeOrbit = false
        }
      }
    }

    // Interactive 3-D Canvas (horizontal drag always spins yaw; vertical drag scrolls page unless ORBIT mode is active)
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .height(240.dp)
          .background(SolomonPrimeTokens.ObsidianPure, MAP_SHARP_SHAPE)
          .border(
            1.dp,
            if (freeOrbit) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.CyanHairline,
            MAP_SHARP_SHAPE,
          )
          .pointerInput(freeOrbit) {
            if (freeOrbit) {
              detectDragGestures { change, dragAmount ->
                change.consume()
                yawDeg = ((yawDeg + dragAmount.x * 0.45f) % 360f + 360f) % 360f
                pitchDeg = (pitchDeg + dragAmount.y * 0.35f).coerceIn(16f, 84f)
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
        val cx = size.width / 2f
        val cy = size.height * 0.56f
        val ppm = (size.minDimension / 17.5f)
        val gridHalf = 6

        fun proj(x: Double, y: Double, z: Double): Projected3DPoint =
          Spatial3DMath.project3D(x, y, z, yawDeg, pitchDeg, zoom, cx, cy, ppm)

        // 1. 3-D Floor Grid (-6m .. +6m, step 2m)
        val gridColor = SolomonPrimeTokens.SteelBlue.copy(alpha = 0.28f)
        for (i in -gridHalf..gridHalf step 2) {
          val a = proj(i.toDouble(), -gridHalf.toDouble(), 0.0)
          val b = proj(i.toDouble(), gridHalf.toDouble(), 0.0)
          drawLine(gridColor, Offset(a.sx, a.sy), Offset(b.sx, b.sy), strokeWidth = 1f)

          val c = proj(-gridHalf.toDouble(), i.toDouble(), 0.0)
          val d = proj(gridHalf.toDouble(), i.toDouble(), 0.0)
          drawLine(gridColor, Offset(c.sx, c.sy), Offset(d.sx, d.sy), strokeWidth = 1f)
        }

        // 2. Concentric 3-D Range Rings (2m, 4m, 6m solid + 7.4m dashed UNLOCATED SIGNAL RING)
        val ringSteps = 48
        for ((r, isOuter) in listOf(2.0 to false, 4.0 to false, 6.0 to false, 7.4 to true)) {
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

          // Draw custom vector icon per device type!
          drawCustomDeviceIcon(
            type = node.iconType,
            center = Offset(top.sx, top.sy),
            radius = (10.5f * top.scale).coerceIn(7f, 15f),
            color = accent,
          )
        }
      }

      // Corner HUD Overlays
      Text(
        text = if (freeOrbit) "ORBIT LOCKED (YAW+TILT) · N↑ +Z(MINT)" else "SWIPE H:YAW · V:SCROLL · N↑ +Z(MINT)",
        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        style = mobileCaption2,
        color = if (freeOrbit) SolomonPrimeTokens.Cyan else SolomonPrimeTokens.TextSecondary,
      )
      Text(
        text = "ANCHORS:${savedAnchors.size} · PEERS:${connectedPeers.size} · RING:$perimeterCount",
        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        style = SolomonPrimeTokens.TabularReadoutStyle,
        color = SolomonPrimeTokens.Cyan,
      )
      Text(
        text = if (triEstimate != null) "TRIANGULATED (UNVERIFIED)" else "OUTER DASHED RING = UNLOCATED SIGNALS",
        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
        style = mobileCaption2,
        color = if (triEstimate != null) SolomonPrimeTokens.StatusMint else SolomonPrimeTokens.StatusWarn,
      )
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
