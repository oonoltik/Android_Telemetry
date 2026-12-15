//
//  DayMonitoringManager.swift
//  TelemetryApp
//
//  Created by Alex on 22.01.26.
//

import Foundation
import CoreMotion
import CoreLocation
import SwiftUI
import Combine
import UIKit

enum AutoTripActivityTiming {
    static func startCredit(age: TimeInterval, enabledFor: TimeInterval, threshold: TimeInterval = 10) -> TimeInterval {
        guard age.isFinite, age >= 0, age <= 60, enabledFor.isFinite, enabledFor >= 0 else { return 0 }
        return min(age, enabledFor, threshold)
    }

    static func canConfirmStart(now: TimeInterval, since: TimeInterval, observedAt: TimeInterval,
                                threshold: TimeInterval = 10) -> Bool {
        now >= since && now >= observedAt && now - since >= threshold && now - observedAt <= 30
    }
}

/// A classification alone cannot start recording. Only distinct fresh navigation
/// fixes with coherent speed and displacement can confirm actual movement.
struct AutoTripGPSStartEvidence {
    private var anchor: CLLocation?
    private var previous: CLLocation?
    private var count = 0
    private var pathMeters = 0.0

    mutating func observe(_ fix: CLLocation, now: Date) {
        if let previous, fix.timestamp <= previous.timestamp { return }
        guard (-1...5).contains(now.timeIntervalSince(fix.timestamp)),
              CLLocationCoordinate2DIsValid(fix.coordinate),
              fix.horizontalAccuracy.isFinite, (0...30).contains(fix.horizontalAccuracy),
              fix.speedAccuracy.isFinite, (0...2.5).contains(fix.speedAccuracy),
              fix.speed.isFinite, fix.speed >= 3, fix.speed <= 70,
              fix.speed - 2 * fix.speedAccuracy >= 1.5 else {
            self = AutoTripGPSStartEvidence()
            return
        }
        if let previous, let anchor {
            let dt = fix.timestamp.timeIntervalSince(previous.timestamp)
            let distance = previous.distance(from: fix)
            let expected = (previous.speed + fix.speed) * 0.5 * dt
            if dt > 0 && dt <= 12, fix.timestamp.timeIntervalSince(anchor.timestamp) <= 45,
               distance.isFinite, distance <= 70 * dt,
               abs(distance - expected) <= max(5, expected * 0.65 + min(12, previous.horizontalAccuracy + fix.horizontalAccuracy)) {
                self.previous = fix
                count += 1
                pathMeters += distance
                return
            }
        }
        anchor = fix
        previous = fix
        count = 1
        pathMeters = 0
    }

    func canConfirm(now: Date) -> Bool {
        guard let anchor, let previous, count >= 3,
              (-1...5).contains(now.timeIntervalSince(previous.timestamp)),
              previous.timestamp.timeIntervalSince(anchor.timestamp) >= 8 else { return false }
        let displacement = anchor.distance(from: previous)
        // Repeated coordinates, oscillating drift and isolated jumps cannot
        // establish a sustained departure. Allow turns along a real route.
        return displacement.isFinite && displacement >= max(30, anchor.horizontalAccuracy + previous.horizontalAccuracy)
            && displacement >= pathMeters * 0.4
    }
}

enum DrivingEventEligibility {
    static func permits(automotive: Bool, location: CLLocation?, now: Date) -> Bool {
        guard automotive, let location,
              (-1...5).contains(now.timeIntervalSince(location.timestamp)),
              location.horizontalAccuracy.isFinite, (0...50).contains(location.horizontalAccuracy),
              location.speedAccuracy.isFinite, (0...3).contains(location.speedAccuracy),
              location.speed.isFinite, location.speed >= 0.8, location.speed <= 70 else { return false }
        return true
    }
}

/// A reliable pedestrian episode is distinct from a stationary traffic stop.
/// An unknown episode pauses confirmation; only positive evidence earns time.
struct AutoTripPedestrianExitEvidence {
    private(set) var kind: String?
    private(set) var startedAt: Date?
    private var accrued: TimeInterval = 0
    private var positiveSince: TimeInterval?
    private var observedAt: TimeInterval?
    private var gapSince: TimeInterval?
    private var strong = false

    mutating func observe(kind newKind: String?, high: Bool, now: TimeInterval,
                          wall: Date, age: TimeInterval, tripAge: TimeInterval,
                          contradictoryMotion: Bool) {
        if contradictoryMotion || newKind == "automotive" || newKind == "stationary" {
            self = AutoTripPedestrianExitEvidence()
            return
        }
        guard let newKind, ["walking","running","cycling"].contains(newKind) else {
            if let since = positiveSince {
                accrued += max(0, now - since)
                positiveSince = nil
                gapSince = now
            }
            if let gapSince, now-gapSince > 10 { self = AutoTripPedestrianExitEvidence() }
            return
        }
        if let gapSince, now-gapSince > 10 { self = AutoTripPedestrianExitEvidence() }
        if kind == nil {
            let credit = age.isFinite && (0...60).contains(age) ? max(0,min(age,tripAge,30)) : 0
            startedAt = wall.addingTimeInterval(-credit)
            accrued = credit
        }
        if positiveSince == nil { positiveSince = now }
        kind = newKind
        strong = strong || high
        observedAt = now
        gapSince = nil
    }

    func confirmed(now: TimeInterval, contradictoryMotion: Bool) -> Date? {
        guard !contradictoryMotion, strong, let positiveSince, let observedAt,
              now >= observedAt, now-observedAt <= 60,
              accrued + max(0, now-positiveSince) >= 30 else { return nil }
        return startedAt
    }
}

/// Shared 80/180s stationary policy. Unknown does not erase quiet evidence;
/// missing/stale IMU or credible motion never contributes quiet time.
struct AutoTripStillnessEvidence {
    private var activity = "unknown"
    private var observed = -Double.infinity
    private var stationaryAt = -Double.infinity
    private var quietSince: TimeInterval?
    private var lastWindow: TimeInterval?
    private var positiveStationary = false

    mutating func observeActivity(at: TimeInterval, kind: String?) {
        guard at.isFinite, at >= observed else { return }
        observed = at
        activity = kind ?? "unknown"
        if ["automotive","walking","running","cycling"].contains(activity) {
            stationaryAt = -Double.infinity
            clearQuiet()
        } else if activity == "stationary" {
            stationaryAt = at
        }
    }

    private mutating func clearQuiet() {
        quietSince = nil
        positiveStationary = false
    }

    mutating func evaluate(now: TimeInterval, accelerationG: Double, rotationRad: Double,
                           gpsMoving: Bool, gpsStationary: Bool) -> String? {
        guard now.isFinite, lastWindow.map({ now > $0 }) ?? true else { return nil }
        if let lastWindow, now-lastWindow > 5 { clearQuiet() }
        lastWindow = now
        let freshActivity = (-1...120).contains(now-observed)
        guard accelerationG.isFinite, rotationRad.isFinite,
              accelerationG >= 0, rotationRad >= 0,
              accelerationG <= 0.04, rotationRad <= 0.08,
              !gpsMoving,
              !(freshActivity && ["automotive","walking","running","cycling"].contains(activity)) else {
            if gpsMoving { stationaryAt = -Double.infinity }
            clearQuiet()
            return nil
        }
        if quietSince == nil { quietSince = now }
        positiveStationary = positiveStationary || (-1...120).contains(now-stationaryAt) || gpsStationary
        let elapsed = now-(quietSince ?? now)
        if positiveStationary && elapsed >= 80 { return "stationary" }
        if elapsed >= 180 { return "unknown_quiet" }
        return nil
    }
}

@MainActor
final class DayMonitoringManager: ObservableObject {
    static let shared = DayMonitoringManager(sensorManager: SensorManager.shared)

    static func persistedMonitoringRequested(onboardingComplete: Bool, trackingMode: String?) -> Bool {
        onboardingComplete && trackingMode == "day_monitoring"
    }

    private var lifecycleInstalled = false
    private var lifecycleObservers = Set<AnyCancellable>()
    private let processTag = String(UUID().uuidString.prefix(8))
    private var lastLifecycleReason: String?
    private var lastWakeLogUptime: TimeInterval?
    private var wakeCounts: [String: Int] = [:]
    private var lastDiagnosticPhase: UIApplication.State?
    private var seenWakeSources = Set<String>()
    private let intentSinceKey = "auto_monitoring_intent_since_v1"
    private let manualStopFenceKey = "auto_monitoring_manual_stop_fence_v1"
    private var lastReadiness: String?
    private var gpsStopEvidence = GPSStopEvidence()
    private var fusedStillness = AutoTripStillnessEvidence()
    private var pedestrianExit = AutoTripPedestrianExitEvidence()
    private var autoTripStartedUptime: TimeInterval?

    private var gpsStartEvidence = AutoTripGPSStartEvidence()
    private var gpsProbeStartedUptime: TimeInterval?
    private var gpsProbeEndedUptime: TimeInterval?
    private let gpsProbeDuration: TimeInterval = 45
    private let gpsProbeCooldown: TimeInterval = 20

    private func cancelGPSStartProbe(reason: String) {
        if gpsProbeStartedUptime != nil {
            gpsProbeEndedUptime = ProcessInfo.processInfo.systemUptime
            sensorManager.setAutoStartLocationProbe(false)
            FileLogger.shared.log("[AUTO_START_GATE] probe_end reason=\(reason)")
        }
        gpsProbeStartedUptime = nil
        gpsStartEvidence = AutoTripGPSStartEvidence()
    }

    private func ensureGPSStartProbe(now: TimeInterval) {
        if let started = gpsProbeStartedUptime {
            if now - started >= gpsProbeDuration { cancelGPSStartProbe(reason: "timeout") }
            return
        }
        if let ended = gpsProbeEndedUptime, now - ended < gpsProbeCooldown { return }
        gpsStartEvidence = AutoTripGPSStartEvidence()
        gpsProbeStartedUptime = now
        sensorManager.setAutoStartLocationProbe(true)
        FileLogger.shared.log("[AUTO_START_GATE] probe_begin")
    }

    private var motionSubscribed = false

    // Runs at process launch, including a Core Location relaunch without a scene.
    func bootstrapFromPersistedIntent(reason: String) {
        installLifecycleObservers()
        sensorManager.restoreProtectedIdentityIfNeeded()
        sensorManager.restoreLocalMonitoringBindingIfNeeded()
        let defaults = UserDefaults.standard
        let requested = Self.persistedMonitoringRequested(
            onboardingComplete: defaults.bool(forKey: "didShowPermissionOnboarding"),
            trackingMode: defaults.string(forKey: "trackingMode"))
        if lastLifecycleReason != reason {
            lastLifecycleReason = reason
            logSnapshot("lifecycle_\(reason)", requested: requested)
        }
        reconcileRequestedMonitoring(requested)
        sensorManager.reconcileLocationExecution(rejoinLocationLaunch: reason == "location_launch")
        if requested && reason == "active" {
            retryAuthorizationIfNeeded(allowForegroundRecovery: true)
        }
    }

    private func installLifecycleObservers() {
        guard !lifecycleInstalled else { return }
        lifecycleInstalled = true
        let notifications: [(Notification.Name, String)] = [
            (UIApplication.protectedDataDidBecomeAvailableNotification, "protected_data"),
            (UIApplication.didBecomeActiveNotification, "active"),
            (UIApplication.didEnterBackgroundNotification, "background"),
            (UIApplication.backgroundRefreshStatusDidChangeNotification, "refresh_policy"),
            (.telemetryNetworkRestored, "network_restored")
        ]
        for (name, reason) in notifications {
            NotificationCenter.default.publisher(for: name).sink { [weak self] _ in
                Task { @MainActor in
                    self?.bootstrapFromPersistedIntent(reason: reason)
                }
            }.store(in: &lifecycleObservers)
        }
    }

    private func logSnapshot(_ reason: String, requested: Bool? = nil) {
        let app = UIApplication.shared
        let battery = UIDevice.current.batteryLevel
        FileLogger.shared.log("[MONITOR] process=\(processTag) event=\(reason) phase=\(app.applicationState.rawValue) requested=\(requested ?? isEnabled) enabled=\(isEnabled) refresh=\(app.backgroundRefreshStatus.rawValue) locationAlways=\(sensorManager.isLocationAlwaysAuthorized) motion=\(motionAuthorized) localReady=\(sensorManager.canRecordAutomaticTripLocally) battery=\(battery) batteryState=\(UIDevice.current.batteryState.rawValue) thermal=\(ProcessInfo.processInfo.thermalState.rawValue)")
    }

    // Count only real callbacks. No polling, network traffic or artificial wakes.
    private func noteActualWake(_ source: String) {
        wakeCounts[source, default: 0] += 1
        let now = ProcessInfo.processInfo.systemUptime
        let phase = UIApplication.shared.applicationState
        if lastDiagnosticPhase != phase {
            seenWakeSources.removeAll()
            lastDiagnosticPhase = phase
        }
        let firstSource = seenWakeSources.insert(source).inserted
        if firstSource || (lastWakeLogUptime.map { now - $0 >= 900 } ?? true) {
            let counts = wakeCounts.keys.sorted().map { "\($0)=\(wakeCounts[$0] ?? 0)" }.joined(separator: ",")
            logSnapshot("callback_\(source) counts=\(counts)")
            wakeCounts.removeAll(keepingCapacity: true)
            lastWakeLogUptime = now
            lastDiagnosticPhase = phase
        }
    }

    // Only successive actual, accurate speed fixes contribute. A callback
    // gap, stale fix or unknown speed is never evidence of a stationary car.
    struct GPSStopEvidence {
        private var since: TimeInterval?
        private var last: TimeInterval?
        private var speed: Double?
        private var accuracy: Double?

        mutating func observe(now: TimeInterval, speed: Double, hAcc: Double,
                              speedAccuracy: Double, age: TimeInterval) {
            guard now.isFinite, speed.isFinite, speed >= 0,
                  hAcc >= 0, hAcc <= 50, speedAccuracy >= 0, speedAccuracy <= 1.5,
                  age >= -1, age <= 5 else {
                self = GPSStopEvidence()
                return
            }
            if let last, now < last || now - last > 20 {
                self = GPSStopEvidence()
            }
            self.last = now
            self.speed = speed
            self.accuracy = speedAccuracy
            if speed <= 1 {
                if since == nil { since = now }
            } else {
                since = nil
            }
        }

        func stationaryFor(now: TimeInterval) -> TimeInterval {
            guard let since, let last, now >= last, now - last <= 10 else { return 0 }
            return max(0, last - since)
        }

        func contradictsPedestrian(kind: String?, now: TimeInterval) -> Bool {
            guard let last, let speed, let accuracy, now >= last, now-last <= 10 else { return false }
            let limit: Double = kind == "cycling" ? 15 : (kind == "running" ? 7 : 3.5)
            return speed - 2*accuracy > limit
        }

        func movingRecently(now: TimeInterval) -> Bool {
            guard let last, let speed, now >= last, now - last <= 10 else { return false }
            return speed > 2
        }

        func credibleMovingRecently(now: TimeInterval) -> Bool {
            guard let last, let speed, let accuracy, now >= last, now-last <= 5 else { return false }
            return speed-2*accuracy > 1.5
        }

        func reliablyStationaryRecently(now: TimeInterval) -> Bool {
            guard let last, let speed, now >= last, now-last <= 5 else { return false }
            return speed <= 1
        }
    }

    struct ManualStopFence: Codable, Equatable {
        let stoppedAt: Date
        let requiresNonAutomotive: Bool

        func permits(activityStartedAt: Date, automotive: Bool) -> Bool {
            activityStartedAt >= stoppedAt && (!requiresNonAutomotive || !automotive)
        }

        // Historical evidence can rearm a STOP even if the current episode
        // is older than the short live-start freshness window.
        func permitsRearm(nonAutomotiveStartedAt: Date, reliable: Bool,
                          observedUntil: Date? = nil) -> Bool {
            guard reliable else { return false }
            if nonAutomotiveStartedAt >= stoppedAt { return true }
            // A historical episode overlapping STOP is valid only when a
            // subsequent episode proves that it extended beyond STOP.
            return observedUntil.map { $0 > stoppedAt && $0 >= nonAutomotiveStartedAt } ?? false
        }
    }

    static func historyStart(now: Date, manualStop: Date?) -> Date {
        guard let manualStop else { return now.addingTimeInterval(-90) }
        return max(now.addingTimeInterval(-24 * 3600),
                   min(manualStop, now.addingTimeInterval(-90)))
    }

    private func isReliableNonAutomotive(_ activity: CMMotionActivity) -> Bool {
        !activity.automotive && activity.confidence != .low &&
            (activity.stationary || activity.walking || activity.running || activity.cycling)
    }

    private func clearManualStopFence(reason: String) {
        awaitingNonAutomotiveAfterManualStop = false
        manualStopAt = nil
        UserDefaults.standard.removeObject(forKey: manualStopFenceKey)
        resetActivityCandidate()
        FileLogger.shared.log("[AUTO_TRIP] manual_stop fence cleared reason=\(reason)")
    }

    static func carriedIntentCredit(since: Date?, now: Date, threshold: TimeInterval = 10) -> TimeInterval {
        guard let since else { return 0 }
        let age = now.timeIntervalSince(since)
        return age.isFinite && age >= 0 ? min(age, threshold) : 0
    }

    enum State: String {
        case disabled
        case idle
        case inTrip
    }
    // MARK: - Auto trip ownership

    private var autoTripSessionId: String? = nil


    // MARK: - Published (UI)
    @Published private(set) var isEnabled: Bool = false
    @Published private(set) var motionAvailable = CMMotionActivityManager.isActivityAvailable()
    @Published private(set) var motionAuthorized = false
    private var lastHistoryQueryUptime: TimeInterval?
    private var historyQueryRunning = false
    private var lastFenceHistoryQueryUptime: TimeInterval?
    private var lastAuthRetryUptime: TimeInterval?
    private var authRetryRunning = false

    /// Persisted user intent is independent from readiness. A foreground or
    /// location wake reconciles permissions and recovers a transient auth error.
    func reconcileRequestedMonitoring(_ requested: Bool) {
        let defaults = UserDefaults.standard
        if requested {
            if defaults.object(forKey: intentSinceKey) as? Date == nil {
                defaults.set(Date(), forKey: intentSinceKey)
            }
        } else {
            defaults.removeObject(forKey: intentSinceKey)
            defaults.removeObject(forKey: manualStopFenceKey)
        }
        setEnabled(requested)
        guard requested else { return }
        refreshReadiness()
        sensorManager.refreshIdleMonitoringLocation()
        ensureMotionSubscription(allowPermissionPrompt: UIApplication.shared.applicationState == .active)
        wakeForMovement()
    }

    private func refreshReadiness() {
        let available = CMMotionActivityManager.isActivityAvailable()
        let authorized = CMMotionActivityManager.authorizationStatus() == .authorized
        if motionAvailable != available { motionAvailable = available }
        if motionAuthorized != authorized { motionAuthorized = authorized }
        if CMMotionActivityManager.authorizationStatus() != .notDetermined {
            UsageAnalytics.shared.observePermission("ACTIVITY_RECOGNITION", granted: authorized)
        }
        let readiness = "\(isEnabled)/\(available)/\(authorized)/\(sensorManager.isLocationAlwaysAuthorized)/\(sensorManager.canRecordAutomaticTripLocally)"
        if readiness != lastReadiness {
            lastReadiness = readiness
            logSnapshot("readiness")
        }
    }

    private func retryAuthorizationIfNeeded(allowForegroundRecovery: Bool = false) {
        let foregroundRecovery = allowForegroundRecovery &&
            UIApplication.shared.applicationState == .active &&
            sensorManager.isSelectedAutomaticDriver &&
            sensorManager.driverAuthState == .passwordRequired
        guard (!sensorManager.isDriverAuthorizedOnThisDevice || !sensorManager.canRecordAutomaticTripLocally),
              !sensorManager.deviceIdForDisplay.isEmpty,
              sensorManager.driverAuthState == .temporarilyUnavailable ||
                  sensorManager.driverAuthState == .unknown ||
                  sensorManager.driverAuthState == .authorized || foregroundRecovery,
              !authRetryRunning else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let interval: TimeInterval = sensorManager.canRecordAutomaticTripLocally ? 300 : 30
        if let last = lastAuthRetryUptime, now - last < interval { return }
        lastAuthRetryUptime = now
        authRetryRunning = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.authRetryRunning = false }
            try? await self.sensorManager.ensureDriverReadyForAppLaunch()
            self.refreshReadiness()
            self.evaluateActivity()
        }
    }

    func wakeForMovement(source: String? = nil) {
        guard isEnabled else { return }
        if let source { noteActualWake(source) }
        refreshReadiness()
        ensureMotionSubscription()
        retryAuthorizationIfNeeded()
        // Evaluate immediately on a wake rather than relying on a suspended Timer.
        evaluateActivity()
        guard motionAuthorized, !historyQueryRunning,
              !sensorManager.isCollectingNow || ownsActiveTrip else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if let last = lastHistoryQueryUptime, now - last < 10 { return }
        lastHistoryQueryUptime = now
        historyQueryRunning = true
        let generation = activityGeneration
        let end = Date()
        let longQuery = manualStopAt != nil &&
            (lastFenceHistoryQueryUptime.map { now - $0 >= 60 } ?? true)
        if longQuery { lastFenceHistoryQueryUptime = now }
        let from = Self.historyStart(now: end, manualStop: longQuery ? manualStopAt : nil)
        motionActivity.queryActivityStarting(from: from, to: end,
                                             to: activityQueue) { [weak self] activities, _ in
            Task { @MainActor in
                guard let self, self.activityGeneration == generation else { return }
                self.historyQueryRunning = false
                guard self.isEnabled, let latest = activities?.max(by: { $0.startDate < $1.startDate }) else { return }
                self.noteActualWake("motion_history")
                // Recover a missed transition independently of freshness of the
                // latest episode; old history never by itself starts a new trip.
                if let stop = self.manualStopAt {
                    let fence = ManualStopFence(stoppedAt: stop, requiresNonAutomotive: self.awaitingNonAutomotiveAfterManualStop)
                    let ordered = (activities ?? []).sorted { $0.startDate < $1.startDate }
                    let found = ordered.enumerated().contains { index, activity in
                        fence.permitsRearm(nonAutomotiveStartedAt: activity.startDate,
                            reliable: self.isReliableNonAutomotive(activity),
                            observedUntil: index + 1 < ordered.count ? ordered[index + 1].startDate : nil)
                    }
                    if found { self.clearManualStopFence(reason: "motion_history") }
                }
                let age = Date().timeIntervalSince(latest.startDate)
                guard age >= 0 else { return }
                if age <= 60 {
                    self.handle(activity: latest)
                } else if self.ownsActiveTrip && self.isReliableNonAutomotive(latest) &&
                    (self.lastActivityStartDate.map { latest.startDate >= $0 } ?? true) {
                    // History returned a non-automotive transition within the
                    // bounded recent query. Do not lose it merely because the
                    // existing 80-second stop confirmation has elapsed.
                    self.handle(activity: latest)
                }

            }
        }
    }
    @Published private(set) var state: State = .disabled
    @Published private(set) var lastActivityText: String = "—"
    @Published private(set) var tripsCompletedToday: Int = 0
    @Published private(set) var lastTripFinishStatus: String = ""

    // MARK: - Dependencies
    private let sensorManager: SensorManager
    private let motionActivity = CMMotionActivityManager()
    private let activityQueue = OperationQueue()

    // MARK: - Hysteresis / thresholds
    /// Сколько времени "automotive" должен держаться, чтобы стартовать поездку
    private let startConfirmSec: TimeInterval = 10
    /// Сколько времени "не automotive" должен держаться, чтобы завершить поездку
    private let stopConfirmSec: TimeInterval = 80


    init(sensorManager: SensorManager) {
        self.sensorManager = sensorManager
        activityQueue.name = "DayMonitoring.ActivityQueue"
        activityQueue.maxConcurrentOperationCount = 1
        sensorManager.onIdleLocationWake = { [weak self] source in
            Task { @MainActor in self?.wakeForMovement(source: source) }
        }
        sensorManager.onMonitoringLocationObservation = { [weak self] location in
            Task { @MainActor in self?.observeMonitoringLocation(location) }
        }
        sensorManager.onMonitoringMotionObservation = { [weak self] session, a, r, at in
            self?.observeMonitoringMotion(session: session, accelerationG: a, rotationRad: r, at: at)
        }
    }

    private func observeMonitoringMotion(session: String, accelerationG: Double, rotationRad: Double, at: Date) {
        guard isEnabled, ownsActiveTrip, !finishing,
              sensorManager.currentSessionId == session,
              !sensorManager.isTripTransitioning else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let fresh = (-1...3).contains(Date().timeIntervalSince(at))
        let reason = fusedStillness.evaluate(now: now,
            accelerationG: fresh ? accelerationG : .infinity,
            rotationRad: fresh ? rotationRad : .infinity,
            gpsMoving: gpsStopEvidence.credibleMovingRecently(now: now),
            gpsStationary: gpsStopEvidence.reliablyStationaryRecently(now: now))
        if let reason {
            FileLogger.shared.log("[AUTO_TRIP] fused_stop activity=\(reason)")
            stopTripAuto(reason: "auto_stop")
        } else {
            evaluateActivity()
        }
    }

    private func observeMonitoringLocation(_ location: CLLocation) {
        guard isEnabled else { return }
        let now = ProcessInfo.processInfo.systemUptime
        gpsStopEvidence.observe(now: now, speed: location.speed,
            hAcc: location.horizontalAccuracy, speedAccuracy: location.speedAccuracy,
            age: Date().timeIntervalSince(location.timestamp))
        if gpsProbeStartedUptime != nil, state == .idle, !sensorManager.isCollectingNow {
            gpsStartEvidence.observe(location, now: Date())
        }
        // Re-arm after an actually observed stop, but still require a newer
        // automotive episode. A GPS fix alone never starts a trip.
        if awaitingNonAutomotiveAfterManualStop, !sensorManager.isCollectingNow,
           gpsStopEvidence.stationaryFor(now: now) >= stopConfirmSec,
           let stop = manualStopAt {
            awaitingNonAutomotiveAfterManualStop = false
            let fence = ManualStopFence(stoppedAt: stop, requiresNonAutomotive: false)
            if let data = try? JSONEncoder().encode(fence) {
                UserDefaults.standard.set(data, forKey: manualStopFenceKey)
            }
            resetActivityCandidate()
            FileLogger.shared.log("[AUTO_TRIP] manual_stop rearmed by reliable stationary GPS")
        }
        evaluateActivity()
    }

    // MARK: - Public API
    private var finishing = false
    private var awaitingNonAutomotiveAfterManualStop = false

    // Manual STOP must not immediately be undone by the old automotive observation.
    func prepareForManualStop() {
        guard isEnabled else { return }
        awaitingNonAutomotiveAfterManualStop = lastAutomotive != false
        let stoppedAt = Date()
        lastFenceHistoryQueryUptime = nil
        gpsStopEvidence = GPSStopEvidence()
        manualStopAt = stoppedAt
        FileLogger.shared.log("[AUTO_TRIP] manual_stop fence set needsNonAutomotive=\(awaitingNonAutomotiveAfterManualStop)")
        let fence = ManualStopFence(stoppedAt: stoppedAt, requiresNonAutomotive: awaitingNonAutomotiveAfterManualStop)
        if let data = try? JSONEncoder().encode(fence) {
            UserDefaults.standard.set(data, forKey: manualStopFenceKey)
        }
        autoTripSessionId = nil
        state = .idle
        resetActivityCandidate()
    }
    private var activityGeneration = UUID()
    private var activityTimer: Timer?
    private var enabledUptime: TimeInterval = 0
    private var lastActivityStartDate: Date?
    private var lastActivityObservedUptime: TimeInterval?
    private var manualStopAt: Date?
    private var lastAutomotive: Bool?
    private var automotiveUptime: TimeInterval?
    private var nonAutomotiveUptime: TimeInterval?

    /// The persisted tracking-mode selector is the only monitoring preference.
    /// No second on/off flag can conflict with the selected mode.
    var ownsActiveTrip: Bool {
        guard let owned = autoTripSessionId else { return false }
        return sensorManager.isCollectingNow && sensorManager.currentSessionId == owned
    }

    func setEnabled(_ enabled: Bool) {
        guard enabled != isEnabled else { return }
        UsageAnalytics.shared.record("auto_monitoring_requested", result: enabled ? "enabled" : "disabled")
        if enabled { enable() } else { disable() }
    }

    func enable() {
        guard !isEnabled else { return }
        refreshReadiness()
        guard motionAvailable else {
            lastActivityText = LocalizationCatalog.text(.activityUnavailable)
            return
        }
        isEnabled = true
        awaitingNonAutomotiveAfterManualStop = false
        manualStopAt = nil
        let defaults = UserDefaults.standard
        if let data = defaults.data(forKey: manualStopFenceKey),
           let fence = try? JSONDecoder().decode(ManualStopFence.self, from: data) {
            manualStopAt = fence.stoppedAt
            awaitingNonAutomotiveAfterManualStop = fence.requiresNonAutomotive
        }
        let credit = Self.carriedIntentCredit(since: defaults.object(forKey: intentSinceKey) as? Date, now: Date())
        enabledUptime = max(0, ProcessInfo.processInfo.systemUptime - credit)
        state = .idle
        lastTripFinishStatus = ""
        resetActivityCandidate()
        ensureMotionSubscription()
        sensorManager.setDayMonitoringKeepAliveEnabled(true)
        wakeForMovement()
    }

    func disable() {
        guard isEnabled else { return }
        // Invalidate queued activity callbacks before stopping the owned trip.
        isEnabled = false
        stopMotionActivity()
        if autoTripSessionId != nil {
            stopTripAuto(reason: "monitoring_disabled")
        }
        sensorManager.setDayMonitoringKeepAliveEnabled(false)
        state = .disabled
        lastActivityText = "—"
        gpsStopEvidence = GPSStopEvidence()
        resetActivityCandidate()
    }

    private func resetActivityCandidate() {
        cancelGPSStartProbe(reason: "candidate_reset")
        lastActivityStartDate = nil
        lastActivityObservedUptime = nil
        lastAutomotive = nil
        automotiveUptime = nil
        nonAutomotiveUptime = nil
    }

    private func ensureMotionSubscription(allowPermissionPrompt: Bool = false) {
        guard isEnabled else { return }
        let status = CMMotionActivityManager.authorizationStatus()
        if (status == .authorized || (status == .notDetermined && allowPermissionPrompt)) && !motionSubscribed {
            startMotionActivity()
        } else if status != .authorized && status != .notDetermined && motionSubscribed {
            stopMotionActivity()
            resetActivityCandidate()
        }
    }

    private func startMotionActivity() {
        motionSubscribed = true
        let generation = UUID()
        activityGeneration = generation
        motionActivity.startActivityUpdates(to: activityQueue) { [weak self] activity in
            guard let self, let activity else { return }
            Task { @MainActor in
                guard self.isEnabled, self.activityGeneration == generation else { return }
                self.noteActualWake("core_motion")
                self.handle(activity: activity)
            }
        }
        // Core Motion reports changes, not guaranteed periodic samples. Recheck
        // a stable state while the OS permits execution, preserving 10/80 s thresholds.
        activityTimer?.invalidate()
        activityTimer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.isEnabled, self.activityGeneration == generation else { return }
                self.evaluateActivity()
            }
        }
    }

    private func stopMotionActivity() {
        motionSubscribed = false
        activityGeneration = UUID()
        historyQueryRunning = false
        lastHistoryQueryUptime = nil
        activityTimer?.invalidate()
        activityTimer = nil
        motionActivity.stopActivityUpdates()
    }

    private func handle(activity: CMMotionActivity) {
        refreshReadiness()
        if let last = lastActivityStartDate, activity.startDate < last { return }
        if let stop = manualStopAt {
            let fence = ManualStopFence(stoppedAt: stop, requiresNonAutomotive: awaitingNonAutomotiveAfterManualStop)
            guard fence.permits(activityStartedAt: activity.startDate, automotive: activity.automotive),
                  !awaitingNonAutomotiveAfterManualStop || isReliableNonAutomotive(activity) else { return }
            clearManualStopFence(reason: "live_motion")
        }
        lastActivityStartDate = activity.startDate
        lastActivityText = formatActivity(activity)
        if ownsActiveTrip {
            let now = ProcessInfo.processInfo.systemUptime
            let wall = Date()
            let kind: String? = activity.automotive ? "automotive"
                : activity.confidence == .low ? nil
                : activity.walking ? "walking" : activity.running ? "running"
                : activity.cycling ? "cycling" : activity.stationary ? "stationary" : nil
            fusedStillness.observeActivity(at: now, kind: kind)
            if kind == "stationary",
               let cutoff = pedestrianExit.confirmed(now: now,
                    contradictoryMotion: gpsStopEvidence.contradictsPedestrian(kind: pedestrianExit.kind, now: now)),
               let previousKind = pedestrianExit.kind {
                stopTripAuto(reason: "auto_stop", pedestrianCutoff: cutoff, pedestrianKind: previousKind)
                return
            }
            pedestrianExit.observe(kind: kind, high: activity.confidence == .high, now: now,
                wall: wall, age: wall.timeIntervalSince(activity.startDate),
                tripAge: max(0, now - (autoTripStartedUptime ?? now)),
                contradictoryMotion: gpsStopEvidence.contradictsPedestrian(kind: kind ?? pedestrianExit.kind, now: now))
        }

        let contradictoryStart = activity.stationary || activity.walking || activity.running || activity.cycling || activity.unknown
        let automotive = activity.automotive && (state == .inTrip || (activity.confidence != .low && !contradictoryStart))
        if state == .idle && !automotive { cancelGPSStartProbe(reason: "non_vehicle_activity") }
        let now = ProcessInfo.processInfo.systemUptime
        if ownsActiveTrip && !activity.automotive && !isReliableNonAutomotive(activity) {
            // Unknown/low-confidence motion is not a confirmed stop.
            lastAutomotive = nil
            automotiveUptime = nil
            nonAutomotiveUptime = nil
            lastActivityObservedUptime = nil
            return
        }
        lastActivityObservedUptime = now
        if lastAutomotive != automotive {
            lastAutomotive = automotive
            let age = Date().timeIntervalSince(activity.startDate)
            let credit = automotive && state == .idle
                ? AutoTripActivityTiming.startCredit(age: age, enabledFor: now - enabledUptime, threshold: startConfirmSec)
                : 0
            automotiveUptime = automotive ? now - credit : nil
            let stopCredit = !automotive && ownsActiveTrip && isReliableNonAutomotive(activity)
                ? min(max(0, age), stopConfirmSec) : 0
            nonAutomotiveUptime = automotive ? nil : now - stopCredit
            FileLogger.shared.log("[AUTO_TRIP] automotive=\(automotive) confidence=\(activity.confidence.rawValue) callback_age_sec=\(age) start_credit_sec=\(credit)")
        }
        evaluateActivity()
    }

    private func evaluateActivity() {
        guard isEnabled, !finishing else { return }
        if let owned = autoTripSessionId,
           !sensorManager.isCollectingNow || sensorManager.currentSessionId != owned {
            autoTripSessionId = nil
            state = .idle
        }

        guard !awaitingNonAutomotiveAfterManualStop else {
            cancelGPSStartProbe(reason: "manual_stop_fence")
            return
        }
        if sensorManager.isCollectingNow && !ownsActiveTrip {
            cancelGPSStartProbe(reason: "manual_trip")
            automotiveUptime = nil
            nonAutomotiveUptime = nil
            lastAutomotive = nil
            return
        }

        guard !sensorManager.isTripTransitioning else {
            cancelGPSStartProbe(reason: "trip_transition")
            return
        }

        let now = ProcessInfo.processInfo.systemUptime
        if state == .idle {
            guard lastAutomotive == true,
                  CMMotionActivityManager.authorizationStatus() == .authorized,
                  sensorManager.isLocationAlwaysAuthorized,
                  sensorManager.canRecordAutomaticTripLocally,
                  let since = automotiveUptime, let observed = lastActivityObservedUptime,
                  now >= observed, now - observed <= 30 else {
                cancelGPSStartProbe(reason: "no_fresh_vehicle_activity")
                return
            }
            ensureGPSStartProbe(now: now)
            if let started = gpsProbeStartedUptime, now - started < gpsProbeDuration,
               AutoTripActivityTiming.canConfirmStart(now: now, since: since, observedAt: observed,
                                                      threshold: startConfirmSec),
               gpsStartEvidence.canConfirm(now: Date()) {
                FileLogger.shared.log("[AUTO_START_GATE] confirmed coherent_gps_motion")
                cancelGPSStartProbe(reason: "confirmed")
                startTripAuto()
            }
        } else if state == .inTrip && ownsActiveTrip {
            let contradictory = gpsStopEvidence.contradictsPedestrian(kind: pedestrianExit.kind, now: now)
            if contradictory { pedestrianExit = AutoTripPedestrianExitEvidence() }
            if let cutoff = pedestrianExit.confirmed(now: now, contradictoryMotion: contradictory),
               let kind = pedestrianExit.kind {
                FileLogger.shared.log("[AUTO_TRIP] pedestrian_exit activity=\(kind) confirmed30s")
                stopTripAuto(reason: "auto_stop", pedestrianCutoff: cutoff, pedestrianKind: kind)
                return
            }
            // Stillness and unknown decisions are made by the fresh IMU
            // window callback. GPS absence alone is never a stop decision.
        }
    }

    private func startTripAuto() {
        guard isEnabled, !finishing, !sensorManager.isTripTransitioning,
              sensorManager.canRecordAutomaticTripLocally else { return }
        guard !sensorManager.isCollectingNow else { return }
        sensorManager.setTripContext(trackingMode: "day_monitoring", transportMode: "car")
        sensorManager.startCollecting()
        guard sensorManager.isCollectingNow else { return }
        autoTripSessionId = sensorManager.currentSessionId
        autoTripStartedUptime = ProcessInfo.processInfo.systemUptime
        pedestrianExit = AutoTripPedestrianExitEvidence()
        fusedStillness = AutoTripStillnessEvidence()
        gpsStopEvidence = GPSStopEvidence()
        state = .inTrip
        FileLogger.shared.log("[AUTO_TRIP] started confirmation_sec=\(automotiveUptime.map { ProcessInfo.processInfo.systemUptime - $0 } ?? 0)")
    }

    private func stopTripAuto(reason: String, pedestrianCutoff: Date? = nil, pedestrianKind: String? = nil) {
        guard !finishing, let ownedSessionId = autoTripSessionId else { return }
        guard sensorManager.currentSessionId == ownedSessionId,
              sensorManager.isCollectingNow, !sensorManager.isTripTransitioning else {
            autoTripSessionId = nil
            state = isEnabled ? .idle : .disabled
            return
        }
        finishing = true
        autoTripSessionId = nil
        let owner = sensorManager.currentTripOwnerDriverId
        let device = sensorManager.deviceIdForDisplay
        let duration = Double(sensorManager.currentTripElapsedSec)
        let endedAt = ISO8601DateFormatter().string(from: Date())
        let metrics = sensorManager.makeClientTripMetricsForFinish(durationSec: duration)
        let context = sensorManager.makeDeviceContextPayload()
        var tail = sensorManager.makeTailActivityContext(windowSec: 120.0)
        if let pedestrianCutoff, let pedestrianKind, reason == "auto_stop" {
            let formatter = ISO8601DateFormatter()
            formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            tail["auto_finish_activity"] = pedestrianKind
            tail["auto_finish_policy_version"] = 1
            tail["non_driving_tail_started_at"] = formatter.string(from: pedestrianCutoff)
        }
        pedestrianExit = AutoTripPedestrianExitEvidence()
        fusedStillness = AutoTripStillnessEvidence()
        autoTripStartedUptime = nil

        var backgroundTask = UIBackgroundTaskIdentifier.invalid
        let endBackgroundTask = {
            if backgroundTask != .invalid {
                UIApplication.shared.endBackgroundTask(backgroundTask)
                backgroundTask = .invalid
            }
        }
        backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "Automatic trip finish") {
            DispatchQueue.main.async { endBackgroundTask() }
        }

        sensorManager.stopAndDrainUploads(reason: reason) { [weak self] _ in
            guard let self else { endBackgroundTask(); return }
            NetworkManager.shared.finishTrip(
                sessionId: ownedSessionId, driverId: owner, deviceId: device,
                trackingMode: "day_monitoring", transportMode: "car",
                clientEndedAt: endedAt, tripDurationSec: duration, finishReason: reason,
                clientMetrics: metrics, deviceContext: context, tailActivityContext: tail,
                expectedBatches: self.sensorManager.createdBatchesCount
            ) { _ in
                Task { @MainActor in
                    endBackgroundTask()
                    if self.sensorManager.currentSessionId == ownedSessionId && !self.sensorManager.isCollectingNow {
                        self.sensorManager.finalizeTripOwnerAfterFinish()
                        self.sensorManager.applyPendingDriverIdIfNeeded()
                    }
                }
            }
            self.finishing = false
            self.state = self.isEnabled ? .idle : .disabled
            // A new activity episode is required before starting the next trip.
            if self.lastAutomotive == true {
                self.automotiveUptime = ProcessInfo.processInfo.systemUptime
            }
        }
    }

    private func formatActivity(_ a: CMMotionActivity) -> String {
        var tags: [String] = []
        if a.stationary { tags.append("stationary") }
        if a.walking { tags.append("walking") }
        if a.running { tags.append("running") }
        if a.cycling { tags.append("cycling") }
        if a.automotive { tags.append("automotive") }
        if a.unknown || tags.isEmpty { tags.append("unknown") }

        let conf: String = {
            switch a.confidence {
            case .low: return "low"
            case .medium: return "med"
            case .high: return "high"
            @unknown default: return "?"
            }
        }()

        return "\(tags.joined(separator: ",")) [\(conf)]"
    }
}
