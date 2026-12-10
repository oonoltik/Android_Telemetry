import XCTest
@testable import TelemetryApp
@MainActor
final class TripEndReasonTests: XCTestCase {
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
}
