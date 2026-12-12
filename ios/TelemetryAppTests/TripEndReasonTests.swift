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
}
