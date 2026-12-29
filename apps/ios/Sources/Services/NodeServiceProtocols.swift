import CoreLocation
import Foundation
import SolomonPrimeKit
import UIKit

typealias SolomonPrimeCameraSnapResult = (format: String, base64: String, width: Int, height: Int)
typealias SolomonPrimeCameraClipResult = (format: String, base64: String, durationMs: Int, hasAudio: Bool)

protocol CameraServicing: Sendable {
    func listDevices() async -> [CameraController.CameraDeviceInfo]
    func snap(params: SolomonPrimeCameraSnapParams) async throws -> SolomonPrimeCameraSnapResult
    func clip(params: SolomonPrimeCameraClipParams) async throws -> SolomonPrimeCameraClipResult
}

protocol ScreenRecordingServicing: Sendable {
    func record(
        screenIndex: Int?,
        durationMs: Int?,
        fps: Double?,
        includeAudio: Bool?,
        outPath: String?) async throws -> String
}

@MainActor
protocol LocationServicing: Sendable {
    func authorizationStatus() -> CLAuthorizationStatus
    func accuracyAuthorization() -> CLAccuracyAuthorization
    func ensureAuthorization(mode: SolomonPrimeLocationMode) async -> CLAuthorizationStatus
    func currentLocation(
        params: SolomonPrimeLocationGetParams,
        desiredAccuracy: SolomonPrimeLocationAccuracy,
        maxAgeMs: Int?,
        timeoutMs: Int?) async throws -> CLLocation
    func startLocationUpdates(
        desiredAccuracy: SolomonPrimeLocationAccuracy,
        significantChangesOnly: Bool) -> AsyncStream<CLLocation>
    func stopLocationUpdates()
    func startMonitoringSignificantLocationChanges(onUpdate: @escaping @Sendable (CLLocation) -> Void)
    func stopMonitoringSignificantLocationChanges()
}

protocol DeviceStatusServicing: Sendable {
    func status() async throws -> SolomonPrimeDeviceStatusPayload
    func info() -> SolomonPrimeDeviceInfoPayload
}

protocol PhotosServicing: Sendable {
    func latest(params: SolomonPrimePhotosLatestParams) async throws -> SolomonPrimePhotosLatestPayload
}

protocol ContactsServicing: Sendable {
    func search(params: SolomonPrimeContactsSearchParams) async throws -> SolomonPrimeContactsSearchPayload
    func add(params: SolomonPrimeContactsAddParams) async throws -> SolomonPrimeContactsAddPayload
}

protocol CalendarServicing: Sendable {
    func events(params: SolomonPrimeCalendarEventsParams) async throws -> SolomonPrimeCalendarEventsPayload
    func add(params: SolomonPrimeCalendarAddParams) async throws -> SolomonPrimeCalendarAddPayload
}

protocol RemindersServicing: Sendable {
    func list(params: SolomonPrimeRemindersListParams) async throws -> SolomonPrimeRemindersListPayload
    func add(params: SolomonPrimeRemindersAddParams) async throws -> SolomonPrimeRemindersAddPayload
}

protocol MotionServicing: Sendable {
    func activities(params: SolomonPrimeMotionActivityParams) async throws -> SolomonPrimeMotionActivityPayload
    func pedometer(params: SolomonPrimePedometerParams) async throws -> SolomonPrimePedometerPayload
}

struct WatchMessagingStatus: Sendable, Equatable {
    var supported: Bool
    var paired: Bool
    var appInstalled: Bool
    var reachable: Bool
    var activationState: String
}

struct WatchQuickReplyEvent: Sendable, Equatable {
    var replyId: String
    var promptId: String
    var actionId: String
    var actionLabel: String?
    var sessionKey: String?
    var note: String?
    var sentAtMs: Int?
    var transport: String
}

struct WatchNotificationSendResult: Sendable, Equatable {
    var deliveredImmediately: Bool
    var queuedForDelivery: Bool
    var transport: String
}

protocol WatchMessagingServicing: AnyObject, Sendable {
    func status() async -> WatchMessagingStatus
    func setReplyHandler(_ handler: (@Sendable (WatchQuickReplyEvent) -> Void)?)
    func sendNotification(
        id: String,
        params: SolomonPrimeWatchNotifyParams) async throws -> WatchNotificationSendResult
}

extension CameraController: CameraServicing {}
extension ScreenRecordService: ScreenRecordingServicing {}
extension LocationService: LocationServicing {}
