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
    }

    // MARK: - Public API
    private var finishing = false
    private var awaitingNonAutomotiveAfterManualStop = false

    // Manual STOP must not immediately be undone by the old automotive observation.
    func prepareForManualStop() {
        guard isEnabled else { return }
        awaitingNonAutomotiveAfterManualStop = lastAutomotive != false
        autoTripSessionId = nil
        state = .idle
        resetActivityCandidate()
    }
    private var activityGeneration = UUID()
    private var activityTimer: Timer?
    private var enabledUptime: TimeInterval = 0
    private var lastActivityStartDate: Date?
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
        guard CMMotionActivityManager.isActivityAvailable() else {
            lastActivityText = LocalizationCatalog.text(.activityUnavailable)
            return
        }
        isEnabled = true
        awaitingNonAutomotiveAfterManualStop = false
        enabledUptime = ProcessInfo.processInfo.systemUptime
        state = .idle
        lastTripFinishStatus = ""
        resetActivityCandidate()
        startMotionActivity()
        sensorManager.setDayMonitoringKeepAliveEnabled(true)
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
        activityTimer?.invalidate()
        activityTimer = nil
        motionActivity.stopActivityUpdates()
    }

    private func handle(activity: CMMotionActivity) {
        if let last = lastActivityStartDate, activity.startDate < last { return }
        lastActivityStartDate = activity.startDate
        lastActivityText = formatActivity(activity)
        if awaitingNonAutomotiveAfterManualStop {
            guard !activity.automotive else { return }
            awaitingNonAutomotiveAfterManualStop = false
        }
        let automotive = activity.automotive && (state == .inTrip || activity.confidence != .low)
        let now = ProcessInfo.processInfo.systemUptime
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
           let since = automotiveUptime, now - since >= startConfirmSec {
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
