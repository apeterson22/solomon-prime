package com.solomonprime.edge.s6

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeS6BleAndContactTest {
    @Test
    fun contactSuggestionsAreNotPresentedAsConfirmedAliases() {
        assertEquals("UNCONFIRMED SUGGESTION: Alex Rivera", EdgeBleMetadataMapper.contactDisplayLabel("Alex Rivera", "METADATA_TOKEN(alex)"))
        assertEquals("CONFIRMED ALIAS: Alex Rivera", EdgeBleMetadataMapper.contactDisplayLabel("Alex Rivera", "LOCAL_ALIAS"))
        assertEquals("UNMAPPED", EdgeBleMetadataMapper.contactDisplayLabel(null, "UNMAPPED"))
    }

    @Test
    fun decodesAllBleVendorsServicesAndMapsContactsWithoutGenericFalsePositives() {
        assertEquals("Samsung", EdgeBleMetadataMapper.companyName(0x0075))
        assertEquals("Apple", EdgeBleMetadataMapper.companyName(0x004C))
        assertEquals("Heart Rate", EdgeBleMetadataMapper.decodeService("0000180d-0000-1000-8000-00805f9b34fb"))
        assertEquals(
            "WEARABLE / BIOMETRIC",
            EdgeBleMetadataMapper.inferCategory("RWFIT-Ring", null, listOf("Heart Rate"), connectable = true),
        )

        val contacts = listOf("Alex Rivera", "Sarah Connor", "Galaxy Store")
        val (hit, reason) = EdgeBleMetadataMapper.matchContact(
            address = "AA:BB:CC:DD:EE:01",
            deviceName = "Alex's Flip5",
            aliases = emptyMap(),
            contacts = contacts,
        )
        assertEquals("Alex Rivera", hit)
        assertTrue(reason.startsWith("METADATA_TOKEN"))

        val (noHit, noReason) = EdgeBleMetadataMapper.matchContact(
            address = "AA:BB:CC:DD:EE:02",
            deviceName = "Galaxy Buds Pro",
            aliases = emptyMap(),
            contacts = contacts,
        )
        assertNull(noHit)
        assertEquals("GENERIC_HARDWARE_NAME", noReason)

        val (aliasHit, aliasReason) = EdgeBleMetadataMapper.matchContact(
            address = "AA:BB:CC:DD:EE:02",
            deviceName = "UNNAMED BLE",
            aliases = mapOf("AA:BB:CC:DD:EE:02" to "Sarah Connor"),
            contacts = contacts,
        )
        assertEquals("Sarah Connor", aliasHit)
        assertEquals("LOCAL_ALIAS", aliasReason)

        assertEquals(78, EdgeBleMetadataMapper.parseHeartRateBpm(byteArrayOf(0x00, 78)))
        assertTrue(EdgeBleMetadataMapper.isHttpRestControllerPort(443, true))
        assertTrue(EdgeBleMetadataMapper.isHttpRestControllerPort(8765, false))
        assertFalse(EdgeBleMetadataMapper.isHttpRestControllerPort(18789, true))
    }
}
