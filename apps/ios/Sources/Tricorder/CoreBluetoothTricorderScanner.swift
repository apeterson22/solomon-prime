#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import Observation

public struct GattCharacteristicRow: Identifiable, Sendable, Equatable {
    public var id: String { "\(self.serviceUuid)/\(self.characteristicUuid)" }
    public let serviceUuid: String
    public let characteristicUuid: String
    public let standardName: String?
}

public struct UniversalGattState: Sendable, Equatable {
    public var connected: Bool = false
    public var deviceId: String = ""
    public var deviceLabel: String = "NO BLE DEVICE CONNECTED"
    public var statusText: String = "STANDBY (TAP ANY CONNECTABLE BLE SIGNAL)"
    public var manufacturerName: String?
    public var modelNumber: String?
    public var firmwareRevision: String?
    public var heartRateBpm: Int?
    public var batteryPct: Int?
    public var characteristics: [GattCharacteristicRow] = []
}

@MainActor
@Observable
public final class CoreBluetoothTricorderScanner: NSObject {
    public var isScanning: Bool = false
    public var bluetoothStateLabel: String = "INITIALIZING"
    public var observations: [BleSignalObservation] = []
    public var gattState: UniversalGattState = UniversalGattState()

    private var central: CBCentralManager?
    private var peripheralsById: [String: CBPeripheral] = [:]
    private var seenById: [String: BleSignalObservation] = [:]
    private var activePeripheral: CBPeripheral?
    private var cachedContacts: [String] = []
    private var cachedAliases: [String: String] = [:]

    private static let uuidHeartRate = CBUUID(string: "2A37")
    private static let uuidBattery = CBUUID(string: "2A19")
    private static let uuidManufacturer = CBUUID(string: "2A29")
    private static let uuidModel = CBUUID(string: "2A24")
    private static let uuidFirmware = CBUUID(string: "2A26")

    public override init() {
        super.init()
    }

    public func toggleScan() {
        if self.isScanning {
            self.stopScan()
        } else {
            self.startScan()
        }
    }

    public func startScan() {
        if self.central == nil {
            self.central = CBCentralManager(delegate: self, queue: .main)
        }
        self.seenById.removeAll()
        self.observations = []
        self.cachedAliases = BleMetadataAndContactMapper.loadLocalAliases()
        #if canImport(Contacts)
        self.cachedContacts = BleMetadataAndContactMapper.loadLocalContactNames()
        #endif
        if self.central?.state == .poweredOn {
            self.central?.scanForPeripherals(
                withServices: nil,
                options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
            self.isScanning = true
        }
    }

    public func stopScan() {
        self.central?.stopScan()
        self.isScanning = false
    }

    public func connectAndInspect(deviceId: String, label: String) {
        self.disconnectGatt()
        guard let peripheral = self.peripheralsById[deviceId], let central = self.central else {
            self.gattState.statusText = "BLE PERIPHERAL UNAVAILABLE"
            return
        }
        self.activePeripheral = peripheral
        peripheral.delegate = self
        self.gattState = UniversalGattState(
            connected: false,
            deviceId: deviceId,
            deviceLabel: label,
            statusText: "CONNECTING GATT...")
        central.connect(peripheral, options: nil)
    }

    public func disconnectGatt() {
        if let active = self.activePeripheral {
            self.central?.cancelPeripheralConnection(active)
        }
        self.activePeripheral = nil
        self.gattState = UniversalGattState()
    }

    public func assignLocalContactAlias(deviceId: String, contactLabel: String) {
        BleMetadataAndContactMapper.saveLocalAlias(runtimeIdentifier: deviceId, contactLabel: contactLabel)
        self.cachedAliases = BleMetadataAndContactMapper.loadLocalAliases()
        if let existing = self.seenById[deviceId] {
            let match = BleMetadataAndContactMapper.matchDeviceToContact(
                runtimeIdentifier: deviceId,
                deviceName: existing.label,
                gattModelOrManufacturer: existing.manufacturerName,
                localAliases: self.cachedAliases,
                contactDisplayNames: self.cachedContacts)
            self.seenById[deviceId] = BleSignalObservation(
                runtimeIdentifier: existing.runtimeIdentifier,
                label: existing.label,
                rssiDbm: existing.rssiDbm,
                txPowerDbm: existing.txPowerDbm,
                isConnectable: existing.isConnectable,
                manufacturerId: existing.manufacturerId,
                manufacturerName: existing.manufacturerName,
                serviceLabels: existing.serviceLabels,
                category: existing.category,
                matchedContactName: match.contactName,
                matchedContactReason: match.matchReason)
            self.publishSortedObservations()
        }
    }

    private func publishSortedObservations() {
        self.observations = Array(
            self.seenById.values.sorted { lhs, rhs in
                if lhs.isConnectable != rhs.isConnectable {
                    return lhs.isConnectable && !rhs.isConnectable
                }
                return lhs.rssiDbm > rhs.rssiDbm
            }.prefix(40))
    }
}

extension CoreBluetoothTricorderScanner: CBCentralManagerDelegate {
    public nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        Task { @MainActor in
            switch central.state {
            case .poweredOn:
                self.bluetoothStateLabel = "POWERED ON"
                if self.isScanning {
                    central.scanForPeripherals(
                        withServices: nil,
                        options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
                }
            case .unauthorized:
                self.bluetoothStateLabel = "PERMISSION REQUIRED"
                self.isScanning = false
            case .poweredOff:
                self.bluetoothStateLabel = "BLUETOOTH OFF"
                self.isScanning = false
            default:
                self.bluetoothStateLabel = "UNAVAILABLE"
                self.isScanning = false
            }
        }
    }

    public nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber)
    {
        let deviceId = peripheral.identifier.uuidString
        let advName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let periphName = peripheral.name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let label = !advName.isEmpty ? String(advName.prefix(28)) : (!periphName.isEmpty ? String(periphName.prefix(28)) : "UNNAMED BLE")
        let connectable = (advertisementData[CBAdvertisementDataIsConnectable] as? NSNumber)?.boolValue ?? true
        let txPower = (advertisementData[CBAdvertisementDataTxPowerLevelKey] as? NSNumber)?.intValue
        let mfgData = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data
        let mfgId = BleMetadataAndContactMapper.parseCompanyId(from: mfgData)
        let mfgName = BleMetadataAndContactMapper.companyName(for: mfgId)
        let svcUuids = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let svcLabels = Array(NSOrderedSet(array: svcUuids.map { BleMetadataAndContactMapper.decodeServiceUuid($0.uuidString) })
            .compactMap { $0 as? String }
            .prefix(4))
        let rssiInt = RSSI.intValue

        Task { @MainActor in
            self.peripheralsById[deviceId] = peripheral
            let category = BleMetadataAndContactMapper.inferDeviceCategory(
                deviceName: label,
                manufacturerName: mfgName,
                serviceLabels: svcLabels,
                isConnectable: connectable)
            let contact = BleMetadataAndContactMapper.matchDeviceToContact(
                runtimeIdentifier: deviceId,
                deviceName: label,
                gattModelOrManufacturer: mfgName,
                localAliases: self.cachedAliases,
                contactDisplayNames: self.cachedContacts)
            self.seenById[deviceId] = BleSignalObservation(
                runtimeIdentifier: deviceId,
                label: label,
                rssiDbm: rssiInt,
                txPowerDbm: txPower,
                isConnectable: connectable,
                manufacturerId: mfgId,
                manufacturerName: mfgName,
                serviceLabels: svcLabels,
                category: category,
                matchedContactName: contact.contactName,
                matchedContactReason: contact.matchReason)
            self.publishSortedObservations()
        }
    }

    public nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            self.gattState.connected = true
            self.gattState.statusText = "DISCOVERING GATT SERVICES..."
            peripheral.discoverServices(nil)
        }
    }

    public nonisolated func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?)
    {
        Task { @MainActor in
            self.gattState.connected = false
            self.gattState.statusText = "DISCONNECTED"
        }
    }
}

extension CoreBluetoothTricorderScanner: CBPeripheralDelegate {
    public nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let services = peripheral.services else { return }
        for svc in services {
            peripheral.discoverCharacteristics(nil, for: svc)
        }
    }

    public nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?)
    {
        guard error == nil, let chars = service.characteristics else { return }
        let svcShort = String(service.uuid.uuidString.prefix(8)).uppercased()
        var rows: [GattCharacteristicRow] = []
        for ch in chars {
            let chShort = String(ch.uuid.uuidString.prefix(8)).uppercased()
            rows.append(GattCharacteristicRow(
                serviceUuid: svcShort,
                characteristicUuid: chShort,
                standardName: BleMetadataAndContactMapper.decodeServiceUuid(ch.uuid.uuidString)))
            if ch.uuid == Self.uuidHeartRate {
                peripheral.setNotifyValue(true, for: ch)
            }
            if ch.uuid == Self.uuidBattery || ch.uuid == Self.uuidManufacturer ||
                ch.uuid == Self.uuidModel || ch.uuid == Self.uuidFirmware
            {
                peripheral.readValue(for: ch)
            }
        }
        Task { @MainActor in
            var merged = self.gattState.characteristics
            for r in rows where !merged.contains(r) { merged.append(r) }
            self.gattState.characteristics = Array(merged.prefix(28))
            self.gattState.statusText = "GATT READY (\(peripheral.services?.count ?? 0) SVC / \(merged.count) CHARS)"
        }
    }

    public nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?)
    {
        guard error == nil, let data = characteristic.value else { return }
        let uuid = characteristic.uuid
        Task { @MainActor in
            if uuid == Self.uuidHeartRate, let bpm = BleMetadataAndContactMapper.parseHeartRateMeasurement(data) {
                self.gattState.heartRateBpm = bpm
            } else if uuid == Self.uuidBattery, let pct = BleMetadataAndContactMapper.parseBatteryLevel(data) {
                self.gattState.batteryPct = pct
            } else if uuid == Self.uuidManufacturer, let txt = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !txt.isEmpty {
                self.gattState.manufacturerName = String(txt.prefix(32))
            } else if uuid == Self.uuidModel, let txt = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !txt.isEmpty {
                self.gattState.modelNumber = String(txt.prefix(32))
            } else if uuid == Self.uuidFirmware, let txt = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !txt.isEmpty {
                self.gattState.firmwareRevision = String(txt.prefix(24))
            }
        }
    }
}
#endif
