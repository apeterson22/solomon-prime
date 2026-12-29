import Foundation

public enum SolomonPrimeCameraCommand: String, Codable, Sendable {
    case list = "camera.list"
    case snap = "camera.snap"
    case clip = "camera.clip"
}

public enum SolomonPrimeCameraFacing: String, Codable, Sendable {
    case back
    case front
}

public enum SolomonPrimeCameraImageFormat: String, Codable, Sendable {
    case jpg
    case jpeg
}

public enum SolomonPrimeCameraVideoFormat: String, Codable, Sendable {
    case mp4
}

public struct SolomonPrimeCameraSnapParams: Codable, Sendable, Equatable {
    public var facing: SolomonPrimeCameraFacing?
    public var maxWidth: Int?
    public var quality: Double?
    public var format: SolomonPrimeCameraImageFormat?
    public var deviceId: String?
    public var delayMs: Int?

    public init(
        facing: SolomonPrimeCameraFacing? = nil,
        maxWidth: Int? = nil,
        quality: Double? = nil,
        format: SolomonPrimeCameraImageFormat? = nil,
        deviceId: String? = nil,
        delayMs: Int? = nil)
    {
        self.facing = facing
        self.maxWidth = maxWidth
        self.quality = quality
        self.format = format
        self.deviceId = deviceId
        self.delayMs = delayMs
    }
}

public struct SolomonPrimeCameraClipParams: Codable, Sendable, Equatable {
    public var facing: SolomonPrimeCameraFacing?
    public var durationMs: Int?
    public var includeAudio: Bool?
    public var format: SolomonPrimeCameraVideoFormat?
    public var deviceId: String?

    public init(
        facing: SolomonPrimeCameraFacing? = nil,
        durationMs: Int? = nil,
        includeAudio: Bool? = nil,
        format: SolomonPrimeCameraVideoFormat? = nil,
        deviceId: String? = nil)
    {
        self.facing = facing
        self.durationMs = durationMs
        self.includeAudio = includeAudio
        self.format = format
        self.deviceId = deviceId
    }
}
