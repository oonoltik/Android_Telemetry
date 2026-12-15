import XCTest
import CoreLocation
@testable import TelemetryApp
@MainActor
final class TripEndReasonTests: XCTestCase {
    func testFusedStationaryUnknownAlternationStopsAt80() {
        var g = AutoTripStillnessEvidence()
        g.observeActivity(at: 0, kind: "stationary")
        for t in 0..<80 {
            if t % 10 == 0 { g.observeActivity(at: Double(t), kind: t % 20 == 0 ? "stationary" : nil) }
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.02, rotationRad: 0.04, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertEqual(g.evaluate(now: 80, accelerationG: 0.02, rotationRad: 0.04, gpsMoving: false, gpsStationary: false), "stationary")
    }

    func testFusedUnknownNeeds180SecondsOfQuietEvidence() {
        var g = AutoTripStillnessEvidence()
        for t in 0..<180 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.02, rotationRad: 0.04, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertEqual(g.evaluate(now: 180, accelerationG: 0.02, rotationRad: 0.04, gpsMoving: false, gpsStationary: false), "unknown_quiet")
    }

    func testFusedGpsLossWhileMovingDoesNotStop() {
        var g = AutoTripStillnessEvidence()
        for t in 0...300 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.12, rotationRad: 0.2, gpsMoving: false, gpsStationary: false))
        }
    }

    func testFusedFreshAutomotiveOrGpsMovingVetoesQuiet() {
        var g = AutoTripStillnessEvidence()
        for t in 0...300 {
            if t % 30 == 0 { g.observeActivity(at: Double(t), kind: "automotive") }
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        }
        g.observeActivity(at: 301, kind: nil)
        for t in 301...600 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: true, gpsStationary: false))
        }
    }

    func testFusedMissingSensorsAndGapResetQuietClock() {
        var g = AutoTripStillnessEvidence()
        g.observeActivity(at: 0, kind: "stationary")
        for t in 0...70 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertNil(g.evaluate(now: 71, accelerationG: .infinity, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        for t in 100..<180 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertEqual(g.evaluate(now: 180, accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false), "stationary")
    }

    func testFusedResumedMovementResetsAccumulatedTime() {
        var g = AutoTripStillnessEvidence()
        g.observeActivity(at: 0, kind: "stationary")
        for t in 0...70 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertNil(g.evaluate(now: 71, accelerationG: 0.01, rotationRad: 0.01, gpsMoving: true, gpsStationary: false))
        g.observeActivity(at: 72, kind: "stationary")
        for t in 72..<152 {
            XCTAssertNil(g.evaluate(now: Double(t), accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false))
        }
        XCTAssertEqual(g.evaluate(now: 152, accelerationG: 0.01, rotationRad: 0.01, gpsMoving: false, gpsStationary: false), "stationary")
    }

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

    private func startGateFix(_ start: Date, seconds: Double, meters: Double,
                              speed: Double = 8, hAcc: Double = 3, speedAcc: Double = 0.5) -> CLLocation {
        CLLocation(coordinate: .init(latitude: 52 + meters/111195, longitude: 4),
            altitude: 0, horizontalAccuracy: hAcc, verticalAccuracy: 5, course: 0,
            courseAccuracy: 1, speed: speed, speedAccuracy: speedAcc,
            timestamp: start.addingTimeInterval(seconds))
    }

    func testAutomaticStartGateRejectsStationaryAndUnknownSpeed() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripGPSStartEvidence()
        for seconds in 0...90 {
            let at = start.addingTimeInterval(Double(seconds))
            let speed = seconds % 2 == 0 ? 0.94 : -1
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: Double(seconds % 3),
                                         speed: speed, speedAcc: 1), now: at)
            XCTAssertFalse(evidence.canConfirm(now: at))
        }
    }

    func testAutomaticStartGateRejectsCachedFixesAndStationaryFalseSpeed() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripGPSStartEvidence()
        for seconds in 0...20 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: 0, meters: 0), now: at)
            XCTAssertFalse(evidence.canConfirm(now: at))
        }
        evidence = AutoTripGPSStartEvidence()
        for seconds in 0...20 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: 0), now: at)
            XCTAssertFalse(evidence.canConfirm(now: at))
        }
    }

    func testAutomaticStartGateRejectsGpsJumpsAndInaccurateFixes() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripGPSStartEvidence()
        for seconds in 0...20 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: Double(seconds % 2) * 500), now: at)
            XCTAssertFalse(evidence.canConfirm(now: at))
        }
        evidence = AutoTripGPSStartEvidence()
        for seconds in 0...20 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: Double(seconds) * 8,
                                         hAcc: 100), now: at)
            XCTAssertFalse(evidence.canConfirm(now: at))
        }
    }

    func testAutomaticStartGateConfirmsSustainedMovementAndExpires() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripGPSStartEvidence()
        for seconds in 0...8 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: Double(seconds) * 8), now: at)
            XCTAssertEqual(evidence.canConfirm(now: at), seconds == 8)
        }
        XCTAssertFalse(evidence.canConfirm(now: start.addingTimeInterval(14)))
        evidence.observe(startGateFix(start, seconds: 30, meters: 240), now: start.addingTimeInterval(30))
        XCTAssertFalse(evidence.canConfirm(now: start.addingTimeInterval(30)))
    }

    func testAutomaticStartGateNeedsFreshMovementAfterStationaryStop() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripGPSStartEvidence()
        for seconds in 0...8 {
            let at = start.addingTimeInterval(Double(seconds))
            evidence.observe(startGateFix(start, seconds: Double(seconds), meters: Double(seconds) * 8), now: at)
        }
        XCTAssertTrue(evidence.canConfirm(now: start.addingTimeInterval(8)))
        evidence.observe(startGateFix(start, seconds: 9, meters: 64, speed: 0), now: start.addingTimeInterval(9))
        XCTAssertFalse(evidence.canConfirm(now: start.addingTimeInterval(9)))
        evidence.observe(startGateFix(start, seconds: 10, meters: 72), now: start.addingTimeInterval(10))
        XCTAssertFalse(evidence.canConfirm(now: start.addingTimeInterval(10)))
    }

    func testActivityWindowSummaryPreservesWalkingAndAutomotiveShares() {
        let mixed = ActivityWindowSummary(durations: ["walking": 12, "automotive": 3])
        XCTAssertEqual(mixed.dominant, "walking")
        XCTAssertEqual(mixed.shares["walking"] ?? -1, 0.8, accuracy: 0.00001)
        XCTAssertEqual(mixed.shares["automotive"] ?? -1, 0.2, accuracy: 0.00001)
        XCTAssertEqual(mixed.shares["unknown"], 0)
        XCTAssertEqual(ActivityWindowSummary(durations: ["automotive": 15]).dominant, "automotive")
        XCTAssertEqual(ActivityWindowSummary(durations: [:]).dominant, "unknown")
    }

    func testPedestrianExitThirtySecondsForAllThreeActivities() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        for kind in ["walking","running","cycling"] {
            var evidence = AutoTripPedestrianExitEvidence()
            evidence.observe(kind: kind, high: true, now: 100, wall: start,
                             age: 0, tripAge: 100, contradictoryMotion: false)
            XCTAssertNil(evidence.confirmed(now: 129, contradictoryMotion: false))
            XCTAssertEqual(evidence.confirmed(now: 130, contradictoryMotion: false), start)
            XCTAssertNil(evidence.confirmed(now: 130, contradictoryMotion: true))
            XCTAssertNil(evidence.confirmed(now: 161, contradictoryMotion: false))
        }
    }

    func testPedestrianExitNeverCreditsUnknownAndResetsOnVehicle() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripPedestrianExitEvidence()
        evidence.observe(kind: nil, high: false, now: 0, wall: start,
                         age: 0, tripAge: 100, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 100, contradictoryMotion: false))
        evidence.observe(kind: "walking", high: true, now: 100, wall: start,
                         age: 0, tripAge: 100, contradictoryMotion: false)
        evidence.observe(kind: nil, high: false, now: 120, wall: start.addingTimeInterval(20),
                         age: 0, tripAge: 120, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 125, contradictoryMotion: false))
        evidence.observe(kind: "walking", high: true, now: 125, wall: start.addingTimeInterval(25),
                         age: 0, tripAge: 125, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 134, contradictoryMotion: false))
        XCTAssertEqual(evidence.confirmed(now: 135, contradictoryMotion: false), start)
        evidence.observe(kind: "automotive", high: true, now: 136, wall: start.addingTimeInterval(36),
                         age: 0, tripAge: 136, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 200, contradictoryMotion: false))
    }

    func testPedestrianExitLongUnknownAndLowConfidenceCannotConfirm() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = AutoTripPedestrianExitEvidence()
        evidence.observe(kind: "walking", high: false, now: 0, wall: start,
                         age: 0, tripAge: 100, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 35, contradictoryMotion: false))
        evidence.observe(kind: nil, high: false, now: 35, wall: start.addingTimeInterval(35),
                         age: 0, tripAge: 135, contradictoryMotion: false)
        evidence.observe(kind: "walking", high: true, now: 50, wall: start.addingTimeInterval(50),
                         age: 0, tripAge: 150, contradictoryMotion: false)
        XCTAssertNil(evidence.confirmed(now: 79, contradictoryMotion: false))
        XCTAssertEqual(evidence.confirmed(now: 80, contradictoryMotion: false), start.addingTimeInterval(50))
    }

    func testWalkingSpeedVetoDoesNotTreatRunningOrCyclingAsCar() {
        var gps = DayMonitoringManager.GPSStopEvidence()
        gps.observe(now: 10, speed: 5, hAcc: 4, speedAccuracy: 0.3, age: 0)
        XCTAssertTrue(gps.contradictsPedestrian(kind: "walking", now: 10))
        XCTAssertFalse(gps.contradictsPedestrian(kind: "running", now: 10))
        XCTAssertFalse(gps.contradictsPedestrian(kind: "cycling", now: 10))
        gps.observe(now: 11, speed: 22, hAcc: 4, speedAccuracy: 0.3, age: 0)
        XCTAssertTrue(gps.contradictsPedestrian(kind: "cycling", now: 11))
    }

    func testDrivingEventEligibilityRequiresAutomotiveAndFreshGps() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let fix = startGateFix(start, seconds: 0, meters: 0, speed: 12)
        XCTAssertTrue(DrivingEventEligibility.permits(automotive: true, location: fix, now: start))
        XCTAssertFalse(DrivingEventEligibility.permits(automotive: false, location: fix, now: start))
        XCTAssertFalse(DrivingEventEligibility.permits(automotive: true, location: nil, now: start))
        XCTAssertFalse(DrivingEventEligibility.permits(automotive: true, location: fix, now: start.addingTimeInterval(6)))
        XCTAssertFalse(DrivingEventEligibility.permits(automotive: true,
            location: startGateFix(start, seconds: 0, meters: 0, speed: 0), now: start))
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

    func testManualFinishRequiresSixtyMinutesOfContinuousStationaryEvidence() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = ManualFinishEvidence()
        evidence.observeActivity(.stationary, highConfidence: true, observed: start)
        for seconds in 0..<3600 {
            let at = start.addingTimeInterval(Double(seconds))
            let fix = CLLocation(coordinate: .init(latitude: 52, longitude: 4), altitude: 0,
                                 horizontalAccuracy: 5, verticalAccuracy: 5, course: -1,
                                 courseAccuracy: -1, speed: -1, speedAccuracy: -1, timestamp: at)
            XCTAssertNil(evidence.observeFix(fix, now: at))
            XCTAssertNil(evidence.observeMotion(accelerationG: 0.003, rotationRad: 0.003, now: at))
        }
        XCTAssertEqual(evidence.observeMotion(accelerationG: 0.003, rotationRad: 0.003,
            now: start.addingTimeInterval(3600))?.activity, .stationary)
        evidence = ManualFinishEvidence()
        evidence.observeActivity(.stationary, highConfidence: true, observed: start)
        XCTAssertNil(evidence.observeMotion(accelerationG: 0.001, rotationRad: 0.001, now: start))
        XCTAssertNil(evidence.observeMotion(accelerationG: 0.001, rotationRad: 0.001,
            now: start.addingTimeInterval(3600)))
    }

    func testManualStillnessRequiresPositiveEvidenceAndVetoesVehicleMotion() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var unknown = ManualFinishEvidence()
        for seconds in 0...3700 {
            XCTAssertNil(unknown.observeMotion(accelerationG: 0.002, rotationRad: 0.002,
                now: start.addingTimeInterval(Double(seconds))))
        }
        var driving = ManualFinishEvidence()
        driving.observeActivity(.stationary, highConfidence: true, observed: start)
        for seconds in 0...3700 {
            let at = start.addingTimeInterval(Double(seconds))
            if seconds == 100 { driving.observeActivity(nil, highConfidence: true, observed: at, automotive: true) }
            XCTAssertNil(driving.observeMotion(accelerationG: 0.002, rotationRad: 0.002, now: at))
        }
    }

    func testConfirmedDistanceRejectsDriftAndInvalidSpeed() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        func fix(_ sec: Double, _ latitude: Double, _ speed: Double) -> CLLocation {
            CLLocation(coordinate: .init(latitude: latitude, longitude: 4), altitude: 0,
                horizontalAccuracy: 3, verticalAccuracy: 5, course: 0, courseAccuracy: 1,
                speed: speed, speedAccuracy: 0.3, timestamp: start.addingTimeInterval(sec))
        }
        XCTAssertEqual(ConfirmedGPSDistance.segmentMeters(fix(0,52,-1), fix(1,52.0001,-1)), 0)
        XCTAssertEqual(ConfirmedGPSDistance.segmentMeters(fix(0,52,0), fix(1,52.0001,0)), 0)
        XCTAssertGreaterThan(ConfirmedGPSDistance.segmentMeters(fix(0,52,11), fix(1,52.0001,11)), 10)
        XCTAssertEqual(ConfirmedGPSDistance.segmentMeters(fix(0,52,11), fix(1,52.01,11)), 0)
    }

    func testManualFinishWalkingThreeMinutesAndVehicleOrUnknownReset() {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        var evidence = ManualFinishEvidence()
        func fix(_ seconds: Double, speed: Double = 1.2, accuracy: Double = 0.3) -> CLLocation {
            CLLocation(coordinate: CLLocationCoordinate2D(latitude: 52, longitude: 4),
                       altitude: 0, horizontalAccuracy: 5, verticalAccuracy: 5,
                       course: 0, courseAccuracy: 1, speed: speed, speedAccuracy: accuracy,
                       timestamp: start.addingTimeInterval(seconds))
        }
        evidence.observeActivity(.walking, highConfidence: true, observed: start)
        for seconds in stride(from: 0.0, to: 180.0, by: 10) {
            if seconds == 90 { evidence.observeActivity(.walking, highConfidence: true, observed: start.addingTimeInterval(seconds)) }
            XCTAssertNil(evidence.observeFix(fix(seconds), now: start.addingTimeInterval(seconds)))
        }
        let decision = evidence.observeFix(fix(180), now: start.addingTimeInterval(180))
        XCTAssertEqual(decision?.activity, .walking)
        XCTAssertEqual(decision?.since, start)
        evidence.observeActivity(nil, highConfidence: true, observed: start.addingTimeInterval(181))
        XCTAssertNil(evidence.observeFix(fix(181), now: start.addingTimeInterval(181)))
        evidence.observeActivity(.walking, highConfidence: true, observed: start.addingTimeInterval(182))
        XCTAssertNil(evidence.observeFix(fix(182, speed: 15), now: start.addingTimeInterval(182)))
        XCTAssertNil(evidence.observeFix(fix(183, accuracy: -1), now: start.addingTimeInterval(183)))
        evidence.observeActivity(.stationary, highConfidence: false, observed: start.addingTimeInterval(184))
        XCTAssertNil(evidence.observeFix(fix(184, speed: 0), now: start.addingTimeInterval(184)))
    }

}
