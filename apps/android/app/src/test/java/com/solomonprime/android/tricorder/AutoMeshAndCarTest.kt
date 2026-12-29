package com.solomonprime.android.tricorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutoMeshAndCarTest {

  @Test
  fun lanMeshEnvelopeRoundTripsAndRejectsForeignMagic() {
    val pkt =
      PeerMeshTelemetryPacket(
        nodeLabel = "Galaxy S6 Edge",
        model = "SM-G920T",
        timestampMs = 1_798_560_000_000L,
        azimuthDeg = 142.5f,
        emfUt = 47.2f,
        batteryPct = 95,
      )
    val encoded = BluetoothPeerMesh.encodeLanEnvelope("SM-G920T-1234", pkt)
    val decoded = BluetoothPeerMesh.decodeLanEnvelope(encoded)
    assertNotNull(decoded)
    assertEquals("SM-G920T-1234", decoded!!.nodeId)
    assertEquals("Galaxy S6 Edge", decoded.packet.nodeLabel)
    assertEquals(95, decoded.packet.batteryPct)

    // Foreign / malformed UDP payloads must be ignored cleanly
    assertNull(BluetoothPeerMesh.decodeLanEnvelope("""{"magic":"OTHER_APP","nodeId":"x","packet":{}}"""))
    assertNull(BluetoothPeerMesh.decodeLanEnvelope("not-json"))
  }

  @Test
  fun phonePeerHeuristicPrioritizesPhonesOverCarAudio() {
    assertTrue(BluetoothPeerMesh.isLikelyPhonePeer("Aaron's Z Flip5"))
    assertTrue(BluetoothPeerMesh.isLikelyPhonePeer("Galaxy S6"))
    assertTrue(BluetoothPeerMesh.isLikelyPhonePeer("ASUS_Z01RD"))
    assertTrue(BluetoothPeerMesh.isLikelyPhonePeer("SolomonPrime Edge"))
    assertFalse(BluetoothPeerMesh.isLikelyPhonePeer("Uconnect"))
    assertFalse(BluetoothPeerMesh.isLikelyPhonePeer("Living Room Atmos"))
  }

  @Test
  fun manifestAndResourcesDeclareAndroidAutoCarAppService() {
    val manifest = File("src/main/AndroidManifest.xml").readText()
    assertTrue(manifest.contains("com.google.android.gms.car.application"))
    assertTrue(manifest.contains("@xml/automotive_app_desc"))
    assertTrue(manifest.contains("androidx.car.app.minCarApiLevel"))
    assertTrue(manifest.contains(".auto.SolomonPrimeCarAppService"))
    assertTrue(manifest.contains("androidx.car.app.CarAppService"))
    assertTrue(manifest.contains("androidx.car.app.category.IOT"))

    val desc = File("src/main/res/xml/automotive_app_desc.xml").readText()
    assertTrue(desc.contains("""<uses name="template" />"""))
  }
}
