import Foundation
import CoreMotion
import CoreLocation

extension Notification.Name {
    static let manualTripAutoFinishDidTrigger = Notification.Name("manualTripAutoFinishDidTrigger")
}

// Evidence is accrued only from consecutive valid GPS observations, never
// from wall-clock time alone, an unknown classifier, or missing speed.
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
    private var activity: Activity?
    private var activityObserved: Date?
    private var since: Date?
    private var last: Date?
    private var anchor: CLLocation?
    mutating func resetCandidate() { since = nil; last = nil; anchor = nil }
    mutating func observeActivity(_ kind: Activity?, highConfidence: Bool, observed: Date) {
        let next = highConfidence ? kind : nil
        if let prior = activityObserved, observed < prior { return }
        if activity != next || next == nil { resetCandidate() }
        activity = next
        activityObserved = observed
    }
    mutating func observeFix(_ fix: CLLocation, now: Date, suppressed: Bool = false) -> Decision? {
        guard !suppressed, let activity, let observed = activityObserved,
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
        // A slowly crawling car must not count as an hour at one location.
        if activity == .stationary, let anchor, fix.distance(from: anchor) > 50 { resetCandidate() }
        if since == nil { since = fix.timestamp; anchor = fix }
        last = fix.timestamp
        guard let since, fix.timestamp.timeIntervalSince(since) >= activity.threshold else { return nil }
        // For moving non-vehicle classifications require a recent high-confidence
        // motion observation as well as consistent GPS at the decision boundary.
        guard activity == .stationary || now.timeIntervalSince(observed) <= 120 else { return nil }
        return Decision(activity: activity, since: since)
    }
}

@MainActor
final class ManualTripAutoFinish {
    var suppressAutoFinishWhileDashcamActive = false {
        didSet { if suppressAutoFinishWhileDashcamActive { evidence.resetCandidate() } }
    }
    private let motion = CMMotionActivityManager()
    private let queue = OperationQueue()
    private var evidence = ManualFinishEvidence()
    private var isRunning = false
    private var generation = UUID()
    private var onAutoStop: ((ManualFinishEvidence.Decision) -> Void)?

    func start(onAutoStop: @escaping (ManualFinishEvidence.Decision) -> Void) {
        guard !isRunning, CMMotionActivityManager.isActivityAvailable() else { return }
        isRunning = true
        evidence = ManualFinishEvidence()
        generation = UUID()
        let current = generation
        self.onAutoStop = onAutoStop
        queue.name = "ManualTripAutoFinish.ActivityQueue"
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
                self.evidence.observeActivity(kind, highConfidence: high, observed: observed)
            }
        }
    }

    func observeLocation(_ fix: CLLocation) {
        guard isRunning else { return }
        guard let decision = evidence.observeFix(fix, now: Date(), suppressed: suppressAutoFinishWhileDashcamActive) else { return }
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
