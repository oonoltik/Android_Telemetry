import XCTest
@testable import TelemetryApp
@MainActor
final class OperationalUsageTests: XCTestCase {
    func testGPSFreshnessAndAccuracy() {
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: nil, accuracy: nil), "fix_missing")
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: 16, accuracy: 10), "fix_missing")
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: -6, accuracy: 10), "fix_missing")
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: 5, accuracy: -1), "fix_missing")
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: 5, accuracy: 101), "poor_accuracy")
        XCTAssertEqual(OperationalUsageTracker.gpsState(age: 15, accuracy: 100), "fix_available")
    }
    func testPathIsNotProofOfInternet() {
        XCTAssertEqual(OperationalUsageTracker.networkState(pathStatus: "satisfied"), "not_validated")
        XCTAssertEqual(OperationalUsageTracker.networkState(pathStatus: "unsatisfied"), "unavailable")
        XCTAssertEqual(OperationalUsageTracker.networkState(pathStatus: nil), "unknown")
    }
    func testTransitionsAndFiveSecondThrottle() {
        var t = OperationalUsageTracker()
        let first = t.tick(now: 10, gps: "fix_available", network: "not_validated", thermal: "nominal", batteryLevel: 0.9, charging: false)
        XCTAssertEqual(first.count, 3)
        XCTAssertTrue(t.tick(now: 14, gps: "fix_missing", network: "unavailable", thermal: "serious", batteryLevel: 0.9, charging: false).isEmpty)
        let next = t.tick(now: 15, gps: "fix_missing", network: "unavailable", thermal: "serious", batteryLevel: 0.89, charging: false)
        XCTAssertTrue(next.contains { $0.type == "gps_state_duration" && $0.durationMS == 5000 && $0.kind == "fix_available" })
        XCTAssertTrue(next.contains { $0.type == "network_state_changed" && $0.kind == "unavailable" })
        XCTAssertTrue(next.contains { $0.type == "thermal_status" && $0.result == "serious" })
        let end = t.end(now: 16)
        XCTAssertTrue(end.contains { $0.type == "battery_discharge" && $0.count == 100 && $0.durationMS == 5000 })
        XCTAssertTrue(end.contains { $0.type == "gps_state_duration" && $0.kind == "fix_missing" && $0.durationMS == 1000 })
    }
    func testSuspensionAndChargingExcluded() {
        var t = OperationalUsageTracker()
        _ = t.tick(now: 10, gps: "fix_missing", network: "unavailable", thermal: "nominal", batteryLevel: 0.9, charging: false)
        _ = t.tick(now: 15, gps: "fix_missing", network: "unavailable", thermal: "nominal", batteryLevel: 0.89, charging: false)
        let resumed = t.tick(now: 1000, gps: "fix_available", network: "not_validated", thermal: "fair", batteryLevel: 0.5, charging: false)
        XCTAssertTrue(resumed.contains { $0.type == "battery_discharge" && $0.count == 100 && $0.durationMS == 5000 })
        XCTAssertTrue(resumed.contains { $0.type == "gps_state_duration" && $0.durationMS == 5000 })
        _ = t.tick(now: 1005, gps: "fix_available", network: "not_validated", thermal: "fair", batteryLevel: 0.51, charging: true)
        _ = t.tick(now: 1010, gps: "fix_available", network: "not_validated", thermal: "fair", batteryLevel: 0.50, charging: false)
        XCTAssertFalse(t.end(now: 1010).contains { $0.type == "battery_discharge" })
    }
}
