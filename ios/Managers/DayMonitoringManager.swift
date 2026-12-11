//
//  DayMonitoringManager.swift
//  TelemetryApp
//
//  Created by Alex on 22.01.26.
//

import Foundation
import CoreMotion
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

@MainActor
final class DayMonitoringManager: ObservableObject {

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
    private var lastAuthRetryUptime: TimeInterval?
    private var authRetryRunning = false

    /// Persisted user intent is independent from readiness. A foreground or
    /// location wake reconciles permissions and recovers a transient auth error.
    func reconcileRequestedMonitoring(_ requested: Bool) {
        setEnabled(requested)
        guard requested else { return }
        refreshReadiness()
        sensorManager.refreshIdleMonitoringLocation()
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
    }

    private func retryAuthorizationIfNeeded() {
        guard !sensorManager.isDriverAuthorizedOnThisDevice,
              !sensorManager.deviceIdForDisplay.isEmpty,
              sensorManager.driverAuthState == .temporarilyUnavailable ||
                  sensorManager.driverAuthState == .unknown,
              !authRetryRunning else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if let last = lastAuthRetryUptime, now - last < 30 { return }
        lastAuthRetryUptime = now
        authRetryRunning = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.authRetryRunning = false }
            try? await self.sensorManager.ensureDriverReadyForAppLaunch()
            self.evaluateActivity()
        }
    }

    func wakeForMovement() {
        guard isEnabled else { return }
        refreshReadiness()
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
        motionActivity.queryActivityStarting(from: end.addingTimeInterval(-90), to: end,
                                             to: activityQueue) { [weak self] activities, _ in
            Task { @MainActor in
                guard let self, self.activityGeneration == generation else { return }
                self.historyQueryRunning = false
                guard self.isEnabled, let latest = activities?.max(by: { $0.startDate < $1.startDate }) else { return }
                // Do not infer motion from an old historical episode.
                let age = Date().timeIntervalSince(latest.startDate)
                guard age >= 0, age <= 60 else { return }
                self.handle(activity: latest)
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
        sensorManager.onIdleLocationWake = { [weak self] in
            Task { @MainActor in self?.wakeForMovement() }
        }
    }

    // MARK: - Public API
    private var finishing = false
    private var awaitingNonAutomotiveAfterManualStop = false

    // Manual STOP must not immediately be undone by the old automotive observation.
    func prepareForManualStop() {
        guard isEnabled else { return }
        awaitingNonAutomotiveAfterManualStop = lastAutomotive != false
        manualStopAt = Date()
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
        enabledUptime = ProcessInfo.processInfo.systemUptime
        state = .idle
        lastTripFinishStatus = ""
        resetActivityCandidate()
        startMotionActivity()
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
        resetActivityCandidate()
    }

    private func resetActivityCandidate() {
        lastActivityStartDate = nil
        lastActivityObservedUptime = nil
        lastAutomotive = nil
        automotiveUptime = nil
        nonAutomotiveUptime = nil
    }

    private func startMotionActivity() {
        let generation = UUID()
        activityGeneration = generation
        motionActivity.startActivityUpdates(to: activityQueue) { [weak self] activity in
            guard let self, let activity else { return }
            Task { @MainActor in
                guard self.isEnabled, self.activityGeneration == generation else { return }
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
        if let stop = manualStopAt, activity.startDate < stop { return }
        lastActivityStartDate = activity.startDate
        lastActivityText = formatActivity(activity)
        if awaitingNonAutomotiveAfterManualStop {
            guard !activity.automotive else { return }
            awaitingNonAutomotiveAfterManualStop = false
        }
        manualStopAt = nil
        let automotive = activity.automotive && (state == .inTrip || activity.confidence != .low)
        let now = ProcessInfo.processInfo.systemUptime
        lastActivityObservedUptime = now
        if lastAutomotive != automotive {
            lastAutomotive = automotive
            let age = Date().timeIntervalSince(activity.startDate)
            let credit = automotive && state == .idle
                ? AutoTripActivityTiming.startCredit(age: age, enabledFor: now - enabledUptime, threshold: startConfirmSec)
                : 0
            automotiveUptime = automotive ? now - credit : nil
            nonAutomotiveUptime = automotive ? nil : now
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

        guard !awaitingNonAutomotiveAfterManualStop else { return }
        if sensorManager.isCollectingNow && !ownsActiveTrip {
            automotiveUptime = nil
            nonAutomotiveUptime = nil
            lastAutomotive = nil
            return
        }

        guard CMMotionActivityManager.authorizationStatus() == .authorized,
              sensorManager.isLocationAlwaysAuthorized,
              sensorManager.isDriverAuthorizedOnThisDevice,
              !sensorManager.isTripTransitioning else { return }

        let now = ProcessInfo.processInfo.systemUptime
        if lastAutomotive == true, state == .idle,
           let since = automotiveUptime, let observed = lastActivityObservedUptime,
           AutoTripActivityTiming.canConfirmStart(now: now, since: since, observedAt: observed,
                                                  threshold: startConfirmSec) {
            startTripAuto()
        } else if lastAutomotive == false, state == .inTrip,
                  let since = nonAutomotiveUptime, now - since >= stopConfirmSec {
            stopTripAuto(reason: "auto_stop")
        }
    }

    private func startTripAuto() {
        guard isEnabled, !finishing, !sensorManager.isTripTransitioning else { return }
        guard !sensorManager.isCollectingNow else { return }
        sensorManager.setTripContext(trackingMode: "day_monitoring", transportMode: "car")
        sensorManager.startCollecting()
        guard sensorManager.isCollectingNow else { return }
        autoTripSessionId = sensorManager.currentSessionId
        state = .inTrip
        FileLogger.shared.log("[AUTO_TRIP] started confirmation_sec=\(automotiveUptime.map { ProcessInfo.processInfo.systemUptime - $0 } ?? 0)")
    }

    private func stopTripAuto(reason: String) {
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
        let tail = sensorManager.makeTailActivityContext(windowSec: 120.0)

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
