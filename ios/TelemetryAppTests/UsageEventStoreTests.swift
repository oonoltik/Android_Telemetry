import XCTest
@testable import TelemetryApp

@MainActor
final class UsageEventStoreTests: XCTestCase {
    func testAnalyticsDefaultOnPreservesExplicitChoice() throws {
        let suite = "usage-preference-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        XCTAssertTrue(UsageAnalytics.enabledPreference(defaults))
        defaults.set(false, forKey: "usage_analytics_opt_in_v1")
        XCTAssertFalse(UsageAnalytics.enabledPreference(defaults))
        defaults.set(true, forKey: "usage_analytics_opt_in_v1")
        XCTAssertTrue(UsageAnalytics.enabledPreference(defaults))
    }

    private func temporaryDirectory() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    }
    private func event(_ time: Double = 1) throws -> UsageEvent {
        try UsageEvent(type: "trip_started", version: "1.0.4", build: 3,
                       occurredAt: Date(timeIntervalSince1970: time), tripSessionID: "test-trip")
    }
    private func ack(_ ids: [String]) throws -> Data {
        try JSONEncoder().encode(UsageEventAcknowledgement(accepted_event_ids: ids))
    }
    func testQueueWithRelativeBaseURL() throws {
        let root = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let relative = URL(fileURLWithPath: "outbox", isDirectory: true,
                           relativeTo: root.appendingPathComponent("", isDirectory: true))
        let store = try UsageEventStore(directory: relative)
        let e = try event()
        try store.append(e)
        XCTAssertEqual(try store.pending(), [e])
    }

    func testRecoveryOfLocalQuarantineKeepsServerRejectedAndInvalidFiles() throws {
        let dir = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try UsageEventStore(directory: dir)
        let valid = try event(1), serverRejected = try event(2)
        let quarantine = dir.appendingPathComponent("rejected", isDirectory: true)
        let legacy = quarantine.appendingPathComponent(UUID().uuidString + ".json")
        try JSONEncoder().encode(valid).write(to: legacy)
        let invalid = quarantine.appendingPathComponent(UUID().uuidString + ".json")
        try Data("invalid".utf8).write(to: invalid)
        try store.append(serverRejected)
        try store.quarantine(serverRejected)
        let reopened = try UsageEventStore(directory: dir)
        XCTAssertEqual(try reopened.pending(), [valid])
        XCTAssertFalse(FileManager.default.fileExists(atPath: legacy.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: invalid.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath:
            quarantine.appendingPathComponent(serverRejected.event_id + ".json").path))
        let again = try UsageEventStore(directory: dir)
        XCTAssertEqual(try again.pending(), [valid])
    }

    func testPersistentIdentityAndIdempotentAppend() throws {
        let dir = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let e = try event()
        let store = try UsageEventStore(directory: dir)
        try store.append(e)
        try store.append(e)
        let reopened = try UsageEventStore(directory: dir)
        XCTAssertEqual(try reopened.pending(), [e])
    }
    func testPartialAckAnd503KeepUnconfirmedRecords() throws {
        let dir = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try UsageEventStore(directory: dir)
        let a = try event(1), b = try event(2)
        try store.append(a); try store.append(b)
        XCTAssertEqual(try store.applyAcknowledgement(status: 503, data: ack([a.event_id]), sent: [a,b]), 0)
        XCTAssertEqual(try store.pending(), [a,b])
        XCTAssertEqual(try store.applyAcknowledgement(status: 200, data: ack([a.event_id]), sent: [a,b]), 1)
        XCTAssertEqual(try store.pending(), [b])
    }
    func testUnrelatedAndMalformedAckDoNotDelete() throws {
        let dir = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try UsageEventStore(directory: dir)
        let a = try event(), b = try event(2)
        try store.append(a); try store.append(b)
        XCTAssertThrowsError(try store.applyAcknowledgement(status: 200, data: ack([b.event_id]), sent: [a]))
        XCTAssertThrowsError(try store.applyAcknowledgement(status: 200, data: Data("{}".utf8), sent: [a]))
        XCTAssertEqual(try store.pending(), [a,b])
    }
    func testValidationAndWireShape() throws {
        let e = try event()
        let data = try UsageEventStore.encodeBatch([e])
        let dict = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let events = try XCTUnwrap(dict["events"] as? [[String: Any]])
        XCTAssertEqual(events[0]["platform"] as? String, "ios")
        XCTAssertEqual(events[0]["occurred_at_ms"] as? Int, 1000)
        XCTAssertNil(events[0]["device_id"])
        XCTAssertThrowsError(try UsageEvent(type: "unknown_event", version: "1.0", build: 1))
        XCTAssertThrowsError(try UsageEvent(type: "app_foreground", version: "1.0", build: 1, kind: "private text"))
        XCTAssertThrowsError(try UsageEventStore.encodeBatch([]))
        XCTAssertThrowsError(try UsageEventStore.encodeBatch(Array(repeating: e, count: 101)))
    }
    func testQuarantineAndOptOutClear() throws {
        let dir = temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try UsageEventStore(directory: dir)
        let a = try event(), b = try event(2)
        try store.append(a); try store.append(b)
        try store.quarantine(a)
        XCTAssertEqual(try store.pending(), [b])
        try store.clear()
        XCTAssertTrue(try store.pending().isEmpty)
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: dir.appendingPathComponent("rejected").path).isEmpty)
    }
}
