import XCTest
@testable import TelemetryApp

@MainActor
final class TelemetryRetryScheduleTests: XCTestCase {
    func testFailedOldestDoesNotBlockAnotherTrip() {
        let now = Date(timeIntervalSince1970: 100)
        var schedule = TelemetryRetrySchedule()
        schedule.deferRetry(id: "old", now: now)
        XCTAssertEqual(schedule.firstReadyIndex(ids: ["old", "new"], now: now), 1)
        XCTAssertNil(schedule.firstReadyIndex(ids: ["old"], now: now))
        XCTAssertEqual(schedule.nextWake(ids: ["old"]), now.addingTimeInterval(10))
        XCTAssertEqual(schedule.firstReadyIndex(ids: ["old"], now: now.addingTimeInterval(10)), 0)
    }
    func testBackoffCappedAndResetOnNetworkReturn() {
        let now = Date(timeIntervalSince1970: 100)
        var schedule = TelemetryRetrySchedule()
        for _ in 0..<20 { schedule.deferRetry(id: "a", now: now) }
        XCTAssertEqual(schedule.nextWake(ids: ["a"]), now.addingTimeInterval(60))
        schedule.reset()
        XCTAssertEqual(schedule.firstReadyIndex(ids: ["a"], now: now), 0)
        XCTAssertNil(schedule.nextWake(ids: ["a"]))
    }
    func testAckRemovesOnlyOwnRetryState() {
        let now = Date(timeIntervalSince1970: 100)
        var schedule = TelemetryRetrySchedule()
        schedule.deferRetry(id: "a", now: now)
        schedule.deferRetry(id: "b", now: now)
        schedule.acknowledge(id: "a")
        XCTAssertEqual(schedule.firstReadyIndex(ids: ["b", "a"], now: now), 1)
        XCTAssertEqual(schedule.nextWake(ids: ["b"]), now.addingTimeInterval(10))
    }
}
