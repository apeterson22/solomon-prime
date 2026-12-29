package com.solomonprime.android.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerOtaUpdaterTest {
  private val validSha = "a".repeat(64)

  @Test
  fun detectsNewerVersionCodeAndValidatesSha256() {
    val raw = """
      {
        "ok": true,
        "published_count": 2,
        "flavors": {
          "standardRemote": {
            "flavor": "standardRemote",
            "filename": "solomonprime-standardRemote.apk",
            "version_name": "2026.12.29",
            "version_code": 202612291,
            "git_sha": "1e8f427ff",
            "sha256": "$validSha",
            "size_bytes": 34603008,
            "download_path": "/api/v1/mobile/ota/download/standardRemote"
          }
        }
      }
    """.trimIndent()

    val res = ControllerOtaUpdater.parseManifestForFlavor(
      rawJson = raw,
      flavor = "standardRemote",
      installedVersionCode = 202612280,
      installedVersionName = "2026.12.28",
    )
    assertTrue(res.ok)
    assertTrue(res.updateAvailable)
    assertNotNull(res.remoteEntry)
    assertEquals(202612291, res.remoteEntry?.versionCode)

    val upToDate = ControllerOtaUpdater.parseManifestForFlavor(
      rawJson = raw,
      flavor = "standardRemote",
      installedVersionCode = 202612291,
      installedVersionName = "2026.12.29",
    )
    assertTrue(upToDate.ok)
    assertFalse(upToDate.updateAvailable)
  }

  @Test
  fun rejectsCorruptSha256AndBlocksPublicCleartextHttp() {
    val badShaJson = """
      {
        "ok": true,
        "flavors": {
          "rootedEdge": {
            "version_name": "2026.12.29",
            "version_code": 202612291,
            "sha256": "not-a-sha256"
          }
        }
      }
    """.trimIndent()
    val res = ControllerOtaUpdater.parseManifestForFlavor(
      rawJson = badShaJson,
      flavor = "rootedEdge",
      installedVersionCode = 1,
      installedVersionName = "1.0",
    )
    assertFalse(res.ok)

    // Public HTTP must always be rejected even when debug loopback/LAN cleartext is allowed
    assertNull(ControllerOtaUpdater.validateControllerOtaBaseUrl("http://198.51.100.10:8765", allowLoopbackCleartext = true))
    // Release mode rejects private LAN HTTP and requires HTTPS
    assertNull(ControllerOtaUpdater.validateControllerOtaBaseUrl("http://172.16.0.10:8765", allowLoopbackCleartext = false))
    assertEquals(
      "https://example.ts.net",
      ControllerOtaUpdater.validateControllerOtaBaseUrl("https://example.ts.net/", allowLoopbackCleartext = false),
    )
  }
}
