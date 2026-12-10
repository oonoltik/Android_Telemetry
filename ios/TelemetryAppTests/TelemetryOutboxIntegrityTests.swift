import XCTest
@testable import TelemetryApp
@MainActor
final class TelemetryOutboxIntegrityTests: XCTestCase {
    func testCompactHeaderRestoresOldDiskFormatWithoutDecodingSamples() throws {
        let id = UUID().uuidString
        let batchID = UUID().uuidString
        let json = """
        {"id":"\(id)","createdAt":0,"sessionId":"trip",
         "batch":{"session_id":"trip","batch_id":"\(batchID)","batch_seq":7,"samples":"not decoded by header"}}
        """
        let data = Data(json.utf8)
        let ref = try JSONDecoder().decode(NetworkManager.IngestQueueReference.self, from: data)
        XCTAssertEqual(ref.id, id)
        XCTAssertEqual(ref.sessionId, "trip")
        XCTAssertEqual(ref.batchSeq, 7)
        XCTAssertEqual(ref.batchID, batchID)
        XCTAssertThrowsError(try JSONDecoder().decode(NetworkManager.PendingIngestItem.self, from: data))
    }

    func testMismatchedSessionHeaderRejected() {
        let json = """
        {"id":"\(UUID().uuidString)","createdAt":0,"sessionId":"trip",
         "batch":{"session_id":"other","batch_id":"id","batch_seq":7}}
        """
        XCTAssertThrowsError(try JSONDecoder().decode(NetworkManager.IngestQueueReference.self, from: Data(json.utf8)))
    }

    func testDuplicateAckDoesNotInflateDeliveryCountAcrossRoutes() throws {
        var stats = NetworkManager.DeliveryStats()
        XCTAssertTrue(stats.acknowledge(batchID: "one", route: .eu))
        XCTAssertFalse(stats.acknowledge(batchID: "one", route: .ru))
        let restored = try JSONDecoder().decode(NetworkManager.DeliveryStats.self, from: JSONEncoder().encode(stats))
        var reopened = restored
        XCTAssertFalse(reopened.acknowledge(batchID: "one", route: .ru))
        XCTAssertTrue(reopened.acknowledge(batchID: "two", route: .ru))
        XCTAssertEqual(reopened.euBatches, 1)
        XCTAssertEqual(reopened.ruBatches, 1)
    }

    func testReportMustBeCompleteBeforeShowing100Percent() {
        XCTAssertFalse(TripCompletionPolicy.reportComplete(expected: 8, received: 7, missing: 0, maxSeq: 6))
        XCTAssertFalse(TripCompletionPolicy.reportComplete(expected: 8, received: 8, missing: 1, maxSeq: 8))
        XCTAssertFalse(TripCompletionPolicy.reportComplete(expected: 8, received: 8, missing: 0, maxSeq: 6))
        XCTAssertTrue(TripCompletionPolicy.reportComplete(expected: 8, received: 8, missing: 0, maxSeq: 7))
        XCTAssertEqual(TripCompletionPolicy.coverage(expected: 8, acknowledged: 8, received: 7, missing: 0, maxSeq: 6, queued: false), 0.875)
        XCTAssertEqual(TripCompletionPolicy.coverage(expected: 8, acknowledged: 8, received: 8, missing: 1, maxSeq: 8, queued: false), 0.99)
        XCTAssertEqual(TripCompletionPolicy.coverage(expected: 8, acknowledged: 8, received: 8, missing: 0, maxSeq: 7, queued: false), 1)
    }
}
