import XCTest
@testable import TelemetryApp
@MainActor
final class TripEndReasonTests: XCTestCase {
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
