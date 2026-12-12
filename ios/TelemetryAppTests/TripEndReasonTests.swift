import XCTest
@testable import TelemetryApp
@MainActor
final class TripEndReasonTests: XCTestCase {
    func testFishFieldFitsAvailableSpaceAndKeepsMinimumForScrolling() {
        XCTAssertEqual(FishGameScreenLayout.fieldHeight(viewport: 647, header: 140, footer: 40), 443)
        XCTAssertEqual(FishGameScreenLayout.fieldHeight(viewport: 950, header: 140, footer: 40), 560)
        XCTAssertEqual(FishGameScreenLayout.fieldHeight(viewport: 320, header: 260, footer: 110), 140)
    }

    func testOnlyExplicitVideoStopCanFinishImplicitTrip() {
        XCTAssertTrue(DashcamStopTrigger.userButton.finishesTrip(ownership: .videoImplicit))
        XCTAssertFalse(DashcamStopTrigger.userButton.finishesTrip(ownership: .manual))
        XCTAssertFalse(DashcamStopTrigger.userButton.finishesTrip(ownership: .none))
        for trigger in [DashcamStopTrigger.appBackground, .captureInterrupted, .appLifecycle, .fatalError, .diskLimit] {
            for ownership in [DashcamTripOwnership.none, .manual, .videoImplicit] {
                XCTAssertFalse(trigger.finishesTrip(ownership: ownership))
            }
        }
    }

    func testAutomaticStartRejectsStaleConfirmationAfterSuspension() {
        XCTAssertFalse(AutoTripActivityTiming.canConfirmStart(now: 179, since: 10, observedAt: 10))
        XCTAssertTrue(AutoTripActivityTiming.canConfirmStart(now: 179, since: 10, observedAt: 178))
        XCTAssertFalse(AutoTripActivityTiming.canConfirmStart(now: 19, since: 10, observedAt: 10))
        XCTAssertTrue(AutoTripActivityTiming.canConfirmStart(now: 20, since: 10, observedAt: 10))
        XCTAssertFalse(AutoTripActivityTiming.canConfirmStart(now: 20, since: 10, observedAt: 21))
    }

    func testAutomaticStartCreditsOnlyFreshObservedActivity() {
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: 7, enabledFor: 20), 7)
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: 35, enabledFor: 40), 10)
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: 35, enabledFor: 3), 3)
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: 61, enabledFor: 100), 0)
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: -2, enabledFor: 30), 0)
        XCTAssertEqual(AutoTripActivityTiming.startCredit(age: .infinity, enabledFor: 30), 0)
    }

    func testTripReportCannotReopenAfterDismissalOnSameSession() {
        var presentation = TripReportPresentation()
        presentation.presentOnce(sessionID: "trip-1")
        XCTAssertTrue(presentation.isPresented)
        presentation.dismiss()
        for _ in 0..<3 {
            presentation.presentOnce(sessionID: "trip-1")
            XCTAssertFalse(presentation.isPresented)
        }
        presentation.presentOnce(sessionID: "trip-2")
        XCTAssertTrue(presentation.isPresented)
    }

    func testCanonicalVocabulary() {
        for reason in TripEndReason.allCases {
            XCTAssertEqual(TripEndReason.canonical(reason.rawValue), reason.rawValue)
        }
    }
    func testLegacyMappingAndUnknown() {
        XCTAssertEqual(TripEndReason.canonical("user_stop"), "manual_stop")
        XCTAssertEqual(TripEndReason.canonical("day_monitoring_auto_finish"), "auto_stop")
        XCTAssertEqual(TripEndReason.canonical("background_stop"), "unknown")
        XCTAssertEqual(TripEndReason.canonical(nil), "unknown")
    }

    func testBackgroundBootstrapUsesOnlyPersistedOptInAndCompletedOnboarding() {
        XCTAssertTrue(DayMonitoringManager.persistedMonitoringRequested(onboardingComplete: true, trackingMode: "day_monitoring"))
        XCTAssertFalse(DayMonitoringManager.persistedMonitoringRequested(onboardingComplete: false, trackingMode: "day_monitoring"))
        XCTAssertFalse(DayMonitoringManager.persistedMonitoringRequested(onboardingComplete: true, trackingMode: "single_trip"))
        XCTAssertFalse(DayMonitoringManager.persistedMonitoringRequested(onboardingComplete: true, trackingMode: nil))
    }

    func testLocalMonitoringBindingRequiresExactIdentityAndFreshConfirmation() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let binding = SensorManager.LocalMonitoringBinding(deviceID: "device", driverID: "driver", verifiedAt: now)
        XCTAssertTrue(binding.permits(device: "device", driver: "driver", now: now))
        XCTAssertTrue(binding.permits(device: "device", driver: "driver", now: now.addingTimeInterval(7 * 86400)))
        XCTAssertFalse(binding.permits(device: "device", driver: "driver", now: now.addingTimeInterval(7 * 86400 + 1)))
        XCTAssertFalse(binding.permits(device: "device", driver: "driver", now: now.addingTimeInterval(-1)))
        XCTAssertFalse(binding.permits(device: "other", driver: "driver", now: now))
        XCTAssertFalse(binding.permits(device: "device", driver: "other", now: now))
        XCTAssertFalse(binding.permits(device: "", driver: "driver", now: now))
    }

    func testLocalMonitoringBindingRoundTripDoesNotExtendVerificationTime() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let binding = SensorManager.LocalMonitoringBinding(deviceID: "device", driverID: "driver", verifiedAt: now)
        let restored = try JSONDecoder().decode(SensorManager.LocalMonitoringBinding.self, from: JSONEncoder().encode(binding))
        XCTAssertEqual(binding, restored)
        XCTAssertFalse(restored.permits(device: "device", driver: "driver", now: now.addingTimeInterval(8 * 86400)))
    }

    func testRestoredMonitoringIntentOnlyCreditsExistingThreshold() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        XCTAssertEqual(DayMonitoringManager.carriedIntentCredit(since: nil, now: now), 0)
        XCTAssertEqual(DayMonitoringManager.carriedIntentCredit(since: now.addingTimeInterval(-3600), now: now), 10)
        XCTAssertEqual(DayMonitoringManager.carriedIntentCredit(since: now.addingTimeInterval(-3), now: now), 3)
        XCTAssertEqual(DayMonitoringManager.carriedIntentCredit(since: now.addingTimeInterval(1), now: now), 0)
    }

    func testManualStopFenceSurvivesProcessRestart() throws {
        let stop = Date(timeIntervalSince1970: 1_800_000_000)
        let original = DayMonitoringManager.ManualStopFence(stoppedAt: stop, requiresNonAutomotive: true)
        let restored = try JSONDecoder().decode(DayMonitoringManager.ManualStopFence.self, from: JSONEncoder().encode(original))
        XCTAssertFalse(restored.permits(activityStartedAt: stop.addingTimeInterval(-1), automotive: false))
        XCTAssertFalse(restored.permits(activityStartedAt: stop.addingTimeInterval(20), automotive: true))
        XCTAssertTrue(restored.permits(activityStartedAt: stop.addingTimeInterval(20), automotive: false))
        let stationary = DayMonitoringManager.ManualStopFence(stoppedAt: stop, requiresNonAutomotive: false)
        XCTAssertTrue(stationary.permits(activityStartedAt: stop.addingTimeInterval(20), automotive: true))
    }

    func testManualStopHistoryRearmsIndependentlyOfLatestEpisodeAge() {
        let stop = Date(timeIntervalSince1970: 1_800_000_000)
        let fence = DayMonitoringManager.ManualStopFence(stoppedAt: stop, requiresNonAutomotive: true)
        XCTAssertFalse(fence.permitsRearm(nonAutomotiveStartedAt: stop.addingTimeInterval(-1), reliable: true))
        XCTAssertFalse(fence.permitsRearm(nonAutomotiveStartedAt: stop.addingTimeInterval(60), reliable: false))
        XCTAssertTrue(fence.permitsRearm(nonAutomotiveStartedAt: stop.addingTimeInterval(120), reliable: true))
        XCTAssertFalse(fence.permits(activityStartedAt: stop.addingTimeInterval(600), automotive: true))
        let now = stop.addingTimeInterval(1800)
        XCTAssertEqual(DayMonitoringManager.historyStart(now: now, manualStop: stop), stop)
        XCTAssertEqual(DayMonitoringManager.historyStart(now: now, manualStop: nil), now.addingTimeInterval(-90))
        XCTAssertEqual(DayMonitoringManager.historyStart(now: now, manualStop: stop.addingTimeInterval(-172800)), now.addingTimeInterval(-86400))
    }

    func testGPSStationarityDoesNotCountCallbackGapsOrUnknownSpeed() {
        var evidence = DayMonitoringManager.GPSStopEvidence()
        for t in stride(from: 0.0, through: 80.0, by: 10.0) {
            evidence.observe(now: t, speed: 0.2, hAcc: 10, speedAccuracy: 0.5, age: 0)
        }
        XCTAssertEqual(evidence.stationaryFor(now: 80), 80)
        XCTAssertEqual(evidence.stationaryFor(now: 100), 0)
        evidence.observe(now: 100, speed: 10, hAcc: 10, speedAccuracy: 0.5, age: 0)
        XCTAssertTrue(evidence.movingRecently(now: 100))
        XCTAssertEqual(evidence.stationaryFor(now: 100), 0)
        evidence.observe(now: 101, speed: -1, hAcc: 10, speedAccuracy: 0.5, age: 0)
        XCTAssertFalse(evidence.movingRecently(now: 101))
        evidence.observe(now: 200, speed: 0, hAcc: 10, speedAccuracy: 0.5, age: 0)
        evidence.observe(now: 500, speed: 0, hAcc: 10, speedAccuracy: 0.5, age: 0)
        XCTAssertEqual(evidence.stationaryFor(now: 500), 0)
    }

    func testHistoricalStationaryEpisodeOverlappingStopRequiresObservedEnd() {
        let stop = Date(timeIntervalSince1970: 1_800_000_000)
        let fence = DayMonitoringManager.ManualStopFence(stoppedAt: stop, requiresNonAutomotive: true)
        let earlier = stop.addingTimeInterval(-20)
        XCTAssertFalse(fence.permitsRearm(nonAutomotiveStartedAt: earlier, reliable: true))
        XCTAssertTrue(fence.permitsRearm(nonAutomotiveStartedAt: earlier, reliable: true,
            observedUntil: stop.addingTimeInterval(60)))
        XCTAssertFalse(fence.permitsRearm(nonAutomotiveStartedAt: earlier, reliable: false,
            observedUntil: stop.addingTimeInterval(60)))
    }
}
