package com.solomonprime.android

import com.solomonprime.android.edge.AllowlistedRootAction
import com.solomonprime.android.edge.RemoteEndpointValidator
import com.solomonprime.android.edge.RootedEdgeController
import com.solomonprime.android.tricorder.DeviceHardwareCapabilities
import com.solomonprime.android.tricorder.EmSpectrumEngine
import com.solomonprime.android.tricorder.ExternalProbeKind
import com.solomonprime.android.tricorder.ExternalRfProbeState
import com.solomonprime.android.tricorder.WifiThrottleState
import com.solomonprime.android.ui.SolomonPrimeTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class TricorderAndEdgePolicyTest {

  @Test
  fun dynamicHardwareCapabilitiesDegradeGracefullyWhenPeripheralsAbsent() {
    val minimal = DeviceHardwareCapabilities()
    assertTrue(minimal.availableFeatureTags().isEmpty())
    assertFalse(minimal.hasIrBlaster)
    assertFalse(minimal.hasBarometer)
    assertFalse(minimal.hasHeartRate)

    // Missing IR blaster fails closed with IllegalArgumentException (never crashes NPE)
    try {
      EmSpectrumEngine.validateIrTransmission(
        hasVerifiedEmitter = minimal.hasIrBlaster,
        adminApprovalId = "appr-1",
        reviewNote = "Test IR",
        carrierFreqHz = 38_000,
        patternMicros = intArrayOf(9000, 4500),
      )
      fail("Expected unverified IR emitter to be rejected")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message!!.contains("unavailable"))
    }
  }

  @Test
  fun emSpectrumFftAndPassiveWifiThrottlingWorkAccurately() {
    // Pure sine wave at bin 4 of 32-sample window should produce clear FFT peak at index 4
    val signal = FloatArray(32) { i -> sin(2.0 * PI * 4.0 * i / 32.0).toFloat() }
    val fft = EmSpectrumEngine.computeNormalizedFft(signal)
    assertEquals(16, fft.size)
    val peakIdx = fft.indices.maxByOrNull { fft[it] } ?: -1
    assertEquals(4, peakIdx)

    // IEEE 802.11 channel mapping + encryption parsing
    assertEquals(6, EmSpectrumEngine.frequencyMhzToWifiChannel(2437))
    assertEquals(36, EmSpectrumEngine.frequencyMhzToWifiChannel(5180))
    assertEquals("WPA3", EmSpectrumEngine.parseWifiEncryption("[WPA2-PSK-CCMP][SAE-CCMP]"))
    assertEquals("OWE", EmSpectrumEngine.parseWifiEncryption("[OWE-CCMP][ESS]"))
    assertEquals("OPEN", EmSpectrumEngine.parseWifiEncryption("[ESS]"))

    // Android 10+ passive Wi-Fi throttling (4 scans in 2 minutes -> THROTTLED_PASSIVE_ONLY)
    val now = 200_000L
    val recent = listOf(100_000L, 120_000L, 150_000L, 180_000L)
    val (throttledState, waitSec) = EmSpectrumEngine.evaluateWifiThrottle(
      recentScanTimestampsMs = recent,
      nowMs = now,
      hasPermission = true,
    )
    assertEquals(WifiThrottleState.THROTTLED_PASSIVE_ONLY, throttledState)
    assertTrue(waitSec in 15..25)

    // External RF probe default is honest standby (never fakes live RF data)
    val probe = ExternalRfProbeState()
    assertEquals(ExternalProbeKind.NONE, probe.kind)
    assertFalse(probe.connected)
    assertTrue(probe.spectrumBinsDbm.isEmpty())
  }

  @Test
  fun colorTokensMatchSolomonPrimeTacticalCyanHudWithoutLegacyHexLeakage() {
    assertEquals("#060B12", SolomonPrimeTokens.HEX_OBSIDIAN)
    assertEquals("#0D1924", SolomonPrimeTokens.HEX_SLATE_GLASS)
    assertEquals("#00E5FF", SolomonPrimeTokens.HEX_CYAN)
    assertEquals("#5B738C", SolomonPrimeTokens.HEX_STEEL_BLUE)
    assertEquals("#5CC896", SolomonPrimeTokens.HEX_STATUS_MINT)
    assertEquals("#FFB020", SolomonPrimeTokens.HEX_STATUS_WARN)
    assertEquals("#FF3B5C", SolomonPrimeTokens.HEX_STATUS_ERROR)
  }

  @Test
  fun tailscaleHttpsValidationRejectsArbitraryCleartextInReleaseMode() {
    val ts = RemoteEndpointValidator.validate("https://example-node.tailnet-demo.ts.net", allowLoopbackCleartext = false)
    assertTrue(ts.valid)
    assertEquals("tailscale_serve_https", ts.transportKind)

    val lanHttps = RemoteEndpointValidator.validate("https://solomon.lan.example:8443", allowLoopbackCleartext = false)
    assertTrue(lanHttps.valid)
    assertEquals("lan_or_custom_https_mtls", lanHttps.transportKind)

    val clearRemote = RemoteEndpointValidator.validate("http://example-node.tailnet-demo.ts.net", allowLoopbackCleartext = false)
    assertFalse(clearRemote.valid)
    assertTrue(clearRemote.errorReason!!.contains("Cleartext HTTP is rejected"))

    val clearLoopbackRelease = RemoteEndpointValidator.validate("http://127.0.0.1:8765", allowLoopbackCleartext = false)
    assertFalse(clearLoopbackRelease.valid)

    val clearLoopbackDebug = RemoteEndpointValidator.validate("http://127.0.0.1:8765", allowLoopbackCleartext = true)
    assertTrue(clearLoopbackDebug.valid)

    // Private RFC1918 LAN HTTP allowed ONLY in debug homelab builds; strictly rejected in release builds
    val lanHttpRelease = RemoteEndpointValidator.validate("http://192.168.50.10:8765", allowLoopbackCleartext = false)
    assertFalse(lanHttpRelease.valid)

    val lanHttpDebug = RemoteEndpointValidator.validate("http://192.168.50.10:8765", allowLoopbackCleartext = true)
    assertTrue(lanHttpDebug.valid)
    assertEquals("debug_private_lan_http", lanHttpDebug.transportKind)

    // Public cleartext HTTP rejected even in debug mode
    val publicHttpDebug = RemoteEndpointValidator.validate("http://example.org:8765", allowLoopbackCleartext = true)
    assertFalse(publicHttpDebug.valid)
  }

  @Test
  fun libsuAllowlistRejectsArbitraryShellAndHonorsDefaultDisabledFlag() {
    val defaultCtrl = RootedEdgeController(
      rootedProfileEnabled = true,
      backendRootFeaturesEnabled = BuildConfig.EDGE_ROOT_FEATURES_ENABLED_DEFAULT,
    )
    // Default EDGE_ROOT_FEATURES_ENABLED must be false!
    assertFalse(BuildConfig.EDGE_ROOT_FEATURES_ENABLED_DEFAULT)
    val blockedDefault = defaultCtrl.executeAllowlisted(
      action = AllowlistedRootAction.BATTERY_ACC_STATUS,
      adminApprovalId = "appr-1",
      reviewNote = "Check battery limit",
    )
    assertFalse(blockedDefault.ok)
    assertTrue(blockedDefault.errorMessage!!.contains("EDGE_ROOT_FEATURES_DISABLED"))

    // Arbitrary shell command ALWAYS throws SecurityException
    try {
      defaultCtrl.rejectArbitraryCommand("rm -rf /")
      fail("Expected SecurityException for arbitrary shell string")
    } catch (e: SecurityException) {
      assertTrue(e.message!!.contains("ARBITRARY_ROOT_SHELL_FORBIDDEN"))
    }

    // Enabled rooted profile with approval + review note executes allowlisted action cleanly
    var invokedCmd = ""
    val approvedCtrl = RootedEdgeController(
      rootedProfileEnabled = true,
      backendRootFeaturesEnabled = true,
      commandRunner = { cmd ->
        invokedCmd = cmd
        Pair(true, listOf("0"))
      },
    )
    val missingNote = approvedCtrl.executeAllowlisted(AllowlistedRootAction.WIFI_THROTTLE_STATUS, "appr-1", "  ")
    assertFalse(missingNote.ok)
    assertTrue(missingNote.errorMessage!!.contains("REVIEW_NOTE_REQUIRED"))

    val ok = approvedCtrl.executeAllowlisted(AllowlistedRootAction.WIFI_THROTTLE_STATUS, "appr-1", "Check throttle")
    assertTrue(ok.ok)
    assertEquals(AllowlistedRootAction.WIFI_THROTTLE_STATUS.command, invokedCmd)
    assertTrue(RootedEdgeController.isBatteryOverTemp(40.5))
    assertFalse(RootedEdgeController.isBatteryOverTemp(35.0))
  }

  @Test
  fun androidManifestDeclaresAndroid15SafeForegroundServiceTypesAndNoCleartextTsNet() {
    val manifestFile = File("src/main/AndroidManifest.xml")
    val nscFile = File("src/main/res/xml/network_security_config.xml")
    if (manifestFile.isFile) {
      val manifest = manifestFile.readText()
      assertTrue(manifest.contains("FOREGROUND_SERVICE_CONNECTED_DEVICE"))
      assertTrue(manifest.contains("FOREGROUND_SERVICE_LOCATION"))
      assertTrue(manifest.contains("FOREGROUND_SERVICE_MICROPHONE"))
      assertTrue(manifest.contains("FOREGROUND_SERVICE_CAMERA"))
      assertTrue(manifest.contains("connectedDevice|location|microphone|camera"))
      assertFalse(manifest.contains("FOREGROUND_SERVICE_DATA_SYNC"))
    }
    if (nscFile.isFile) {
      val nsc = nscFile.readText()
      assertTrue(nsc.contains("cleartextTrafficPermitted=\"false\""))
      assertFalse(nsc.contains(">ts.net<"))
      assertTrue(nsc.contains("src=\"user\""))
    }
  }

  @Test
  fun voiceWakeDefaultsOffToPreventMicLoopAndBleRingGattParsesSigPayloads() {
    assertEquals(VoiceWakeMode.Off, VoiceWakeMode.fromRawValue(null))
    assertEquals(VoiceWakeMode.Off, VoiceWakeMode.fromRawValue(""))
    assertEquals(VoiceWakeMode.Foreground, VoiceWakeMode.fromRawValue("foreground"))

    // Bluetooth SIG Heart Rate Measurement (0x2A37): 8-bit BPM (flag 0x00) & 16-bit BPM (flag 0x01)
    assertEquals(74, com.solomonprime.android.tricorder.BleRingGattParser.parseHeartRateMeasurement(byteArrayOf(0x00, 74)))
    assertEquals(132, com.solomonprime.android.tricorder.BleRingGattParser.parseHeartRateMeasurement(byteArrayOf(0x01, 132.toByte(), 0x00)))
    assertEquals(86, com.solomonprime.android.tricorder.BleRingGattParser.parseBatteryLevel(byteArrayOf(86)))
  }

  @Test
  fun httpRestControllerEndpointsAvoidSpuriousWebSocket403Upgrades() {
    assertTrue(RemoteEndpointValidator.isLikelyHttpRestController("example-node.tailnet-demo.ts.net", 443, true))
    assertTrue(RemoteEndpointValidator.isLikelyHttpRestController("solomon.lan.example", 8443, true))
    assertTrue(RemoteEndpointValidator.isLikelyHttpRestController("127.0.0.1", 8765, false))
    assertFalse(RemoteEndpointValidator.isLikelyHttpRestController("example-node.tailnet-demo.ts.net", 18789, true))
    assertFalse(RemoteEndpointValidator.isLikelyHttpRestController("", 443, true))
    assertEquals(
      "https://example-node.tailnet-demo.ts.net",
      RemoteEndpointValidator.buildControllerBaseUrl("example-node.tailnet-demo.ts.net", 443, true),
    )
    assertEquals(
      "https://solomon.lan.example:8443",
      RemoteEndpointValidator.buildControllerBaseUrl("solomon.lan.example", 8443, true),
    )
  }

  @Test
  fun universalBleMetadataDecodesVendorsCategoriesAndMapsContactsSafely() {
    val mapper = com.solomonprime.android.tricorder.BleMetadataAndContactMapper
    assertEquals("Samsung", mapper.companyName(0x0075))
    assertEquals("Apple", mapper.companyName(0x004C))
    assertEquals("Heart Rate", mapper.decodeServiceUuid("0000180d-0000-1000-8000-00805f9b34fb"))
    assertEquals(
      "AUDIO / HEADSET",
      mapper.inferDeviceCategory("Alex's Galaxy Buds", "Samsung", listOf("Audio Stream"), isConnectable = true),
    )
    assertEquals(
      "WEARABLE / BIOMETRIC",
      mapper.inferDeviceCategory("RWFIT-Ring", null, listOf("Heart Rate"), isConnectable = true),
    )

    // Metadata-to-contact matching: possessive name matches Contact, generic hardware does NOT false-match
    val contacts = listOf("Alex Rivera", "Sarah Connor", "Galaxy Store")
    val hit = mapper.matchDeviceToContact(
      runtimeAddress = "AA:BB:CC:DD:EE:01",
      deviceName = "Alex's Flip5",
      contactDisplayNames = contacts,
    )
    assertEquals("Alex Rivera", hit.contactName)
    assertTrue(hit.matchReason.startsWith("METADATA_TOKEN"))

    val genericNoMatch = mapper.matchDeviceToContact(
      runtimeAddress = "AA:BB:CC:DD:EE:02",
      deviceName = "Galaxy Buds Pro",
      contactDisplayNames = contacts,
    )
    assertEquals(null, genericNoMatch.contactName)
    assertEquals("GENERIC_HARDWARE_NAME", genericNoMatch.matchReason)

    // Local operator alias overrides metadata lookup cleanly
    val aliasHit = mapper.matchDeviceToContact(
      runtimeAddress = "AA:BB:CC:DD:EE:02",
      deviceName = "UNNAMED BLE",
      localAliases = mapOf("AA:BB:CC:DD:EE:02" to "Sarah Connor"),
      contactDisplayNames = contacts,
    )
    assertEquals("Sarah Connor", aliasHit.contactName)
    assertEquals("LOCAL_ALIAS", aliasHit.matchReason)

    // OpenAI-compatible HTTP chat reply parsing for SolomonPrime mobile chat
    val parsed = com.solomonprime.android.chat.ChatController.parseOpenAiCompletionReply(
      """{"choices":[{"message":{"role":"assistant","content":"SolomonPrime controller online."}}]}""",
    )
    assertEquals("SolomonPrime controller online.", parsed)
  }

  @Test
  fun contactSuggestionsAreNotPresentedAsConfirmedAliases() {
    val mapper = com.solomonprime.android.tricorder.BleMetadataAndContactMapper
    assertEquals("UNCONFIRMED SUGGESTION: Alex Rivera", mapper.contactDisplayLabel("Alex Rivera", "METADATA_TOKEN(alex)"))
    assertEquals("CONFIRMED ALIAS: Alex Rivera", mapper.contactDisplayLabel("Alex Rivera", "LOCAL_ALIAS"))
    assertEquals("UNMAPPED", mapper.contactDisplayLabel(null, "UNMAPPED"))
  }
}
