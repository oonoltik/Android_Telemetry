import Foundation
import CoreMotion
import CoreLocation

extension Notification.Name {
    static let manualTripAutoFinishDidTrigger = Notification.Name("manualTripAutoFinishDidTrigger")
}

// Non-vehicle walking/running/cycling still require consecutive valid GPS.
// Stationary evidence uses actual IMU heartbeats and a positive stationary
// classification or corroborated stable position. Missing speed is not zero.
struct ManualFinishEvidence {
    enum Activity: String {
        case stationary, walking, running, cycling
        var threshold: TimeInterval { self == .stationary ? 3600 : 180 }
        func permits(speed: Double) -> Bool {
            switch self {
            case .stationary: return speed <= 1
            case .walking: return (0.3...2.5).contains(speed)
            case .running: return (0.7...6).contains(speed)
            case .cycling: return (1...12).contains(speed)
            }
        }
    }
    struct Decision {
        let activity: Activity
        let since: Date
    }
    private var stillness = StationaryFinishEvidence()
    mutating func observeMotion(accelerationG: Double, rotationRad: Double, now: Date, suppressed: Bool = false) -> Decision? {
        if suppressed { stillness.reset("dashcam_active"); return nil }
        guard let since = stillness.observeMotion(accelerationG: accelerationG, rotationRad: rotationRad, now: now) else { return nil }
        return Decision(activity: .stationary, since: since)
    }
    var stationaryDiagnostic: String { stillness.diagnostic }
    var stationaryDiagnosticReason: String { stillness.diagnosticReason }
    mutating func resetStationary(_ reason: String) { stillness.reset(reason) }
    private var activity: Activity?
    private var activityObserved: Date?
    private var since: Date?
    private var last: Date?
    private var anchor: CLLocation?
    mutating func resetCandidate() { since = nil; last = nil; anchor = nil }
    mutating func observeActivity(_ kind: Activity?, highConfidence: Bool, observed: Date, automotive: Bool = false) {
        stillness.observeActivity(stationary: kind == .stationary && highConfidence, moving: automotive || (kind != nil && kind != .stationary), at: observed)
        let next = highConfidence ? kind : nil
        if let prior = activityObserved, observed < prior { return }
        if activity != next || next == nil { resetCandidate() }
        activity = next
        activityObserved = observed
    }
    mutating func observeFix(_ fix: CLLocation, now: Date, suppressed: Bool = false) -> Decision? {
        if suppressed { stillness.reset("dashcam_active"); resetCandidate(); return nil }
        stillness.observeFix(fix, now: now)
        guard let activity, activity != .stationary, let observed = activityObserved,
              now.timeIntervalSince(observed) >= 0,
              (-1...5).contains(now.timeIntervalSince(fix.timestamp)),
              fix.horizontalAccuracy.isFinite, (0...50).contains(fix.horizontalAccuracy),
              fix.speedAccuracy.isFinite, (0...1.5).contains(fix.speedAccuracy),
              fix.speed.isFinite, fix.speed >= 0,
              activity.permits(speed: fix.speed) else {
            resetCandidate(); return nil
        }
        if let last, fix.timestamp <= last { return nil }
        if let last, fix.timestamp.timeIntervalSince(last) > 20 { resetCandidate() }
        if since == nil { since = fix.timestamp; anchor = fix }
        last = fix.timestamp
        guard let since, fix.timestamp.timeIntervalSince(since) >= activity.threshold else { return nil }
        // For moving non-vehicle classifications require a recent high-confidence
        // motion observation as well as consistent GPS at the decision boundary.
        guard now.timeIntervalSince(observed) <= 120 else { return nil }
        return Decision(activity: activity, since: since)
    }
}

// Stationary evidence is evaluated even when CoreLocation has no new fix.
// No motion-sensor heartbeat = no elapsed credit. A quiet IMU alone cannot
// distinguish rest from constant-velocity travel.
struct StationaryFinishEvidence {
    private var since: Date?
    private var lastMotion: Date?
    private var lastActivity: Date?
    private var stationaryClassified = false
    private var movingClassified = false
    private var anchor: CLLocation?
    private var lastFix: CLLocation?
    private var stableSince: Date?
    private var movingFixes = 0
    private var lastMovingFix: Date?
    private var lastSuspectMovingFix: Date?
    private var lastStableFix: Date?
    private var reason = "waiting_for_evidence"
    private var lastResetReason = "none"
    private var resetCount = 0

    var diagnosticReason: String { reason }
    var diagnostic: String {
        let elapsed = since.flatMap { start in lastMotion.map { max(0, Int($0.timeIntervalSince(start))) } } ?? 0
        return "state=\(reason) stationary_sec=\(elapsed) last_reset=\(lastResetReason) resets=\(resetCount)"
    }

    mutating func reset(_ why: String) {
        if since != nil { lastResetReason = why; resetCount += 1 }
        since = nil; lastMotion = nil; reason = why
    }

    mutating func observeActivity(stationary: Bool, moving: Bool, at: Date) {
        if let lastActivity, at < lastActivity { return }
        lastActivity = at
        if moving {
            stationaryClassified = false; movingClassified = true
            anchor = nil; stableSince = nil; lastFix = nil
            reset("activity_moving")
        } else if stationary {
            stationaryClassified = true; movingClassified = false
        } else {
            // Unknown isn't affirmative evidence and cannot clear a vehicle veto.
            stationaryClassified = false
        }
    }

    mutating func observeFix(_ fix: CLLocation, now: Date) {
        guard (-1...5).contains(now.timeIntervalSince(fix.timestamp)),
              CLLocationCoordinate2DIsValid(fix.coordinate),
              fix.horizontalAccuracy.isFinite, (0...50).contains(fix.horizontalAccuracy) else { return }
        if let lastFix, fix.timestamp <= lastFix.timestamp { return }
        let previous = lastFix
        lastFix = fix
        if let previous, fix.timestamp.timeIntervalSince(previous.timestamp) > 120 {
            anchor = nil; stableSince = nil
        }
        let reliableSpeed = fix.speed.isFinite && fix.speed >= 0 &&
            fix.speedAccuracy.isFinite && (0...2).contains(fix.speedAccuracy)
        if reliableSpeed && fix.speed - 2 * fix.speedAccuracy > 1.5 {
            if let lastSuspectMovingFix, fix.timestamp.timeIntervalSince(lastSuspectMovingFix) <= 20 { movingFixes += 1 }
            else { movingFixes = 1 }
            lastSuspectMovingFix = fix.timestamp
            // A single suspect speed is not sufficient; two actual fixes veto.
            if movingFixes >= 2 { lastMovingFix = fix.timestamp; anchor = nil; stableSince = nil; lastStableFix = nil; reset("gps_moving") }
            return
        }
        movingFixes = 0
        if let anchor {
            let tolerance = max(35, min(100, 2 * (anchor.horizontalAccuracy + fix.horizontalAccuracy)))
            if fix.distance(from: anchor) > tolerance {
                self.anchor = fix; stableSince = fix.timestamp; lastStableFix = nil
                lastMovingFix = fix.timestamp
                reset("gps_displacement")
            } else { lastStableFix = fix.timestamp }
        } else {
            anchor = fix; stableSince = fix.timestamp; lastStableFix = nil
        }
    }

    mutating func observeMotion(accelerationG: Double, rotationRad: Double, now: Date) -> Date? {
        guard accelerationG.isFinite, rotationRad.isFinite,
              accelerationG >= 0, rotationRad >= 0 else { reset("imu_unavailable"); return nil }
        if let lastMotion, now <= lastMotion { return nil }
        if let lastMotion, now.timeIntervalSince(lastMotion) > 5 { reset("imu_gap") }
        guard accelerationG <= 0.04, rotationRad <= 0.08 else { reset("imu_motion"); return nil }
        guard !movingClassified else { reset("activity_moving"); return nil }
        if let lastMovingFix, now.timeIntervalSince(lastMovingFix) < 120 {
            reset("recent_gps_movement"); return nil
        }
        let stablePosition = stableSince.flatMap { start in lastStableFix.map { $0.timeIntervalSince(start) >= 30 } } == true &&
            lastStableFix.map { (-1...120).contains(now.timeIntervalSince($0)) } == true
        guard stationaryClassified || stablePosition else { reset("no_positive_stationary_evidence"); return nil }
        if since == nil { since = now }
        lastMotion = now; reason = stationaryClassified ? "stationary_imu_activity" : "stationary_imu_position"
        guard let since, now.timeIntervalSince(since) >= 3600 else { return nil }
        return since
    }
}

// Use two actual, ordered GPS fixes and reject noise, stale jumps and
// implausible segments. Never turn missing speed into zero or add raw drift.
enum ConfirmedGPSDistance {
    static func segmentMeters(_ a: CLLocation, _ b: CLLocation) -> Double {
        let dt = b.timestamp.timeIntervalSince(a.timestamp)
        guard (0.05...15).contains(dt), CLLocationCoordinate2DIsValid(a.coordinate),
              CLLocationCoordinate2DIsValid(b.coordinate) else { return 0 }
        for f in [a,b] {
            guard f.horizontalAccuracy.isFinite, (0...50).contains(f.horizontalAccuracy),
                  f.speed.isFinite, f.speed >= 0,
                  f.speedAccuracy.isFinite, (0...3).contains(f.speedAccuracy) else { return 0 }
        }
        guard a.speed - a.speedAccuracy >= 0.8, b.speed - b.speedAccuracy >= 0.8,
              max(a.speed,b.speed) >= 1.5 else { return 0 }
        let d = a.distance(from: b)
        let noise = max(1, min(6, min(a.horizontalAccuracy,b.horizontalAccuracy) * 0.25))
        let expected = (a.speed + b.speed) * 0.5 * dt
        guard d.isFinite, d >= noise, d <= 70 * dt,
              abs(d - expected) <= max(8, expected * 0.65 + a.horizontalAccuracy + b.horizontalAccuracy) else { return 0 }
        return d
    }
}

@MainActor
final class ManualTripAutoFinish {
    var suppressAutoFinishWhileDashcamActive = false {
        didSet { if suppressAutoFinishWhileDashcamActive { evidence.resetCandidate(); evidence.resetStationary("dashcam_active") } }
    }
    private let motion = CMMotionActivityManager()
    private let queue = OperationQueue()
    private var evidence = ManualFinishEvidence()
    private var isRunning = false
    private var generation = UUID()
    private var onAutoStop: ((ManualFinishEvidence.Decision) -> Void)?
    private var lastDiagnostic = ""
    private var lastDiagnosticAt = Date.distantPast

    func start(onAutoStop: @escaping (ManualFinishEvidence.Decision) -> Void) {
        guard !isRunning else { return }
        isRunning = true
        evidence = ManualFinishEvidence()
        generation = UUID()
        let current = generation
        self.onAutoStop = onAutoStop
        lastDiagnostic = ""; lastDiagnosticAt = .distantPast
        queue.name = "ManualTripAutoFinish.ActivityQueue"
        guard CMMotionActivityManager.isActivityAvailable() else { return }
        motion.startActivityUpdates(to: queue) { [weak self] activity in
            guard let activity else { return }
            let observed = Date()
            let kind: ManualFinishEvidence.Activity?
            if activity.automotive || activity.unknown { kind = nil }
            else if activity.cycling { kind = .cycling }
            else if activity.running { kind = .running }
            else if activity.walking { kind = .walking }
            else if activity.stationary { kind = .stationary }
            else { kind = nil }
            let high = activity.confidence == .high
            Task { @MainActor [weak self] in
                guard let self, self.isRunning, self.generation == current else { return }
                self.evidence.observeActivity(kind, highConfidence: high, observed: observed, automotive: activity.automotive)
            }
        }
    }

    func observeLocation(_ fix: CLLocation) {
        guard isRunning else { return }
        let decision = evidence.observeFix(fix, now: Date(), suppressed: suppressAutoFinishWhileDashcamActive)
        logDiagnostic()
        if let decision { confirm(decision) }
    }

    func observeMotion(accelerationG: Double, rotationRad: Double, at: Date) {
        guard isRunning, (-1...3).contains(Date().timeIntervalSince(at)) else { return }
        let decision = evidence.observeMotion(accelerationG: accelerationG, rotationRad: rotationRad,
                                              now: at, suppressed: suppressAutoFinishWhileDashcamActive)
        logDiagnostic()
        if let decision { confirm(decision) }
    }

    private func logDiagnostic() {
        let now = Date()
        let diagnostic = evidence.stationaryDiagnostic
        // At most once per minute for repeated noise; state transitions are bounded too.
        if (evidence.stationaryDiagnosticReason != lastDiagnostic && now.timeIntervalSince(lastDiagnosticAt) >= 10)
            || now.timeIntervalSince(lastDiagnosticAt) >= 60 {
            FileLogger.shared.log("[MANUAL_STILLNESS] \(diagnostic)")
            lastDiagnostic = evidence.stationaryDiagnosticReason; lastDiagnosticAt = now
        }
    }

    private func confirm(_ decision: ManualFinishEvidence.Decision) {
        let callback = onAutoStop
        stop()
        FileLogger.shared.log("[MANUAL_AUTO_FINISH] confirmed activity=\(decision.activity.rawValue) threshold_sec=\(Int(decision.activity.threshold))")
        callback?(decision)
    }

    func stop() {
        isRunning = false
        generation = UUID()
        onAutoStop = nil
        evidence = ManualFinishEvidence()
        motion.stopActivityUpdates()
    }
}
