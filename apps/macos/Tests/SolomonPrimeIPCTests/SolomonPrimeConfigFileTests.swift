import Foundation
import Testing
@testable import SolomonPrime

@Suite(.serialized)
struct SolomonPrimeConfigFileTests {
    @Test
    func configPathRespectsEnvOverride() async {
        let override = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-config-\(UUID().uuidString)")
            .appendingPathComponent("solomonprime.json")
            .path

        await TestIsolation.withEnvValues(["SOLOMONPRIME_CONFIG_PATH": override]) {
            #expect(SolomonPrimeConfigFile.url().path == override)
        }
    }

    @MainActor
    @Test
    func remoteGatewayPortParsesAndMatchesHost() async {
        let override = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-config-\(UUID().uuidString)")
            .appendingPathComponent("solomonprime.json")
            .path

        await TestIsolation.withEnvValues(["SOLOMONPRIME_CONFIG_PATH": override]) {
            SolomonPrimeConfigFile.saveDict([
                "gateway": [
                    "remote": [
                        "url": "ws://gateway.ts.net:19999",
                    ],
                ],
            ])
            #expect(SolomonPrimeConfigFile.remoteGatewayPort() == 19999)
            #expect(SolomonPrimeConfigFile.remoteGatewayPort(matchingHost: "gateway.ts.net") == 19999)
            #expect(SolomonPrimeConfigFile.remoteGatewayPort(matchingHost: "gateway") == 19999)
            #expect(SolomonPrimeConfigFile.remoteGatewayPort(matchingHost: "other.ts.net") == nil)
        }
    }

    @MainActor
    @Test
    func setRemoteGatewayUrlPreservesScheme() async {
        let override = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-config-\(UUID().uuidString)")
            .appendingPathComponent("solomonprime.json")
            .path

        await TestIsolation.withEnvValues(["SOLOMONPRIME_CONFIG_PATH": override]) {
            SolomonPrimeConfigFile.saveDict([
                "gateway": [
                    "remote": [
                        "url": "wss://old-host:111",
                    ],
                ],
            ])
            SolomonPrimeConfigFile.setRemoteGatewayUrl(host: "new-host", port: 2222)
            let root = SolomonPrimeConfigFile.loadDict()
            let url = ((root["gateway"] as? [String: Any])?["remote"] as? [String: Any])?["url"] as? String
            #expect(url == "wss://new-host:2222")
        }
    }

    @MainActor
    @Test
    func clearRemoteGatewayUrlRemovesOnlyUrlField() async {
        let override = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-config-\(UUID().uuidString)")
            .appendingPathComponent("solomonprime.json")
            .path

        await TestIsolation.withEnvValues(["SOLOMONPRIME_CONFIG_PATH": override]) {
            SolomonPrimeConfigFile.saveDict([
                "gateway": [
                    "remote": [
                        "url": "wss://old-host:111",
                        "token": "tok",
                    ],
                ],
            ])
            SolomonPrimeConfigFile.clearRemoteGatewayUrl()
            let root = SolomonPrimeConfigFile.loadDict()
            let remote = ((root["gateway"] as? [String: Any])?["remote"] as? [String: Any]) ?? [:]
            #expect((remote["url"] as? String) == nil)
            #expect((remote["token"] as? String) == "tok")
        }
    }

    @Test
    func stateDirOverrideSetsConfigPath() async {
        let dir = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-state-\(UUID().uuidString)", isDirectory: true)
            .path

        await TestIsolation.withEnvValues([
            "SOLOMONPRIME_CONFIG_PATH": nil,
            "SOLOMONPRIME_STATE_DIR": dir,
        ]) {
            #expect(SolomonPrimeConfigFile.stateDirURL().path == dir)
            #expect(SolomonPrimeConfigFile.url().path == "\(dir)/solomonprime.json")
        }
    }

    @MainActor
    @Test
    func saveDictAppendsConfigAuditLog() async throws {
        let stateDir = FileManager().temporaryDirectory
            .appendingPathComponent("solomonprime-state-\(UUID().uuidString)", isDirectory: true)
        let configPath = stateDir.appendingPathComponent("solomonprime.json")
        let auditPath = stateDir.appendingPathComponent("logs/config-audit.jsonl")

        defer { try? FileManager().removeItem(at: stateDir) }

        try await TestIsolation.withEnvValues([
            "SOLOMONPRIME_STATE_DIR": stateDir.path,
            "SOLOMONPRIME_CONFIG_PATH": configPath.path,
        ]) {
            SolomonPrimeConfigFile.saveDict([
                "gateway": ["mode": "local"],
            ])

            let configData = try Data(contentsOf: configPath)
            let configRoot = try JSONSerialization.jsonObject(with: configData) as? [String: Any]
            #expect((configRoot?["meta"] as? [String: Any]) != nil)

            let rawAudit = try String(contentsOf: auditPath, encoding: .utf8)
            let lines = rawAudit
                .split(whereSeparator: \.isNewline)
                .map(String.init)
            #expect(!lines.isEmpty)
            guard let last = lines.last else {
                Issue.record("Missing config audit line")
                return
            }
            let auditRoot = try JSONSerialization.jsonObject(with: Data(last.utf8)) as? [String: Any]
            #expect(auditRoot?["source"] as? String == "macos-solomonprime-config-file")
            #expect(auditRoot?["event"] as? String == "config.write")
            #expect(auditRoot?["result"] as? String == "success")
            #expect(auditRoot?["configPath"] as? String == configPath.path)
        }
    }
}
