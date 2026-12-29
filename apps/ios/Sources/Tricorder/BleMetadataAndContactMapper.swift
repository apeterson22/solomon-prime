import Foundation

#if canImport(Contacts)
import Contacts
#endif

public struct BleContactMatchResult: Sendable, Equatable {
    public let contactName: String?
    public let matchReason: String

    public init(contactName: String?, matchReason: String) {
        self.contactName = contactName
        self.matchReason = matchReason
    }
}

public struct BleSignalObservation: Identifiable, Sendable, Equatable {
    public var id: String { self.runtimeIdentifier }
    public let runtimeIdentifier: String
    public let label: String
    public let rssiDbm: Int
    public let txPowerDbm: Int?
    public let isConnectable: Bool
    public let manufacturerId: Int?
    public let manufacturerName: String?
    public let serviceLabels: [String]
    public let category: String
    public let matchedContactName: String?
    public let matchedContactReason: String

    public init(
        runtimeIdentifier: String,
        label: String,
        rssiDbm: Int,
        txPowerDbm: Int? = nil,
        isConnectable: Bool = true,
        manufacturerId: Int? = nil,
        manufacturerName: String? = nil,
        serviceLabels: [String] = [],
        category: String = "CONNECTABLE BLE",
        matchedContactName: String? = nil,
        matchedContactReason: String = "UNMAPPED")
    {
        self.runtimeIdentifier = runtimeIdentifier
        self.label = label
        self.rssiDbm = rssiDbm
        self.txPowerDbm = txPowerDbm
        self.isConnectable = isConnectable
        self.manufacturerId = manufacturerId
        self.manufacturerName = manufacturerName
        self.serviceLabels = serviceLabels
        self.category = category
        self.matchedContactName = matchedContactName
        self.matchedContactReason = matchedContactReason
    }
}

/// Decodes standard Bluetooth SIG Company IDs, 16-bit Service UUIDs, device categories,
/// and maps discovered BLE devices to local on-device Contacts or operator aliases via
/// advertised metadata (100% local on-device, zero cloud upload).
public enum BleMetadataAndContactMapper {
    public static let sigCompanyIds: [Int: String] = [
        0x0006: "Microsoft",
        0x000F: "Broadcom",
        0x004C: "Apple",
        0x0059: "Nordic Semiconductor",
        0x0075: "Samsung",
        0x0087: "Garmin",
        0x009E: "Bose",
        0x00D2: "Dialog Semiconductor",
        0x00E0: "Google",
        0x010F: "HiSilicon",
        0x012D: "Sony",
        0x0157: "Amazfit",
        0x0171: "Amazon / Tile",
        0x0206: "Fitbit",
        0x027D: "Huawei",
        0x02E5: "Espressif",
        0x038F: "Xiaomi",
        0x0499: "Ruuvi",
        0x060F: "Signify / Hue",
        0x0765: "Oura",
    ]

    public static let sigServiceShortUuids: [String: String] = [
        "1800": "Generic Access",
        "1801": "Generic Attribute",
        "180A": "Device Info",
        "180D": "Heart Rate",
        "180F": "Battery",
        "1810": "Blood Pressure",
        "1812": "HID Input",
        "181A": "Environmental",
        "1822": "Pulse Oximeter",
        "184E": "Audio Stream",
        "184F": "Broadcast Audio",
        "FD5A": "Samsung SmartTag",
        "FD6F": "Proximity Tag",
        "FE9F": "Google Fast Pair",
        "FEAA": "Eddystone Beacon",
        "FEED": "Tile Tracker",
    ]

    private static let genericHardwareWords: Set<String> = [
        "galaxy", "samsung", "apple", "iphone", "ipad", "macbook", "airpods", "buds", "watch",
        "ring", "ble", "node", "sensor", "beacon", "smart", "device", "speaker", "headset",
        "audio", "bose", "sony", "garmin", "tile", "oura", "pixel", "flip", "fold", "pro",
        "ultra", "max", "mini", "plus", "tracker", "tag", "fitbit", "tv", "roku",
    ]

    public static func companyName(for companyId: Int?) -> String? {
        guard let companyId else { return nil }
        return self.sigCompanyIds[companyId]
    }

    public static func parseCompanyId(from manufacturerData: Data?) -> Int? {
        guard let data = manufacturerData, data.count >= 2 else { return nil }
        return Int(data[0]) | (Int(data[1]) << 8)
    }

    public static func decodeServiceUuid(_ rawUuid: String) -> String {
        let upper = rawUuid.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let short4: String
        if upper.count >= 8, upper.hasPrefix("0000") {
            let start = upper.index(upper.startIndex, offsetBy: 4)
            let end = upper.index(upper.startIndex, offsetBy: 8)
            short4 = String(upper[start..<end])
        } else if upper.count == 4 {
            short4 = upper
        } else {
            short4 = String(upper.prefix(8))
        }
        return self.sigServiceShortUuids[short4] ?? "0x\(short4)"
    }

    public static func inferDeviceCategory(
        deviceName: String,
        manufacturerName: String?,
        serviceLabels: [String],
        isConnectable: Bool) -> String
    {
        let combined = "\(deviceName) \(manufacturerName ?? "") \(serviceLabels.joined(separator: " "))".lowercased()
        if combined.contains("ring") || combined.contains("oura") || combined.contains("rwfit") ||
            combined.contains("heart rate") || combined.contains("pulse oximeter")
        {
            return "WEARABLE / BIOMETRIC"
        }
        if combined.contains("buds") || combined.contains("airpod") || combined.contains("headphone") ||
            combined.contains("bose") || combined.contains("sony") || combined.contains("audio") ||
            combined.contains("speaker")
        {
            return "AUDIO / HEADSET"
        }
        if combined.contains("watch") || combined.contains("band") || combined.contains("fitbit") ||
            combined.contains("garmin") || combined.contains("amazfit")
        {
            return "WATCH / FITNESS"
        }
        if combined.contains("smarttag") || combined.contains("tile") || combined.contains("airtag") ||
            combined.contains("eddystone") || combined.contains("tracker")
        {
            return "TRACKER / BEACON"
        }
        if combined.contains("phone") || combined.contains("galaxy") || combined.contains("iphone") ||
            combined.contains("pixel") || combined.contains("macbook") || combined.contains("ipad")
        {
            return "PHONE / COMPUTE"
        }
        if combined.contains("esp") || combined.contains("nordic") || combined.contains("ruuvi") ||
            combined.contains("environmental") || combined.contains("sensor")
        {
            return "IOT / SENSOR"
        }
        if combined.contains("hid") || combined.contains("keyboard") || combined.contains("mouse") {
            return "HID PERIPHERAL"
        }
        return isConnectable ? "CONNECTABLE BLE" : "BROADCAST BEACON"
    }

    public static func matchDeviceToContact(
        runtimeIdentifier: String,
        deviceName: String,
        gattModelOrManufacturer: String? = nil,
        localAliases: [String: String] = [:],
        contactDisplayNames: [String] = []) -> BleContactMatchResult
    {
        let cleanId = runtimeIdentifier.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        if let alias = localAliases[cleanId]?.trimmingCharacters(in: .whitespacesAndNewlines), !alias.isEmpty {
            return BleContactMatchResult(contactName: alias, matchReason: "LOCAL_ALIAS")
        }

        let candidate = "\(deviceName) \(gattModelOrManufacturer ?? "")".trimmingCharacters(in: .whitespacesAndNewlines)
        if candidate.isEmpty || candidate.caseInsensitiveCompare("UNNAMED BLE") == .orderedSame ||
            candidate.caseInsensitiveCompare("BLE-NODE") == .orderedSame
        {
            return BleContactMatchResult(contactName: nil, matchReason: "NO_NAME_METADATA")
        }

        let normalized = self.normalizeTokensSource(candidate)
        let deviceTokens = Set(normalized.split(separator: " ").map(String.init).filter { $0.count >= 3 })
        let meaningful = deviceTokens.subtracting(self.genericHardwareWords)
        if meaningful.isEmpty {
            return BleContactMatchResult(contactName: nil, matchReason: "GENERIC_HARDWARE_NAME")
        }

        for rawContact in contactDisplayNames {
            let contact = rawContact.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !contact.isEmpty else { continue }
            let contactNorm = self.normalizeTokensSource(contact)
            if normalized.contains(contactNorm) {
                return BleContactMatchResult(contactName: contact, matchReason: "CONTACT_FULL_NAME")
            }
            let contactTokens = contactNorm.split(separator: " ").map(String.init).filter { $0.count >= 3 }
            if let hit = contactTokens.first(where: { meaningful.contains($0) }) {
                return BleContactMatchResult(contactName: contact, matchReason: "METADATA_TOKEN(\(hit))")
            }
        }
        return BleContactMatchResult(contactName: nil, matchReason: "UNMAPPED")
    }

    public static func parseHeartRateMeasurement(_ data: Data) -> Int? {
        guard data.count >= 2 else { return nil }
        let isUint16 = (data[0] & 0x01) != 0
        if isUint16 {
            guard data.count >= 3 else { return nil }
            return Int(data[1]) | (Int(data[2]) << 8)
        }
        return Int(data[1])
    }

    public static func parseBatteryLevel(_ data: Data) -> Int? {
        guard let first = data.first else { return nil }
        return min(max(Int(first), 0), 100)
    }

    private static func normalizeTokensSource(_ text: String) -> String {
        let stripped = text
            .replacingOccurrences(of: "’s", with: " ")
            .replacingOccurrences(of: "'s", with: " ")
            .lowercased()
        let scalars = stripped.unicodeScalars.map { scalar -> Character in
            CharacterSet.alphanumerics.contains(scalar) ? Character(scalar) : " "
        }
        return String(scalars).split(separator: " ").joined(separator: " ")
    }

    private static let aliasDefaultsKey = "solomonprime.ble.contact.aliases.v1"

    public static func loadLocalAliases() -> [String: String] {
        (UserDefaults.standard.dictionary(forKey: self.aliasDefaultsKey) as? [String: String]) ?? [:]
    }

    public static func saveLocalAlias(runtimeIdentifier: String, contactLabel: String) {
        let key = runtimeIdentifier.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !key.isEmpty else { return }
        var map = self.loadLocalAliases()
        let clean = contactLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty {
            map.removeValue(forKey: key)
        } else {
            map[key] = clean
        }
        UserDefaults.standard.set(map, forKey: self.aliasDefaultsKey)
    }

    #if canImport(Contacts)
    public static func loadLocalContactNames() -> [String] {
        guard CNContactStore.authorizationStatus(for: .contacts) == .authorized else { return [] }
        let store = CNContactStore()
        let keys: [CNKeyDescriptor] = [CNContactGivenNameKey as CNKeyDescriptor, CNContactFamilyNameKey as CNKeyDescriptor]
        let req = CNContactFetchRequest(keysToFetch: keys)
        var names: [String] = []
        try? store.enumerateContacts(with: req) { contact, stop in
            let full = "\(contact.givenName) \(contact.familyName)".trimmingCharacters(in: .whitespacesAndNewlines)
            if full.count >= 3 {
                names.append(full)
            }
            if names.count >= 500 {
                stop.pointee = true
            }
        }
        return names
    }
    #endif
}
