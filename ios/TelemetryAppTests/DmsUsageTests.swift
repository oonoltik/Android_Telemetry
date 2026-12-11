import XCTest
@testable import TelemetryApp
@MainActor
final class DmsUsageTests: XCTestCase {
    func testClosedEyeRingMatchesOriginal150FrameWindow() {
        var ring = DmsClosedEyeWindow()
        var reference: [Bool] = []
        for i in 0..<3000 {
            let closed = (i % 37 < 12) || (i % 89 > 80)
            reference.append(closed)
            if reference.count > 150 { reference.removeFirst() }
            ring.append(closed)
            XCTAssertEqual(ring.count, reference.count)
            XCTAssertEqual(ring.closedCount, reference.filter { $0 }.count)
            XCTAssertEqual(ring.ratio, Double(reference.filter { $0 }.count) / Double(reference.count))
        }
        ring.reset()
        XCTAssertEqual(ring.count, 0)
        XCTAssertEqual(ring.ratio, 0)
        for i in 0..<200 {
            ring.append(i % 2 == 0)
        }
        XCTAssertEqual(ring.count, 150)
        XCTAssertEqual(ring.closedCount, 75)
    }

    func testActivityGateRejectsLateFramesAcrossStopsAndRestarts() {
        let gate = DmsActivityGate()
        XCTAssertFalse(gate.observe(frameAt: 1))
        gate.begin(at: 10)
        XCTAssertFalse(gate.observe(frameAt: 9))
        XCTAssertTrue(gate.observe(frameAt: 11))
        XCTAssertTrue(gate.isFresh(at: 12))
        XCTAssertFalse(gate.isFresh(at: 14))
        gate.end()
        XCTAssertFalse(gate.accepts(frameAt: 11))
        XCTAssertFalse(gate.observe(frameAt: 15))
        gate.begin(at: 20)
        XCTAssertFalse(gate.accepts(frameAt: 11))
        XCTAssertTrue(gate.observe(frameAt: 21))
    }

    func testResumeOnlySameActiveTripInForeground() {
        let request = DashcamResumeRequest(tripSessionID: "one", previewWasVisible: true, ownership: .videoImplicit)
        XCTAssertFalse(request.canResume(activeTripID: nil, isForeground: true))
        XCTAssertFalse(request.canResume(activeTripID: "two", isForeground: true))
        XCTAssertFalse(request.canResume(activeTripID: "one", isForeground: false))
        XCTAssertTrue(request.canResume(activeTripID: "one", isForeground: true))
    }

    func testVideoIDAdapterPreservesUUID() throws {
        let id = "vid_12345678-ABCD-1234-ABCD-123456789012"
        let event = try UsageEvent(type: "video_started", version: "1.0", build: 1, videoSessionID: id)
        XCTAssertEqual(event.video_session_id, "12345678-abcd-1234-abcd-123456789012")
        XCTAssertThrowsError(try UsageEvent(type: "video_started", version: "1.0", build: 1,
                                             videoSessionID: "vid_" + String(repeating: "x", count: 36)))
    }

    func testRisingEdgesAcrossWindowAndFaceLoss() {
        var w = DmsWindow(startedAt: 10)
        XCTAssertEqual(w.observe(at: 10, face: true, active: ["microsleep"]), ["microsleep"])
        XCTAssertTrue(w.observe(at: 10.1, face: true, active: ["microsleep"]).isEmpty)
        _ = w.rollover(at: 11)
        XCTAssertTrue(w.observe(at: 11, face: true, active: ["microsleep"]).isEmpty)
        XCTAssertEqual(w.observe(at: 11.1, face: false, active: ["microsleep"]), ["face_missing"])
        XCTAssertEqual(w.observe(at: 11.2, face: true, active: ["microsleep"]), ["microsleep"])
    }

    func testCoverageNeverCreditsSuspendedGapOrOldFrame() {
        var w = DmsWindow(startedAt: 10)
        XCTAssertTrue(w.observe(at: 9, face: true, active: ["yawning"]).isEmpty)
        _ = w.observe(at: 10, face: true, active: [])
        _ = w.observe(at: 10.5, face: false, active: [])
        _ = w.observe(at: 20, face: true, active: [])
        _ = w.observe(at: 20.5, face: true, active: [])
        let result = w.rollover(at: 30)
        XCTAssertEqual(result.0, 20000)
        XCTAssertEqual(result.1, 1000)
        XCTAssertEqual(result.2, 1000)
        XCTAssertEqual(result.3, 4)
    }
}
