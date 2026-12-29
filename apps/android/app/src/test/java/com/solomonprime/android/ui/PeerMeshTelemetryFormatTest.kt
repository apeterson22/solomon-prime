package com.solomonprime.android.ui

import com.solomonprime.android.tricorder.PeerMeshTelemetryPacket
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerMeshTelemetryFormatTest {
  @Test
  fun formatsPeerTelemetryLineWithoutThrowingOnTrailingPercentSign() {
    val pkt =
      PeerMeshTelemetryPacket(
        nodeLabel = "Node-100%",
        model = "TestPhone",
        timestampMs = 1_700_000_000_000L,
        azimuthDeg = 142.4f,
        cameraFacing = "REAR",
        opticalWavelengthNm = 520f,
        acousticPeakHz = 1000f,
        acousticWavelengthM = 0.34f,
        emfUt = 46.8f,
        batteryPct = 97,
      )
    val line = formatPeerMeshTelemetryLine(pkt)
    assertTrue(line.contains("AZ 142° (REAR)"))
    assertTrue(line.contains("EMF 46.8μT"))
    assertTrue(line.contains("BAT 97%"))
  }
}
