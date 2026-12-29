import Foundation
import Testing
@testable import SolomonPrime

@Suite struct TricorderBleAndControllerTests {
    @Test func universalBleMetadataDecodesVendorsServicesAndMapsContactsSafely() {
        #expect(BleMetadataAndContactMapper.companyName(for: 0x0075) == "Samsung")
        #expect(BleMetadataAndContactMapper.companyName(for: 0x004C) == "Apple")
        #expect(BleMetadataAndContactMapper.decodeServiceUuid("0000180d-0000-1000-8000-00805f9b34fb") == "Heart Rate")
        #expect(
            BleMetadataAndContactMapper.inferDeviceCategory(
                deviceName: "Alex's AirPods",
                manufacturerName: "Apple",
                serviceLabels: ["Audio Stream"],
                isConnectable: true) == "AUDIO / HEADSET")

        let contacts = ["Alex Rivera", "Sarah Connor", "Galaxy Store"]
        let hit = BleMetadataAndContactMapper.matchDeviceToContact(
            runtimeIdentifier: "AA:BB:CC:DD:EE:01",
            deviceName: "Alex's Watch",
            contactDisplayNames: contacts)
        #expect(hit.contactName == "Alex Rivera")
        #expect(hit.matchReason.hasPrefix("METADATA_TOKEN"))

        let generic = BleMetadataAndContactMapper.matchDeviceToContact(
            runtimeIdentifier: "AA:BB:CC:DD:EE:02",
            deviceName: "Galaxy Buds Pro",
            contactDisplayNames: contacts)
        #expect(generic.contactName == nil)
        #expect(generic.matchReason == "GENERIC_HARDWARE_NAME")

        let aliasHit = BleMetadataAndContactMapper.matchDeviceToContact(
            runtimeIdentifier: "AA:BB:CC:DD:EE:02",
            deviceName: "UNNAMED BLE",
            localAliases: ["AA:BB:CC:DD:EE:02": "Sarah Connor"],
            contactDisplayNames: contacts)
        #expect(aliasHit.contactName == "Sarah Connor")
        #expect(aliasHit.matchReason == "LOCAL_ALIAS")
    }

    @Test func httpRestControllerPolicyPreventsWebSocket403AndRejectsCleartext() {
        #expect(HttpRestControllerPolicy.isLikelyHttpRestController(host: "example-node.tailnet-demo.ts.net", port: 443, tls: true))
        #expect(HttpRestControllerPolicy.isLikelyHttpRestController(host: "solomon.lan.example", port: 8443, tls: true))
        #expect(!HttpRestControllerPolicy.isLikelyHttpRestController(host: "example-node.tailnet-demo.ts.net", port: 18789, tls: true))

        let ts = HttpRestControllerPolicy.validate(rawUrl: "https://example-node.tailnet-demo.ts.net")
        #expect(ts.valid)
        #expect(ts.transportKind == "tailscale_serve_https")

        let cleartext = HttpRestControllerPolicy.validate(rawUrl: "http://example-node.tailnet-demo.ts.net", allowLoopbackCleartext: false)
        #expect(!cleartext.valid)

        let payload = Data(#"{"choices":[{"message":{"role":"assistant","content":"SolomonPrime iOS controller ready."}}]}"#.utf8)
        #expect(HttpRestControllerPolicy.parseOpenAiCompletionReply(payload) == "SolomonPrime iOS controller ready.")
    }
}
