import Foundation
import Combine
import Network
import UIKit
import CoreLocation
import CoreMotion
import AVFoundation
import Photos
import MetricKit

/// Product analytics only. No driver/device identifiers, coordinates, images or tokens.
struct UsageEvent: Codable, Equatable {
    let event_id: String
    let event_type: String
    let occurred_at_ms: Int64
    let app_version: String
    let app_build: Int
    let platform: String
    let video_session_id: String?
    let trip_session_id: String?
    let camera: String?
    let kind: String?
    let result: String?
    let duration_ms: Int64?
    let count: Int64?
    let bytes: Int64?

    static let allowedTypes: Set<String> = Set("""
    app_version_observed app_foreground app_background analytics_enabled settings_opened setting_changed permission_result account_opened account_auth_result account_delete_result guide_opened
    trip_start_requested trip_started trip_stop_requested trip_stopped auto_monitoring_requested trip_report_opened trip_report_result trip_archive_opened trip_details_opened score_details_opened
    video_mode_requested video_start_requested video_started video_start_failed video_stop_requested video_stopped video_interrupted video_segment_started video_segment_finalized video_error camera_selected camera_switched video_preview_requested video_preview_opened video_preview_closed video_archive_opened video_play_requested video_play_started video_play_failed video_delete_result video_export_result crash_clip_upload_result
    dms_mode dms_window dms_analysis_coverage dms_face_coverage dms_detector_triggered dms_alert dms_ended dms_episode_started dms_episode_ended
    gps_state_changed gps_state_duration network_state_changed network_state_duration thermal_status battery_discharge app_exit_detected glass_game_opened glass_game_started glass_game_ended
    """.split(whereSeparator: { $0.isWhitespace }).map(String.init))

    init(type: String, version: String, build: Int, occurredAt: Date = Date(),
         videoSessionID: String? = nil, tripSessionID: String? = nil, camera: String? = nil,
         kind: String? = nil, result: String? = nil, durationMS: Int64? = nil,
         count: Int64? = nil, bytes: Int64? = nil) throws {
        event_id = UUID().uuidString.lowercased()
        event_type = type
        occurred_at_ms = Int64(occurredAt.timeIntervalSince1970 * 1000)
        app_version = version
        app_build = build
        platform = "ios"
        // Archive IDs use vid_UUID; analytics wire contract allows 36 bytes.
        if let videoSessionID, videoSessionID.hasPrefix("vid_"),
           let uuid = UUID(uuidString: String(videoSessionID.dropFirst(4))) {
            video_session_id = uuid.uuidString.lowercased()
        } else {
            video_session_id = videoSessionID
        }
        trip_session_id = tripSessionID
        self.camera = camera
        self.kind = kind
        self.result = result
        duration_ms = durationMS
        self.count = count
        self.bytes = bytes
        try validate()
    }

    enum ValidationError: Error { case invalidEvent }
    func validate() throws {
        func token(_ value: String?, _ max: Int) -> Bool {
            guard let value else { return true }
            return !value.isEmpty && value.utf8.count <= max &&
                value.utf8.allSatisfy { (65...90).contains($0) || (97...122).contains($0) ||
                    (48...57).contains($0) || $0 == 95 || $0 == 45 || $0 == 46 }
        }
        func inRange(_ value: Int64?, _ max: Int64) -> Bool {
            guard let value else { return true }
            return (0...max).contains(value)
        }
        guard let id = UUID(uuidString: event_id), id.uuidString.lowercased() == event_id,
              Self.allowedTypes.contains(event_type), platform == "ios",
              occurred_at_ms > 0, occurred_at_ms <= 4_102_444_800_000,
              app_build > 0, app_build < 2_147_483_648, token(app_version, 32), token(video_session_id, 36),
              token(trip_session_id, 64), token(kind, 64), token(result, 32),
              camera == nil || camera == "road" || camera == "driver",
              inRange(duration_ms, 604_800_000), inRange(count, 1_000_000_000),
              inRange(bytes, 10_000_000_000_000) else { throw ValidationError.invalidEvent }
    }
}

struct UsageEventBatch: Codable {
    let events: [UsageEvent]
}

struct UsageEventAcknowledgement: Codable {
    let accepted_event_ids: [String]
}

/// All accesses serialized on MainActor. Atomic individual files preserve IDs across restart.
/// Never remove records on timeout, 503, malformed ACK or unrelated ACK.
@MainActor
final class UsageEventStore {
    enum StoreError: Error { case conflictingEvent, invalidAcknowledgement, batchTooLarge }
    private let directory: URL
    private let quarantineDirectory: URL
    private let fm = FileManager.default

    init(directory: URL) throws {
        self.directory = directory
        quarantineDirectory = directory.appendingPathComponent("rejected", isDirectory: true)
        try fm.createDirectory(at: quarantineDirectory, withIntermediateDirectories: true)
        try recoverLocallyQuarantinedEvents()
    }

    /// Older clients compared URL objects, including their base-URL representation.
    /// Their local quarantine used a random UUID filename. Recover only valid events
    /// with that distinct filename convention; server-rejected events keep their ID
    /// filename and must not be replayed automatically.
    private func recoverLocallyQuarantinedEvents() throws {
        for path in try fm.contentsOfDirectory(at: quarantineDirectory, includingPropertiesForKeys: nil)
            where path.pathExtension == "json" {
            let stem = path.deletingPathExtension().lastPathComponent
            guard UUID(uuidString: stem) != nil else { continue }
            guard let data = try? Data(contentsOf: path),
                  let event = try? JSONDecoder().decode(UsageEvent.self, from: data),
                  (try? event.validate()) != nil,
                  stem.lowercased() != event.event_id else { continue }
            // Append is idempotent and checks payload equality. Do not lose data
            // if storage is unavailable or an existing file conflicts.
            do {
                try append(event)
                try fm.removeItem(at: path)
            } catch {
                continue
            }
        }
    }

    private func url(_ id: String) -> URL {
        directory.appendingPathComponent(id).appendingPathExtension("json")
    }

    func append(_ event: UsageEvent) throws {
        try event.validate()
        let path = url(event.event_id)
        if fm.fileExists(atPath: path.path) {
            guard try JSONDecoder().decode(UsageEvent.self, from: Data(contentsOf: path)) == event
            else { throw StoreError.conflictingEvent }
            return
        }
        try JSONEncoder().encode(event).write(to: path, options: .atomic)
    }

    func pending() throws -> [UsageEvent] {
        let paths = try fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        var events: [UsageEvent] = []
        for path in paths where path.pathExtension == "json" {
            let data = try Data(contentsOf: path)
            let event: UsageEvent
            do {
                event = try JSONDecoder().decode(UsageEvent.self, from: data)
                try event.validate()
                // Enumeration is already scoped to directory. Compare canonical
                // filename rather than URL representations (/private/var, base URL).
                guard path.lastPathComponent == event.event_id + ".json" else {
                    throw StoreError.conflictingEvent
                }
            } catch {
                // Preserve malformed records separately; do not block healthy ones.
                try fm.moveItem(at: path, to: quarantineDirectory.appendingPathComponent(UUID().uuidString + ".json"))
                continue
            }
            events.append(event)
        }
        return events.sorted {
            if $0.occurred_at_ms != $1.occurred_at_ms { return $0.occurred_at_ms < $1.occurred_at_ms }
            return $0.event_id < $1.event_id
        }
    }

    func pendingFileCount() throws -> Int {
        try fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil).filter { $0.pathExtension == "json" }.count
    }

    func nextBatch(limit: Int = 100) throws -> [UsageEvent] {
        Array(try pending().prefix(max(0, min(100, limit))))
    }

    static func encodeBatch(_ events: [UsageEvent]) throws -> Data {
        guard (1...100).contains(events.count) else { throw StoreError.batchTooLarge }
        let data = try JSONEncoder().encode(UsageEventBatch(events: events))
        guard data.count <= 256_000 else { throw StoreError.batchTooLarge }
        return data
    }

    @discardableResult
    func applyAcknowledgement(status: Int, data: Data, sent: [UsageEvent]) throws -> Int {
        guard status == 200 else { return 0 }
        let ack = try JSONDecoder().decode(UsageEventAcknowledgement.self, from: data)
        let accepted = Set(ack.accepted_event_ids)
        let sentIDs = Set(sent.map(\.event_id))
        guard accepted.isSubset(of: sentIDs) else { throw StoreError.invalidAcknowledgement }
        var removed = 0
        for event in sent where accepted.contains(event.event_id) {
            let path = url(event.event_id)
            if fm.fileExists(atPath: path.path) {
                try fm.removeItem(at: path)
                removed += 1
            }
        }
        return removed
    }

    func quarantine(_ event: UsageEvent) throws {
        let path = url(event.event_id)
        guard fm.fileExists(atPath: path.path) else { return }
        try fm.moveItem(at: path, to: quarantineDirectory.appendingPathComponent(path.lastPathComponent))
    }

    func clear() throws {
        for path in try fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) {
            try fm.removeItem(at: path)
        }
        try fm.createDirectory(at: quarantineDirectory, withIntermediateDirectories: true)
    }
}


/// Single-batch delivery with EU-confirmed ACKs. Injected transport makes retries testable
/// without sending any synthetic data to the live service.
@MainActor
final class UsageEventDelivery {
    enum Route { case eu, ru }
    enum Outcome: Equatable { case progressed, retry }
    typealias Post = (Route, Data, Bool) async throws -> (Int, Data)
    private let store: UsageEventStore
    private let post: Post

    init(store: UsageEventStore, post: @escaping Post) {
        self.store = store
        self.post = post
    }

    private func request(_ route: Route, _ body: Data) async throws -> (Int, Data) {
        try Task.checkCancellation()
        var response = try await post(route, body, false)
        try Task.checkCancellation()
        if response.0 == 401 {
            response = try await post(route, body, true)
            try Task.checkCancellation()
        }
        return response
    }

    func deliverNext() async throws -> Outcome {
        var batch = try store.nextBatch()
        guard !batch.isEmpty else { return .retry }
        var progressed = false
        // Isolate server-rejected EU requests by splitting; keep rejected singleton
        // records for diagnosis, never blindly discard them.
        while !batch.isEmpty {
            try Task.checkCancellation()
            let body = try UsageEventStore.encodeBatch(batch)
            let eu: (Int, Data)?
            do { eu = try await request(.eu, body) }
            catch is CancellationError { throw CancellationError() }
            catch { eu = nil }
            if let eu, eu.0 == 400 || eu.0 == 413 {
                if batch.count == 1 {
                    try store.quarantine(batch[0])
                    return .progressed
                }
                batch = Array(batch.prefix(max(1, batch.count / 2)))
                continue
            }
            if let eu, eu.0 == 200 {
                let count = try store.applyAcknowledgement(status: eu.0, data: eu.1, sent: batch)
                progressed = count > 0
                let ack = try JSONDecoder().decode(UsageEventAcknowledgement.self, from: eu.1)
                let accepted = Set(ack.accepted_event_ids)
                batch.removeAll { accepted.contains($0.event_id) }
            }
            if batch.isEmpty { return .progressed }
            // Only resend IDs not explicitly acknowledged by EU.
            let ruBody = try UsageEventStore.encodeBatch(batch)
            do {
                let ru = try await request(.ru, ruBody)
                let count = try store.applyAcknowledgement(status: ru.0, data: ru.1, sent: batch)
                progressed = progressed || count > 0
            } catch is CancellationError { throw CancellationError() }
            catch {
                // Transport or protocol failure leaves unconfirmed records durable.
            }
            return progressed ? .progressed : .retry
        }
        return progressed ? .progressed : .retry
    }
}


/// Main-actor lifecycle coordination, independent of the driving telemetry queue.
/// First-party analytics default on, matching Android. Persist explicit opt-out.
@MainActor
final class UsageAnalytics: NSObject, ObservableObject {
    static let shared = UsageAnalytics()
    private static let consentKey = "usage_analytics_opt_in_v1"
    static func enabledPreference(_ defaults: UserDefaults = .standard) -> Bool {
        guard defaults.object(forKey: consentKey) != nil else { return true }
        return defaults.bool(forKey: consentKey)
    }

    @Published private(set) var isEnabled = enabledPreference()
    @Published private(set) var storageError = false

    private var store: UsageEventStore?
    private var deviceID = ""
    private var worker: Task<Void, Never>?
    private var generation = UUID()
    private(set) var consentEpoch = UUID()
    private var monitor: NWPathMonitor?
    private var lastPhase: String?
    private var lastVersion: String?
    private let maxPendingEvents = 10_000
    private var observedPermissions: [String: String] = [:]
    private var exitMetricsSubscribed = false
    private let exitMetricsStartKey = "usage_exit_metrics_start_v1"
    private let exitMetricsSeenKey = "usage_exit_metrics_seen_v1"

    // Report permission state changes, not repeated calls to already-granted APIs.
    // The initial resolved status is a snapshot; undetermined states are omitted.
    func observePermission(_ kind: String, granted: Bool) {
        guard isEnabled else { return }
        let result = granted ? "granted" : "denied"
        guard observedPermissions[kind] != result else { return }
        if record("permission_result", kind: kind, result: result) {
            observedPermissions[kind] = result
        }
    }

    func observePermissions(location: CLAuthorizationStatus, precise: Bool) {
        guard isEnabled else { return }
        if location != .notDetermined {
            observePermission("ACCESS_FINE_LOCATION", granted: precise && (location == .authorizedAlways || location == .authorizedWhenInUse))
            observePermission("ACCESS_BACKGROUND_LOCATION", granted: location == .authorizedAlways)
        }
        let motion = CMMotionActivityManager.authorizationStatus()
        if motion != .notDetermined {
            observePermission("ACTIVITY_RECOGNITION", granted: motion == .authorized)
        }
        for (kind, media) in [("CAMERA", AVMediaType.video), ("RECORD_AUDIO", AVMediaType.audio)] {
            let status = AVCaptureDevice.authorizationStatus(for: media)
            if status != .notDetermined { observePermission(kind, granted: status == .authorized) }
        }
        let photos = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        if photos != .notDetermined {
            observePermission("photo_add_only", granted: photos == .authorized || photos == .limited)
        }
    }

    private func startExitMetrics() {
        guard !exitMetricsSubscribed else { return }
        let defaults = UserDefaults.standard
        if defaults.object(forKey: exitMetricsStartKey) == nil {
            defaults.set(Date(), forKey: exitMetricsStartKey)
        }
        exitMetricsSubscribed = true
        MXMetricManager.shared.add(self)
    }

    private func stopExitMetrics() {
        if exitMetricsSubscribed { MXMetricManager.shared.remove(self) }
        exitMetricsSubscribed = false
        UserDefaults.standard.removeObject(forKey: exitMetricsStartKey)
        UserDefaults.standard.removeObject(forKey: exitMetricsSeenKey)
        observedPermissions.removeAll()
    }

    // MetricKit counts are OS aggregates, not individual exit timestamps.
    // Record bounded counts per reason with a distinct iOS kind and deduplicate
    // repeated deliveries. Exclude windows predating collection/consent.
    private func receiveExitMetrics(_ payloads: [MXMetricPayload]) {
        guard isEnabled, exitMetricsSubscribed,
              let start = UserDefaults.standard.object(forKey: exitMetricsStartKey) as? Date else { return }
        var seen = UserDefaults.standard.stringArray(forKey: exitMetricsSeenKey) ?? []
        for payload in payloads where payload.timeStampBegin >= start {
            guard let exit = payload.applicationExitMetrics else { continue }
            let f = exit.foregroundExitData
            let b = exit.backgroundExitData
            let counts: [(String, Int)] = [
                ("ios_foreground_normal", f.cumulativeNormalAppExitCount),
                ("ios_foreground_memory_limit", f.cumulativeMemoryResourceLimitExitCount),
                ("ios_foreground_bad_access", f.cumulativeBadAccessExitCount),
                ("ios_foreground_abnormal", f.cumulativeAbnormalExitCount),
                ("ios_foreground_illegal_instruction", f.cumulativeIllegalInstructionExitCount),
                ("ios_foreground_watchdog", f.cumulativeAppWatchdogExitCount),
                ("ios_background_normal", b.cumulativeNormalAppExitCount),
                ("ios_background_memory_limit", b.cumulativeMemoryResourceLimitExitCount),
                ("ios_background_cpu_limit", b.cumulativeCPUResourceLimitExitCount),
                ("ios_background_memory_pressure", b.cumulativeMemoryPressureExitCount),
                ("ios_background_bad_access", b.cumulativeBadAccessExitCount),
                ("ios_background_abnormal", b.cumulativeAbnormalExitCount),
                ("ios_background_illegal_instruction", b.cumulativeIllegalInstructionExitCount),
                ("ios_background_watchdog", b.cumulativeAppWatchdogExitCount),
                ("ios_background_locked_file", b.cumulativeSuspendedWithLockedFileExitCount),
                ("ios_background_task_timeout", b.cumulativeBackgroundTaskAssertionTimeoutExitCount)
            ]
            for (kind, count) in counts where count > 0 {
                let key = "\(payload.timeStampBegin.timeIntervalSince1970):\(payload.timeStampEnd.timeIntervalSince1970):\(kind)"
                guard !seen.contains(key) else { continue }
                if record("app_exit_detected", kind: kind, result: "aggregate", count: Int64(count)) {
                    seen.append(key)
                    UserDefaults.standard.set(Array(seen.suffix(1024)), forKey: exitMetricsSeenKey)
                }
            }
        }
    }
    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 8
        config.timeoutIntervalForResource = 15
        config.waitsForConnectivity = false
        config.httpMaximumConnectionsPerHost = 1
        return URLSession(configuration: config)
    }()

    private func openStore() throws -> UsageEventStore {
        if let store { return store }
        var directory = try FileManager.default.url(for: .applicationSupportDirectory,
            in: .userDomainMask, appropriateFor: nil, create: true)
            .appendingPathComponent("DriveTelemetryUsageAnalytics-v1", isDirectory: true)
        let opened = try UsageEventStore(directory: directory)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        store = opened
        return opened
    }

    func configure(deviceID: String) {
        self.deviceID = deviceID
        if isEnabled {
            startMonitoring()
            startExitMetrics()
            observeVersion()
            kick()
        } else {
            stopExitMetrics()
            // Complete opt-out cleanup if the process was killed during an earlier purge.
            do { try openStore().clear(); storageError = false }
            catch { storageError = true }
        }
    }

    func setEnabled(_ enabled: Bool) {
        guard isEnabled != enabled else { return }
        consentEpoch = UUID()
        isEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: Self.consentKey)
        if enabled {
            // A previously failed opt-out must not resurrect stale analytics.
            if storageError {
                do { try openStore().clear(); storageError = false }
                catch {
                    isEnabled = false
                    UserDefaults.standard.set(false, forKey: Self.consentKey)
                    return
                }
            }
            lastPhase = nil
            lastVersion = nil
            startMonitoring()
            startExitMetrics()
            record("analytics_enabled")
            observeVersion()
            phaseChanged("app_foreground")
        } else {
            stopExitMetrics()
            generation = UUID()
            worker?.cancel()
            worker = nil
            monitor?.cancel()
            monitor = nil
            lastPhase = nil
            lastVersion = nil
            do { try openStore().clear(); storageError = false }
            catch { storageError = true }
        }
    }

    func phaseChanged(_ type: String) {
        guard isEnabled, type != lastPhase else { return }
        lastPhase = type
        record(type)
    }

    private func observeVersion() {
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "0"
        let key = version + "." + build
        guard lastVersion != key else { return }
        if record("app_version_observed") { lastVersion = key }
    }

    @discardableResult
    func record(_ type: String, videoSessionID: String? = nil, tripSessionID: String? = nil,
                camera: String? = nil, kind: String? = nil, result: String? = nil,
                durationMS: Int64? = nil, count: Int64? = nil, bytes: Int64? = nil) -> Bool {
        guard isEnabled else { return false }
        do {
            let store = try openStore()
            guard try store.pendingFileCount() < maxPendingEvents else {
                storageError = true
                kick()
                return false
            }
            let event = try UsageEvent(type: type,
                version: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0",
                build: Int(Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "") ?? 0,
                videoSessionID: videoSessionID, tripSessionID: tripSessionID, camera: camera,
                kind: kind, result: result, durationMS: durationMS, count: count, bytes: bytes)
            try store.append(event)
            storageError = false
            kick()
            return true
        } catch {
            storageError = true
            return false
        }
    }

    private func startMonitoring() {
        guard monitor == nil else { return }
        let m = NWPathMonitor()
        m.pathUpdateHandler = { path in
            guard path.status == .satisfied else { return }
            Task { @MainActor in UsageAnalytics.shared.kick() }
        }
        monitor = m
        m.start(queue: DispatchQueue(label: "drivetelemetry.usage.network"))
    }

    private func kick() {
        guard isEnabled, worker == nil, !deviceID.isEmpty else { return }
        let epoch = generation
        worker = Task { [weak self] in
            guard let self else { return }
            defer { if self.generation == epoch { self.worker = nil } }
            while self.isEnabled && self.generation == epoch && !Task.isCancelled {
                do {
                    let store = try self.openStore()
                    guard try store.pendingFileCount() > 0 else { return }
                    let delivery = UsageEventDelivery(store: store) { [weak self] route, body, refresh in
                        guard let self, self.isEnabled, self.generation == epoch else { throw CancellationError() }
                        return try await self.post(route, body: body, refresh: refresh, epoch: epoch)
                    }
                    let outcome = try await delivery.deliverNext()
                    if outcome == .progressed { continue }
                } catch is CancellationError { return }
                catch { self.storageError = true }
                // Retry using one cancellable task. iOS may suspend it while backgrounded.
                do { try await Task.sleep(nanoseconds: 15_000_000_000) }
                catch { return }
            }
        }
    }

    private func post(_ route: UsageEventDelivery.Route, body: Data, refresh: Bool,
                      epoch: UUID) async throws -> (Int, Data) {
        try Task.checkCancellation()
        if refresh { AuthManager.shared.clearToken() }
        let network = NetworkManager.shared
        let bearer = try await network.ensureBearerWithFallback(deviceId: deviceID)
        try Task.checkCancellation()
        guard isEnabled, generation == epoch else { throw CancellationError() }
        let base = route == .eu ? network.euBaseURL : network.ruBaseURL
        var request = URLRequest(url: base.appendingPathComponent("app/events"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("Bearer " + bearer, forHTTPHeaderField: "Authorization")
        request.httpBody = body
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (http.statusCode, data)
    }
}


extension Notification.Name {
    static let telemetryQueuePressure = Notification.Name("telemetryQueuePressure")
}

/// Eligibility is independent for each persisted packet; a failed oldest
/// packet cannot block a newer one. IDs never change during retry.
struct TelemetryRetrySchedule {
    private var deadlines: [String: Date] = [:]
    private var failures: [String: Int] = [:]

    func firstReadyIndex(ids: [String], now: Date) -> Int? {
        ids.firstIndex { (deadlines[$0] ?? .distantPast) <= now }
    }

    func nextWake(ids: [String]) -> Date? {
        ids.compactMap { deadlines[$0] }.min()
    }

    mutating func deferRetry(id: String, now: Date) {
        let count = min(4, (failures[id] ?? 0) + 1)
        failures[id] = count
        let delay = min(60.0, 10.0 * pow(2.0, Double(count - 1)))
        deadlines[id] = now.addingTimeInterval(delay)
    }

    mutating func acknowledge(id: String) {
        deadlines.removeValue(forKey: id)
        failures.removeValue(forKey: id)
    }

    mutating func reset() {
        deadlines.removeAll()
        failures.removeAll()
    }
}

/// Operational measurements are aggregated only while a trip is observed.
/// No coordinates, raw sensor samples, SSIDs or battery identifiers leave this module.
struct OperationalUsageTracker {
    struct Event: Equatable {
        let type: String
        var kind: String? = nil
        var result: String? = nil
        var durationMS: Int64? = nil
        var count: Int64? = nil
    }
    private var lastTick: TimeInterval?
    private var gps: (String, TimeInterval)?
    private var network: (String, TimeInterval)?
    private var thermal: String?
    private var battery: (Double, Bool, TimeInterval)?
    private var drain = 0.0
    private var measured: TimeInterval = 0

    static func gpsState(age: TimeInterval?, accuracy: Double?) -> String {
        guard let age, age.isFinite, (-5...15).contains(age),
              let accuracy, accuracy.isFinite, accuracy >= 0 else { return "fix_missing" }
        return accuracy > 100 ? "poor_accuracy" : "fix_available"
    }

    static func networkState(pathStatus: String?) -> String {
        switch pathStatus {
        case "satisfied": return "not_validated"
        case "unsatisfied", "requires_connection": return "unavailable"
        default: return "unknown"
        }
    }

    private func ms(_ seconds: TimeInterval) -> Int64 {
        Int64(min(604800, max(0, seconds)) * 1000)
    }

    private mutating func flushStates(at now: TimeInterval) -> [Event] {
        var events: [Event] = []
        if let gps {
            events.append(Event(type: "gps_state_duration", kind: gps.0, durationMS: ms(now - gps.1)))
        }
        if let network {
            events.append(Event(type: "network_state_duration", kind: network.0, durationMS: ms(now - network.1)))
        }
        if measured > 0 {
            events.append(Event(type: "battery_discharge", kind: "net_basis_points",
                                durationMS: ms(measured), count: Int64((max(0, drain) * 10000).rounded())))
        }
        gps = nil
        network = nil
        thermal = nil
        battery = nil
        drain = 0
        measured = 0
        return events
    }

    mutating func tick(now: TimeInterval, gps nextGPS: String, network nextNetwork: String,
                       thermal nextThermal: String, batteryLevel: Double?, charging: Bool?) -> [Event] {
        guard now.isFinite else { return [] }
        var events: [Event] = []
        if let last = lastTick {
            if now - last < 5 && now >= last { return [] }
            // iOS suspension is not observed coverage. Never claim a GPS/network
            // state or battery measurement for a long unobserved gap.
            if now - last > 15 || now < last { events += flushStates(at: last) }
        }
        lastTick = now
        if gps?.0 != nextGPS {
            if let gps {
                events.append(Event(type: "gps_state_duration", kind: gps.0, durationMS: ms(now - gps.1)))
            }
            gps = (nextGPS, now)
            events.append(Event(type: "gps_state_changed", kind: nextGPS))
        }
        if network?.0 != nextNetwork {
            if let network {
                events.append(Event(type: "network_state_duration", kind: network.0, durationMS: ms(now - network.1)))
            }
            network = (nextNetwork, now)
            events.append(Event(type: "network_state_changed", kind: nextNetwork))
        }
        if thermal != nextThermal {
            thermal = nextThermal
            // iOS and Android thermal enums differ. Keep platform-specific semantics.
            events.append(Event(type: "thermal_status", kind: "ios_thermal_state", result: nextThermal))
        }
        if let level = batteryLevel, level.isFinite, (0...1).contains(level), let charging {
            if let previous = battery, !previous.1, !charging {
                drain += previous.0 - level
                measured += max(0, now - previous.2)
            }
            battery = (level, charging, now)
        } else {
            battery = nil
        }
        return events
    }

    mutating func end(now: TimeInterval) -> [Event] {
        guard let last = lastTick else { return [] }
        let end = now >= last && now - last <= 5 ? now : last
        let events = flushStates(at: end)
        lastTick = nil
        return events
    }
}

@MainActor
final class OperationalUsage {
    private var trip: String?
    private var consentEpoch: UUID?
    private var tracker = OperationalUsageTracker()
    private var fixAt: Date?
    private var accuracy: Double?
    private var pathStatus: String?

    func begin(sessionID: String) {
        trip = sessionID
        consentEpoch = UsageAnalytics.shared.consentEpoch
        tracker = OperationalUsageTracker()
        fixAt = nil
        accuracy = nil
        pathStatus = nil
    }

    private func refreshConsent() -> Bool {
        let analytics = UsageAnalytics.shared
        if consentEpoch != analytics.consentEpoch {
            consentEpoch = analytics.consentEpoch
            tracker = OperationalUsageTracker()
            fixAt = nil
            accuracy = nil
            pathStatus = nil
        }
        return analytics.isEnabled
    }

    func observeFix(sessionID: String, timestamp: Date, accuracy: Double) {
        guard trip == sessionID, refreshConsent() else { return }
        fixAt = timestamp
        self.accuracy = accuracy
    }

    func observeNetwork(sessionID: String, status: String) {
        guard trip == sessionID, refreshConsent() else { return }
        pathStatus = status
    }

    func tick(sessionID: String) {
        guard trip == sessionID, refreshConsent() else { return }
        let battery = UIDevice.current
        let charging: Bool?
        switch battery.batteryState {
        case .unplugged: charging = false
        case .charging, .full: charging = true
        default: charging = nil
        }
        let thermal: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: thermal = "nominal"
        case .fair: thermal = "fair"
        case .serious: thermal = "serious"
        case .critical: thermal = "critical"
        @unknown default: thermal = "unknown"
        }
        let events = tracker.tick(now: ProcessInfo.processInfo.systemUptime,
            gps: OperationalUsageTracker.gpsState(age: fixAt.map { Date().timeIntervalSince($0) }, accuracy: accuracy),
            network: OperationalUsageTracker.networkState(pathStatus: pathStatus),
            thermal: thermal, batteryLevel: Double(battery.batteryLevel), charging: charging)
        emit(events, sessionID: sessionID)
    }

    func end(sessionID: String) {
        guard trip == sessionID else { return }
        if refreshConsent() {
            emit(tracker.end(now: ProcessInfo.processInfo.systemUptime), sessionID: sessionID)
        }
        trip = nil
        fixAt = nil
        accuracy = nil
        pathStatus = nil
        tracker = OperationalUsageTracker()
    }

    private func emit(_ events: [OperationalUsageTracker.Event], sessionID: String) {
        for e in events {
            UsageAnalytics.shared.record(e.type, tripSessionID: sessionID, kind: e.kind,
                result: e.result, durationMS: e.durationMS, count: e.count)
        }
    }
}
struct DmsWindow {
    private(set) var startedAt: TimeInterval
    private(set) var frames: Int64 = 0
    private(set) var covered: TimeInterval = 0
    private(set) var faceCovered: TimeInterval = 0
    private var lastFrame: TimeInterval?
    private var lastFace = false
    private var episodes = Set<String>()

    init(startedAt: TimeInterval) { self.startedAt = startedAt }

    mutating func observe(at now: TimeInterval, face: Bool, active: Set<String>) -> Set<String> {
        guard now >= startedAt else { return [] }
        if let lastFrame, now < lastFrame { return [] }
        if let lastFrame {
            let delta = now - lastFrame
            if delta <= 1 {
                covered += delta
                if lastFace { faceCovered += delta }
            }
        }
        lastFrame = now
        lastFace = face
        frames += 1
        let actual = face ? active : ["face_missing"]
        let rising = actual.subtracting(episodes)
        episodes = actual
        return rising
    }

    mutating func rollover(at now: TimeInterval) -> (Int64, Int64, Int64, Int64) {
        let duration = max(0, min(604800, now - startedAt))
        let result = (Int64(duration * 1000), Int64(min(duration, covered) * 1000),
                      Int64(min(duration, faceCovered) * 1000), frames)
        startedAt = now
        frames = 0
        covered = 0
        faceCovered = 0
        lastFrame = nil
        lastFace = false
        // Preserve rising-edge state across windows.
        return result
    }
}

@MainActor
final class DmsUsageTracker {
    struct AlertRef {
        let video: String
        let trip: String?
        let kind: String
        let consent: UUID
    }
    private var video: String?
    private var trip: String?
    private var full = false
    private var window: DmsWindow?
    private var epoch: UUID?
    private let analytics = UsageAnalytics.shared

    func begin(video: String, trip: String?, full: Bool) {
        end()
        self.video = video
        self.trip = trip
        self.full = full
        epoch = nil
        _ = prepare(at: ProcessInfo.processInfo.systemUptime)
    }

    private func prepare(at now: TimeInterval) -> Bool {
        guard video != nil else { return false }
        if epoch != analytics.consentEpoch {
            epoch = analytics.consentEpoch
            window = nil
        }
        guard analytics.isEnabled else { window = nil; return false }
        if window == nil {
            window = DmsWindow(startedAt: now)
            emit("dms_mode", kind: full ? "full" : "off")
        }
        return true
    }

    func updateTrip(_ next: String?) {
        guard video != nil, trip != next else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if prepare(at: now) { flush(at: now) }
        trip = next
        window = analytics.isEnabled ? DmsWindow(startedAt: now) : nil
    }

    func frame(at captured: TimeInterval, face: Bool, active: Set<String> = []) {
        let now = ProcessInfo.processInfo.systemUptime
        guard full, prepare(at: now), let start = window?.startedAt, captured >= start else { return }
        if captured - start >= 30 { flush(at: captured) }
        let rising = window?.observe(at: captured, face: face, active: active) ?? []
        for kind in rising.sorted() {
            emit("dms_detector_triggered", kind: kind, count: 1)
        }
    }

    func flushIfDue() {
        let now = ProcessInfo.processInfo.systemUptime
        guard prepare(at: now), let start = window?.startedAt, now - start >= 30 else { return }
        flush(at: now)
    }

    private func flush(at now: TimeInterval) {
        guard let (duration, analysis, face, frames) = window?.rollover(at: now), duration > 0 else { return }
        emit("dms_window", kind: full ? "full" : "off", duration: duration)
        emit("dms_analysis_coverage", duration: analysis, count: frames)
        emit("dms_face_coverage", duration: face)
    }

    func end() {
        if video != nil, epoch == analytics.consentEpoch, analytics.isEnabled {
            flush(at: ProcessInfo.processInfo.systemUptime)
            emit("dms_ended")
        }
        video = nil
        trip = nil
        window = nil
        full = false
        epoch = nil
    }

    func alertRef(kind: String) -> AlertRef? {
        guard full, prepare(at: ProcessInfo.processInfo.systemUptime), let video else { return nil }
        return AlertRef(video: video, trip: trip, kind: kind, consent: analytics.consentEpoch)
    }

    func alert(_ ref: AlertRef?, result: String) {
        guard let ref, analytics.isEnabled, ref.consent == analytics.consentEpoch else { return }
        analytics.record("dms_alert", videoSessionID: ref.video, tripSessionID: ref.trip,
                         camera: "driver", kind: ref.kind, result: result)
    }

    private func emit(_ type: String, kind: String? = nil, duration: Int64? = nil, count: Int64? = nil) {
        guard let video else { return }
        analytics.record(type, videoSessionID: video, tripSessionID: trip,
                         camera: "driver", kind: kind, durationMS: duration, count: count)
    }
}
enum TripCompletionPolicy {
    static func reportComplete(expected: Int?, received: Int, missing: Int?, maxSeq: Int?) -> Bool {
        guard received > 0, (missing ?? 0) == 0 else { return false }
        if let expected, expected > 0 {
            guard received >= expected else { return false }
            if let maxSeq, maxSeq < expected - 1 { return false }
        }
        return true
    }

    static func coverage(expected: Int, acknowledged: Int, received: Int,
                         missing: Int?, maxSeq: Int?, queued: Bool) -> Double {
        guard expected > 0 else { return 0 }
        let fraction = max(0, min(1, Double(min(acknowledged, received)) / Double(expected)))
        if queued || !reportComplete(expected: expected, received: received, missing: missing, maxSeq: maxSeq) {
            return min(0.99, fraction)
        }
        return fraction
    }
}

extension UsageAnalytics: MXMetricManagerSubscriber {
    nonisolated func didReceive(_ payloads: [MXMetricPayload]) {
        Task { @MainActor in self.receiveExitMetrics(payloads) }
    }
}
