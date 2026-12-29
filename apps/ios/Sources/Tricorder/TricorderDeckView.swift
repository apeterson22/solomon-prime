import SwiftUI

#if canImport(CoreMotion)
import CoreMotion
#endif

private enum TricorderDeckTab: String, CaseIterable {
    case spectrum = "EM SPECTRUM"
    case sensors = "SENSORS / GATT"
    case controller = "HTTPS CHAT"
}

/// Ported SolomonPrime Tricorder Deck for iOS styled strictly with @tactical_cyan_hud tokens:
/// universal CoreBluetooth BLE signal & contact metadata mapper, universal GATT inspector,
/// OLED Burn-In Safe Mode, and direct Tailscale Serve HTTPS /health + /v1/chat/completions.
struct TricorderDeckView: View {
    @State private var activeTab: TricorderDeckTab = .spectrum
    @State private var oledSafeMode: Bool = true
    @State private var bleScanner = CoreBluetoothTricorderScanner()
    @State private var aliasDraft: String = ""
    @State private var aliasStatus: String?

    // Direct HTTPS Controller Chat state (zero hardcoded hostnames or tokens)
    @AppStorage("solomonprime.http.controller.host") private var controllerHost: String = ""
    @AppStorage("solomonprime.http.controller.port") private var controllerPort: String = "443"
    @AppStorage("solomonprime.http.controller.tls") private var controllerTls: Bool = true
    @State private var bearerToken: String = ""
    @State private var healthStatus: String = "NOT VERIFIED"
    @State private var healthOk: Bool = false
    @State private var chatDraft: String = ""
    @State private var chatTranscript: [(role: String, content: String)] = []
    @State private var chatError: String?
    @State private var sendingChat: Bool = false

    private let httpClient = HttpRestControllerClient()

    var body: some View {
        VStack(spacing: 10) {
            self.headerBar
            self.segmentedDeckTabs
            switch self.activeTab {
            case .spectrum:
                self.spectrumBlePanel
            case .sensors:
                self.gattInspectorPanel
            case .controller:
                self.httpControllerChatPanel
            }
        }
        .padding(12)
        .background((self.oledSafeMode ? SolomonPrimeTokens.obsidianPure : SolomonPrimeTokens.obsidian).ignoresSafeArea())
        .onDisappear {
            self.bleScanner.stopScan()
            self.bleScanner.disconnectGatt()
        }
    }

    private var headerBar: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text("SOLOMONPRIME // TRICORDER DECK")
                    .font(.system(size: 13, weight: .semibold, design: .default))
                    .tracking(1.4)
                    .foregroundStyle(SolomonPrimeTokens.cyan)
                Text("BLE: \(self.bleScanner.bluetoothStateLabel) | LINK: \(self.healthOk ? "ONLINE" : "STANDBY")")
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(self.healthOk ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.textSecondary)
            }
            Spacer()
            Toggle("OLED", isOn: self.$oledSafeMode)
                .labelsHidden()
                .tint(SolomonPrimeTokens.cyan)
        }
        .padding(10)
        .background(SolomonPrimeTokens.slateGlass)
        .overlay(Rectangle().stroke(SolomonPrimeTokens.steelHairline, lineWidth: 1))
    }

    private var segmentedDeckTabs: some View {
        HStack(spacing: 6) {
            ForEach(TricorderDeckTab.allCases, id: \.self) { tab in
                let selected = self.activeTab == tab
                Button {
                    self.activeTab = tab
                } label: {
                    Text(tab.rawValue)
                        .font(.system(size: 11, weight: .bold))
                        .tracking(0.8)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(selected ? SolomonPrimeTokens.cyanSoft : SolomonPrimeTokens.slateGlass)
                        .foregroundStyle(selected ? SolomonPrimeTokens.cyan : SolomonPrimeTokens.textSecondary)
                        .overlay(Rectangle().stroke(selected ? SolomonPrimeTokens.cyan : SolomonPrimeTokens.steelHairline, lineWidth: 1))
                }
            }
        }
    }

    private var spectrumBlePanel: some View {
        VStack(spacing: 8) {
            Button {
                self.bleScanner.toggleScan()
            } label: {
                Text(self.bleScanner.isScanning ? "BLE SCAN: ACTIVE (ALL SIGNALS)" : "START UNIVERSAL BLE SCAN")
                    .font(.system(size: 12, weight: .bold, design: .monospaced))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .background(self.bleScanner.isScanning ? SolomonPrimeTokens.statusMintSoft : SolomonPrimeTokens.cyanSoft)
                    .foregroundStyle(self.bleScanner.isScanning ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.cyan)
                    .overlay(Rectangle().stroke(self.bleScanner.isScanning ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.cyan, lineWidth: 1))
            }

            let connectableCount = self.bleScanner.observations.filter(\.isConnectable).count
            Text("ALL BLE SIGNALS (\(connectableCount) CONNECTABLE / \(self.bleScanner.observations.count) TOTAL)")
                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                .foregroundStyle(SolomonPrimeTokens.cyan)
                .frame(maxWidth: .infinity, alignment: .leading)

            ScrollView {
                LazyVStack(spacing: 6) {
                    ForEach(self.bleScanner.observations) { ble in
                        Button {
                            if ble.isConnectable {
                                self.bleScanner.connectAndInspect(deviceId: ble.runtimeIdentifier, label: ble.label)
                                self.activeTab = .sensors
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                HStack {
                                    Text(ble.isConnectable ? "\(ble.label) [GATT]" : ble.label)
                                        .font(.system(size: 12, weight: .semibold, design: .monospaced))
                                        .foregroundStyle(ble.isConnectable ? SolomonPrimeTokens.cyan : SolomonPrimeTokens.textPrimary)
                                    Spacer()
                                    Text("\(ble.rssiDbm) dBm")
                                        .font(.system(size: 12, design: .monospaced))
                                        .foregroundStyle(ble.rssiDbm >= -65 ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.cyan)
                                }
                                Text(self.metadataLine(for: ble))
                                    .font(.system(size: 10, design: .monospaced))
                                    .foregroundStyle(SolomonPrimeTokens.textSecondary)
                                Text(ble.matchedContactName.map { "CONTACT: \($0) (\(ble.matchedContactReason))" } ?? "CONTACT: UNMAPPED")
                                    .font(.system(size: 10, design: .monospaced))
                                    .foregroundStyle(ble.matchedContactName != nil ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.steelBlue)
                            }
                            .padding(8)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(SolomonPrimeTokens.slateGlass)
                            .overlay(Rectangle().stroke(ble.isConnectable ? SolomonPrimeTokens.cyan.opacity(0.4) : SolomonPrimeTokens.steelHairline, lineWidth: 1))
                        }
                        .disabled(!ble.isConnectable)
                    }
                }
            }
        }
    }

    private var gattInspectorPanel: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("UNIVERSAL BLE // GATT & CONTACT MAPPER")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(SolomonPrimeTokens.cyan)
                    Spacer()
                    if self.bleScanner.gattState.connected {
                        Button("DISCONNECT") { self.bleScanner.disconnectGatt() }
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(SolomonPrimeTokens.statusWarn)
                    }
                }
                self.readoutRow("DEVICE", self.bleScanner.gattState.deviceLabel)
                self.readoutRow("STATUS", self.bleScanner.gattState.statusText)
                if let mfg = self.bleScanner.gattState.manufacturerName { self.readoutRow("MANUFACTURER", mfg) }
                if let model = self.bleScanner.gattState.modelNumber { self.readoutRow("MODEL", model) }
                if let fw = self.bleScanner.gattState.firmwareRevision { self.readoutRow("FIRMWARE", fw) }
                self.readoutRow("HEART RATE", self.bleScanner.gattState.heartRateBpm.map { "\($0) BPM" } ?? "STANDBY")
                self.readoutRow("BATTERY", self.bleScanner.gattState.batteryPct.map { "\($0)%" } ?? "STANDBY")

                if !self.bleScanner.gattState.deviceId.isEmpty {
                    TextField("Map device to local Contact / Owner", text: self.$aliasDraft)
                        .textFieldStyle(.roundedBorder)
                    Button("SAVE LOCAL CONTACT MAPPING") {
                        self.bleScanner.assignLocalContactAlias(
                            deviceId: self.bleScanner.gattState.deviceId,
                            contactLabel: self.aliasDraft)
                        self.aliasStatus = self.aliasDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            ? "CLEARED LOCAL MAPPING"
                            : "MAPPED TO CONTACT: \(self.aliasDraft.trimmingCharacters(in: .whitespacesAndNewlines))"
                    }
                    .font(.system(size: 11, weight: .bold, design: .monospaced))
                    .foregroundStyle(SolomonPrimeTokens.cyan)
                    if let aliasStatus {
                        Text(aliasStatus)
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(SolomonPrimeTokens.statusMint)
                    }
                }

                ForEach(self.bleScanner.gattState.characteristics.prefix(12)) { ch in
                    self.readoutRow("\(ch.serviceUuid)/\(ch.characteristicUuid)", ch.standardName ?? "CUSTOM")
                }
            }
            .padding(10)
            .background(SolomonPrimeTokens.slateGlass)
            .overlay(Rectangle().stroke(SolomonPrimeTokens.steelHairline, lineWidth: 1))
        }
    }

    private var httpControllerChatPanel: some View {
        VStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 6) {
                Text("TAILSCALE SERVE / HTTPS CONTROLLER LINK")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(SolomonPrimeTokens.cyan)
                HStack(spacing: 6) {
                    TextField("host.tailnet.ts.net", text: self.$controllerHost)
                        .textFieldStyle(.roundedBorder)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("443", text: self.$controllerPort)
                        .textFieldStyle(.roundedBorder)
                        .frame(width: 68)
                }
                SecureField("Bearer Token (optional)", text: self.$bearerToken)
                    .textFieldStyle(.roundedBorder)
                Button("VERIFY HTTPS /HEALTH") {
                    Task {
                        let portNum = Int(self.controllerPort.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 443
                        let res = await self.httpClient.probeHealth(
                            host: self.controllerHost,
                            port: portNum,
                            tls: self.controllerTls,
                            allowLoopbackCleartext: false)
                        self.healthOk = res.healthy
                        self.healthStatus = res.statusSummary
                    }
                }
                .font(.system(size: 11, weight: .bold, design: .monospaced))
                .foregroundStyle(self.healthOk ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.cyan)
                Text(self.healthStatus)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(self.healthOk ? SolomonPrimeTokens.statusMint : SolomonPrimeTokens.statusWarn)
            }
            .padding(10)
            .background(SolomonPrimeTokens.slateGlass)
            .overlay(Rectangle().stroke(SolomonPrimeTokens.steelHairline, lineWidth: 1))

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 6) {
                    ForEach(Array(self.chatTranscript.enumerated()), id: \.offset) { _, item in
                        Text("\(item.role.uppercased()): \(item.content)")
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(item.role == "assistant" ? SolomonPrimeTokens.cyan : SolomonPrimeTokens.textPrimary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(8)
                            .background(SolomonPrimeTokens.slateGlass)
                    }
                }
            }

            if let chatError {
                Text(chatError)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(SolomonPrimeTokens.statusError)
            }

            HStack(spacing: 6) {
                TextField("Ask SolomonPrime...", text: self.$chatDraft)
                    .textFieldStyle(.roundedBorder)
                Button(self.sendingChat ? "..." : "SEND") {
                    let prompt = self.chatDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !prompt.isEmpty, !self.sendingChat else { return }
                    self.chatDraft = ""
                    self.chatError = nil
                    self.chatTranscript.append((role: "user", content: prompt))
                    self.sendingChat = true
                    Task {
                        let portNum = Int(self.controllerPort.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 443
                        let baseUrl = HttpRestControllerPolicy.buildBaseUrl(
                            host: self.controllerHost,
                            port: portNum,
                            tls: self.controllerTls)
                        do {
                            let reply = try await self.httpClient.sendChatCompletion(
                                baseUrl: baseUrl,
                                bearerToken: self.bearerToken,
                                messages: Array(self.chatTranscript.suffix(12)))
                            self.chatTranscript.append((role: "assistant", content: reply))
                        } catch {
                            self.chatError = error.localizedDescription
                        }
                        self.sendingChat = false
                    }
                }
                .font(.system(size: 12, weight: .bold, design: .monospaced))
                .foregroundStyle(SolomonPrimeTokens.cyan)
            }
        }
    }

    private func metadataLine(for ble: BleSignalObservation) -> String {
        var bits = [ble.isConnectable ? "CONNECTABLE" : "BEACON", ble.category]
        if let mfg = ble.manufacturerName { bits.append(mfg) }
        if !ble.serviceLabels.isEmpty { bits.append(ble.serviceLabels.joined(separator: ",")) }
        return bits.joined(separator: " · ")
    }

    private func readoutRow(_ label: String, _ value: String) -> some View {
        HStack {
            Text(label)
                .font(.system(size: 11, design: .monospaced))
                .foregroundStyle(SolomonPrimeTokens.textSecondary)
            Spacer()
            Text(value)
                .font(.system(size: 11, design: .monospaced))
                .foregroundStyle(SolomonPrimeTokens.textPrimary)
        }
    }
}
