import Foundation

public struct HttpEndpointValidationResult: Sendable, Equatable {
    public let valid: Bool
    public let normalizedUrl: String?
    public let transportKind: String
    public let errorReason: String?

    public init(valid: Bool, normalizedUrl: String? = nil, transportKind: String = "invalid", errorReason: String? = nil) {
        self.valid = valid
        self.normalizedUrl = normalizedUrl
        self.transportKind = transportKind
        self.errorReason = errorReason
    }
}

public struct HttpControllerHealthResult: Sendable, Equatable {
    public let healthy: Bool
    public let statusSummary: String
    public let role: String
    public let release: String

    public init(healthy: Bool, statusSummary: String, role: String = "unknown", release: String = "") {
        self.healthy = healthy
        self.statusSummary = statusSummary
        self.role = role
        self.release = release
    }
}

/// Validates Tailscale Serve HTTPS / LAN mTLS controller URLs, prevents spurious WebSocket / 403
/// upgrades against FastAPI REST controllers, verifies /health, and sends direct HTTPS chat turns
/// to /v1/chat/completions. Zero hardcoded hostnames, IPs, or secrets.
public enum HttpRestControllerPolicy {
    public static func isLikelyHttpRestController(host: String, port: Int, tls: Bool) -> Bool {
        if host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return false }
        if port == 18789 { return false }
        return port == 8765 || (tls && (port == 443 || port == 8443))
    }

    public static func buildBaseUrl(host: String, port: Int, tls: Bool) -> String {
        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let scheme = tls ? "https" : "http"
        let portSuffix = ((tls && port == 443) || (!tls && port == 80)) ? "" : ":\(port)"
        return "\(scheme)://\(cleanHost)\(portSuffix)"
    }

    public static func validate(rawUrl: String, allowLoopbackCleartext: Bool = false) -> HttpEndpointValidationResult {
        var trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("/") { trimmed.removeLast() }
        guard !trimmed.isEmpty else {
            return HttpEndpointValidationResult(valid: false, errorReason: "Endpoint URL is required.")
        }
        guard let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              let host = comps.host?.lowercased(),
              !host.isEmpty
        else {
            return HttpEndpointValidationResult(valid: false, errorReason: "Malformed endpoint URL.")
        }

        if scheme == "https" {
            let kind = host.hasSuffix(".ts.net") ? "tailscale_serve_https" : "lan_or_custom_https_mtls"
            return HttpEndpointValidationResult(valid: true, normalizedUrl: trimmed, transportKind: kind)
        }
        if scheme == "http" {
            let isLoopback = host == "127.0.0.1" || host == "localhost"
            if allowLoopbackCleartext && isLoopback {
                return HttpEndpointValidationResult(valid: true, normalizedUrl: trimmed, transportKind: "debug_loopback")
            }
            return HttpEndpointValidationResult(
                valid: false,
                errorReason: "Cleartext HTTP is rejected in release mode. Use Tailscale Serve HTTPS (https://<host>.ts.net) or LAN HTTPS/mTLS.")
        }
        return HttpEndpointValidationResult(valid: false, errorReason: "Unsupported URI scheme '\(scheme)'.")
    }

    public static func parseOpenAiCompletionReply(_ rawJson: Data) -> String {
        guard let obj = try? JSONSerialization.jsonObject(with: rawJson) as? [String: Any] else {
            return "SolomonPrime returned an unreadable response."
        }
        if let choices = obj["choices"] as? [[String: Any]],
           let first = choices.first,
           let msg = first["message"] as? [String: Any],
           let content = msg["content"] as? String
        {
            let trimmed = content.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        if let reply = (obj["reply"] as? String ?? obj["content"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           !reply.isEmpty
        {
            return reply
        }
        return "SolomonPrime returned an empty response."
    }
}

#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public actor HttpRestControllerClient {
    private let session: URLSession

    public init(session: URLSession = .shared) {
        self.session = session
    }

    public func probeHealth(host: String, port: Int, tls: Bool, allowLoopbackCleartext: Bool = false) async -> HttpControllerHealthResult {
        let baseUrl = HttpRestControllerPolicy.buildBaseUrl(host: host, port: port, tls: tls)
        let check = HttpRestControllerPolicy.validate(rawUrl: baseUrl, allowLoopbackCleartext: allowLoopbackCleartext)
        guard check.valid, let normalized = check.normalizedUrl, let url = URL(string: "\(normalized)/health") else {
            return HttpControllerHealthResult(healthy: false, statusSummary: "BLOCKED: \(check.errorReason ?? "Invalid URL")")
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.timeoutInterval = 8
        do {
            let (data, response) = try await self.session.data(for: req)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            guard (200..<300).contains(code) else {
                return HttpControllerHealthResult(healthy: false, statusSummary: "HTTP \(code)")
            }
            let obj = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            let status = (obj["status"] as? String) ?? "unknown"
            let role = (obj["role"] as? String) ?? "controller"
            let release = (obj["release"] as? String) ?? ""
            return HttpControllerHealthResult(
                healthy: status == "ok",
                statusSummary: "ONLINE // HTTP 200 | role=\(role) | \(release)",
                role: role,
                release: release)
        } catch {
            return HttpControllerHealthResult(healthy: false, statusSummary: "UNREACHABLE: \(error.localizedDescription)")
        }
    }

    public func sendChatCompletion(
        baseUrl: String,
        bearerToken: String?,
        messages: [(role: String, content: String)]) async throws -> String
    {
        guard let url = URL(string: "\(baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")))/v1/chat/completions") else {
            throw URLError(.badURL)
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 120
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        if let token = bearerToken?.trimmingCharacters(in: .whitespacesAndNewlines), !token.isEmpty {
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        let payload: [String: Any] = [
            "model": "solomon-local",
            "stream": false,
            "messages": messages.map { ["role": $0.role, "content": $0.content] },
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)
        let (data, response) = try await self.session.data(for: req)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            let errText = String(data: data, encoding: .utf8)?.prefix(200) ?? ""
            throw NSError(
                domain: "SolomonPrimeHttpChat",
                code: code,
                userInfo: [NSLocalizedDescriptionKey: "HTTP \(code): \(errText)"])
        }
        return HttpRestControllerPolicy.parseOpenAiCompletionReply(data)
    }
}
