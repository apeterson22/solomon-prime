import Foundation

public enum SolomonPrimeChatTransportEvent: Sendable {
    case health(ok: Bool)
    case tick
    case chat(SolomonPrimeChatEventPayload)
    case agent(SolomonPrimeAgentEventPayload)
    case seqGap
}

public protocol SolomonPrimeChatTransport: Sendable {
    func requestHistory(sessionKey: String) async throws -> SolomonPrimeChatHistoryPayload
    func sendMessage(
        sessionKey: String,
        message: String,
        thinking: String,
        idempotencyKey: String,
        attachments: [SolomonPrimeChatAttachmentPayload]) async throws -> SolomonPrimeChatSendResponse

    func abortRun(sessionKey: String, runId: String) async throws
    func listSessions(limit: Int?) async throws -> SolomonPrimeChatSessionsListResponse

    func requestHealth(timeoutMs: Int) async throws -> Bool
    func events() -> AsyncStream<SolomonPrimeChatTransportEvent>

    func setActiveSessionKey(_ sessionKey: String) async throws
}

extension SolomonPrimeChatTransport {
    public func setActiveSessionKey(_: String) async throws {}

    public func abortRun(sessionKey _: String, runId _: String) async throws {
        throw NSError(
            domain: "SolomonPrimeChatTransport",
            code: 0,
            userInfo: [NSLocalizedDescriptionKey: "chat.abort not supported by this transport"])
    }

    public func listSessions(limit _: Int?) async throws -> SolomonPrimeChatSessionsListResponse {
        throw NSError(
            domain: "SolomonPrimeChatTransport",
            code: 0,
            userInfo: [NSLocalizedDescriptionKey: "sessions.list not supported by this transport"])
    }
}
