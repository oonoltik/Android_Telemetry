import XCTest
@testable import TelemetryApp

@MainActor
final class UsageEventDeliveryTests: XCTestCase {
    private func store() throws -> (UsageEventStore, URL) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        return (try UsageEventStore(directory: url), url)
    }
    private func event(_ time: Double) throws -> UsageEvent {
        try UsageEvent(type: "app_foreground", version: "1.0.4", build: 3,
                       occurredAt: Date(timeIntervalSince1970: time))
    }
    private func ids(_ data: Data) throws -> [String] {
        try JSONDecoder().decode(UsageEventBatch.self, from: data).events.map(\.event_id)
    }
    private func ack(_ ids: [String]) throws -> Data {
        try JSONEncoder().encode(UsageEventAcknowledgement(accepted_event_ids: ids))
    }
    func testEUConfirmedPartialAckSendsOnlyRemainingToRU() async throws {
        let (s, dir) = try store()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try event(1), b = try event(2)
        try s.append(a); try s.append(b)
        let delivery = UsageEventDelivery(store: s) { route, data, refresh in
            XCTAssertFalse(refresh)
            if route == .eu {
                XCTAssertEqual(try self.ids(data), [a.event_id,b.event_id])
                return (200, try self.ack([a.event_id]))
            }
            XCTAssertEqual(try self.ids(data), [b.event_id])
            return (200, try self.ack([b.event_id]))
        }
        let result = try await delivery.deliverNext()
        XCTAssertEqual(result, .progressed)
        XCTAssertTrue(try s.pending().isEmpty)
    }
    func testFallback503NeverDeletesAndRestartRetainsIDs() async throws {
        let (s, dir) = try store()
        defer { try? FileManager.default.removeItem(at: dir) }
        let e = try event(1)
        try s.append(e)
        let delivery = UsageEventDelivery(store: s) { route, data, _ in
            XCTAssertEqual(try self.ids(data), [e.event_id])
            if route == .eu { throw URLError(.timedOut) }
            return (503, try self.ack([e.event_id]))
        }
        let result = try await delivery.deliverNext()
        XCTAssertEqual(result, .retry)
        XCTAssertEqual(try UsageEventStore(directory: dir).pending(), [e])
    }
    func testAuthRetryAndRejectedSingletonDoNotBlockNext() async throws {
        let (s, dir) = try store()
        defer { try? FileManager.default.removeItem(at: dir) }
        let a = try event(1), b = try event(2)
        try s.append(a); try s.append(b)
        var refreshCount = 0
        let delivery = UsageEventDelivery(store: s) { route, data, refresh in
            XCTAssertEqual(route, .eu)
            let ids = try self.ids(data)
            if ids.contains(a.event_id) {
                if !refresh { return (401, Data()) }
                refreshCount += 1
                return (400, Data())
            }
            return (200, try self.ack(ids))
        }
        let first = try await delivery.deliverNext()
        XCTAssertEqual(first, .progressed)
        XCTAssertEqual(try s.pending(), [b])
        let second = try await delivery.deliverNext()
        XCTAssertEqual(second, .progressed)
        XCTAssertEqual(refreshCount, 2)
        XCTAssertTrue(try s.pending().isEmpty)
    }
    func testCancellationPreservesUnconfirmedEvent() async throws {
        let (s, dir) = try store()
        defer { try? FileManager.default.removeItem(at: dir) }
        let e = try event(1)
        try s.append(e)
        let delivery = UsageEventDelivery(store: s) { _, _, _ in throw CancellationError() }
        do {
            _ = try await delivery.deliverNext()
            XCTFail("Expected cancellation")
        } catch is CancellationError {}
        XCTAssertEqual(try s.pending(), [e])
    }
}
