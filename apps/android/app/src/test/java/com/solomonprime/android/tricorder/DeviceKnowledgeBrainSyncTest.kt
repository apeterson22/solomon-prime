package com.solomonprime.android.tricorder

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceKnowledgeBrainSyncTest {
  @Test
  fun derivesDeterministicIdAndHashesRawFingerprint() {
    val id1 = DeviceKnowledgeBrainFormatter.deriveCanonicalDeviceId(
      rawFingerprint = "ble:sample-ring-01",
      deviceType = "BIOMETRIC_RING",
      displayName = "Smart Ring",
      transport = "ble",
    )
    val id2 = DeviceKnowledgeBrainFormatter.deriveCanonicalDeviceId(
      rawFingerprint = "BLE:SAMPLE-RING-01",
      deviceType = "BIOMETRIC_RING",
      displayName = "Different Label",
      transport = "ble",
    )
    assertEquals(id1, id2)
    assertTrue(id1.startsWith("dev-"))
    val fpHash = DeviceKnowledgeBrainFormatter.hashFingerprint("ble:sample-ring-01")
    assertEquals(24, fpHash.length)
    assertFalse(fpHash.contains("sample-ring"))
  }

  @Test
  fun preservesDiscovererAndBuildsVectorSearchKeywordsAndPayload() {
    var backingJson: String? = null
    val store = DeviceKnowledgeBrainStore(
      read = { backingJson },
      write = {
        backingJson = it
        true
      },
    )

    val first = store.upsertLocal(
      DeviceTagDraft(
        displayName = "Living Room Smart TV",
        deviceType = "TV_DISPLAY",
        transport = "wifi",
        rawFingerprint = "tv-living-room-001",
        locationLabel = "Living Room",
        floorOrZone = "Main Floor",
        discoveredBy = "mobile-node-alpha",
        taggedBy = "operator-a",
        tagsCsv = "media,roku",
        rssiDbm = -52,
        frequencyMhz = 5180,
        channel = 36,
        band = "5GHz",
        positionVerified = true, // Must be forced false because no 3D coordinates!
      ),
      nowMs = 1_000_000L,
    )
    assertEquals("mobile-node-alpha", first.discoveredBy)
    assertEquals("operator-a", first.taggedBy)
    assertEquals("Living Room", first.locationLabel)
    assertFalse("Unlocated signal without 3D coords must remain unverified", first.positionVerified)
    assertTrue(first.searchKeywords.contains("location:living-room"))
    assertTrue(first.searchKeywords.contains("discovered-by:mobile-node-alpha"))
    assertTrue(first.searchKeywords.contains("tagged-by:operator-a"))
    assertTrue(first.searchKeywords.contains("television"))

    // Re-tag by a different operator & phone: original discoveredBy MUST be preserved!
    val second = store.upsertLocal(
      DeviceTagDraft(
        displayName = "Living Room Smart TV",
        deviceType = "TV_DISPLAY",
        transport = "wifi",
        rawFingerprint = "tv-living-room-001",
        locationLabel = "Media Wall",
        discoveredBy = "mobile-node-beta",
        taggedBy = "operator-b",
        xMeters = 3.2,
        yMeters = 1.4,
        zMeters = 1.1,
        uncertaintyMeters = 0.3,
        positionProvenance = "calibrated_3d",
        positionVerified = true,
      ),
      nowMs = 2_000_000L,
    )
    assertEquals(first.deviceId, second.deviceId)
    assertEquals("mobile-node-alpha", second.discoveredBy)
    assertEquals("mobile-node-beta", second.lastSeenBy)
    assertEquals("operator-b", second.taggedBy)
    assertEquals(2, second.sightingCount)
    assertTrue(second.positionVerified)

    val payload = DeviceKnowledgeBrainFormatter.toControllerPayloadJson(second).toString()
    assertTrue(payload.contains("\"discovered_by\":\"mobile-node-alpha\""))
    assertTrue(payload.contains("\"tagged_by\":\"operator-b\""))
    assertTrue(payload.contains("\"location_label\":\"Media Wall\""))

    // Offline saveAndSync keeps record queued without crashing
    val offlineResult = runBlocking {
      store.saveAndSync(
        DeviceTagDraft(
          displayName = "Office Ring",
          deviceType = "BIOMETRIC_RING",
          transport = "ble",
          locationLabel = "Office",
          discoveredBy = "mobile-node-alpha",
          taggedBy = "operator-a",
        ),
        controllerBaseUrl = null,
        bearerToken = null,
      )
    }
    assertEquals(KnowledgeSyncState.PENDING_SYNC, offlineResult.syncState)
    assertEquals(1, store.searchLocal("wearable office operator-a").size)
  }
}
