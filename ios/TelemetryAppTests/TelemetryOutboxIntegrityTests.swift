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

    private func recoverySeed(id: String, at: Date, reason: String? = nil, expected: Int = 0) -> PendingTripFinish {
        let iso = ISO8601DateFormatter().string(from: at)
        return PendingTripFinish(session_id: id, driver_id: "driver-test", device_id: "device-test",
            client_ended_at: iso, created_at: iso, tracking_mode: "single_trip", transport_mode: "unknown",
            trip_duration_sec: reason == nil ? nil : 60, finish_reason: reason, client_metrics: nil,
            device_context_json: nil, tail_activity_context_json: nil, app_version: "1.0.4", app_build: "19",
            ios_version: "test", device_model: "test", locale: "ru_RU", timezone: "UTC", expected_batches_count: expected)
    }

    func testActiveTripJournalRecoversOriginalIdentityAfterProcessDeath() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let id = UUID().uuidString
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let active = ActiveTripRecoveryJournal(directory: dir)
        try active.begin(recoverySeed(id: id, at: start), startedAt: start)
        XCTAssertTrue(try active.interruptedFinishes().isEmpty)
        try active.noteBatch(sessionID: id, sequence: 0, durableAt: start.addingTimeInterval(15))
        try active.noteBatch(sessionID: id, sequence: 1, durableAt: start.addingTimeInterval(30))
        XCTAssertTrue(try active.interruptedFinishes().isEmpty)
        let relaunched = ActiveTripRecoveryJournal(directory: dir)
        let finish = try XCTUnwrap(relaunched.interruptedFinishes().first)
        XCTAssertEqual(finish.session_id, id)
        XCTAssertEqual(finish.driver_id, "driver-test")
        XCTAssertEqual(finish.device_id, "device-test")
        XCTAssertEqual(finish.finish_reason, "process_restart")
        XCTAssertEqual(finish.expected_batches_count, 2)
        XCTAssertEqual(finish.trip_duration_sec, 30)
        XCTAssertNil(finish.client_metrics)
        XCTAssertEqual(finish.client_ended_at, ISO8601DateFormatter().string(from: start.addingTimeInterval(30)))
        try relaunched.complete(id)
        XCTAssertTrue(try ActiveTripRecoveryJournal(directory: dir).interruptedFinishes().isEmpty)
    }

    func testRestoredPacketHeaderRepairsJournalWithoutDuplicateCounting() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let id = UUID().uuidString
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let active = ActiveTripRecoveryJournal(directory: dir)
        try active.begin(recoverySeed(id: id, at: start), startedAt: start)
        try active.noteBatch(sessionID: id, sequence: 0, durableAt: start.addingTimeInterval(15))
        let relaunched = ActiveTripRecoveryJournal(directory: dir)
        // Simulate the crash window after writing the second ingest file but before its journal update.
        let refID = UUID().uuidString
        let batchID = UUID().uuidString
        let time = start.addingTimeInterval(30).timeIntervalSinceReferenceDate
        let json = """
        {"id":"\(refID)","createdAt":\(time),"sessionId":"\(id)",
         "batch":{"session_id":"\(id)","batch_id":"\(batchID)","batch_seq":1}}
        """
        let ref = try JSONDecoder().decode(NetworkManager.IngestQueueReference.self, from: Data(json.utf8))
        try relaunched.noteBatch(sessionID: ref.sessionId, sequence: ref.batchSeq, durableAt: ref.createdAt)
        try relaunched.noteBatch(sessionID: ref.sessionId, sequence: ref.batchSeq, durableAt: ref.createdAt)
        try relaunched.noteBatch(sessionID: id, sequence: 0, durableAt: start.addingTimeInterval(15))
        let finish = try XCTUnwrap(relaunched.interruptedFinishes().first)
        XCTAssertEqual(finish.expected_batches_count, 2)
        XCTAssertEqual(finish.trip_duration_sec, 30)
    }

    func testNormalStopSnapshotSurvivesKillBeforeFinishRequest() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let id = UUID().uuidString
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let active = ActiveTripRecoveryJournal(directory: dir)
        try active.begin(recoverySeed(id: id, at: start), startedAt: start)
        try active.noteBatch(sessionID: id, sequence: 2, durableAt: start.addingTimeInterval(45))
        let snapshot = try active.saveFinal(recoverySeed(id: id, at: start.addingTimeInterval(60), reason: "manual_stop", expected: 2))
        XCTAssertEqual(snapshot.expected_batches_count, 3)
        let restored = try XCTUnwrap(ActiveTripRecoveryJournal(directory: dir).interruptedFinishes().first)
        XCTAssertEqual(restored, snapshot)
        XCTAssertEqual(restored.finish_reason, "manual_stop")
    }

    func testEmptyAndCorruptJournalDoNotInventTrips() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let id = UUID().uuidString
        let start = Date()
        let journal = ActiveTripRecoveryJournal(directory: dir)
        try journal.begin(recoverySeed(id: id, at: start), startedAt: start)
        XCTAssertTrue(try ActiveTripRecoveryJournal(directory: dir).interruptedFinishes().isEmpty)
        let path = dir.appendingPathComponent(id + ".json")
        try Data("invalid".utf8).write(to: path)
        XCTAssertThrowsError(try ActiveTripRecoveryJournal(directory: dir).interruptedFinishes())
        XCTAssertTrue(FileManager.default.fileExists(atPath: path.path))
    }

    func testDeferredVideoEndRetainsExactOriginalDeviceAndStopAcrossRestart() throws {
        let request = VideoSessionStopRequest(video_session_id: "vid_test", ended_at: "2026-12-11T21:00:00Z",
            stop_reason: "userButton", final_linked_trip_session_id: "final-trip",
            segments_count: 2, total_size_bytes: 1234, device_id: "original-device")
        let queued = CrashClipCoordinator.PendingServerVideoSessionEnd(request: request, cameraLog: nil)
        let data = try JSONEncoder().encode(queued)
        var restored = try JSONDecoder().decode(CrashClipCoordinator.PendingServerVideoSessionEnd.self, from: data)
        XCTAssertTrue(restored.needsDelivery)
        XCTAssertEqual(restored.request.video_session_id, "vid_test")
        XCTAssertEqual(restored.request.device_id, "original-device")
        XCTAssertEqual(restored.request.final_linked_trip_session_id, "final-trip")
        XCTAssertEqual(restored.request.ended_at, request.ended_at)
        restored.stopConfirmed = true
        XCTAssertFalse(restored.needsDelivery)
    }

    func testClosedArchivePreservesInitialAndFinalTripForLegacyRetry() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try JSONVideoArchiveStore(baseURL: dir)
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let id = try store.createVideoSession(startedAt: start, linkedTripSessionId: "initial")
        XCTAssertNil(try store.closedVideoSession(id: id))
        try store.finishVideoSession(id: id, endedAt: start.addingTimeInterval(10), finalLinkedTripSessionId: "final", stopReason: .userButton)
        let reopened = try JSONVideoArchiveStore(baseURL: dir)
        let record = try XCTUnwrap(reopened.closedVideoSession(id: id))
        XCTAssertEqual(record.linkedTripSessionIdInitial, "initial")
        XCTAssertEqual(record.finalLinkedTripSessionId, "final")
        XCTAssertEqual(record.endedAt, start.addingTimeInterval(10))
        XCTAssertEqual(record.stopReason, .userButton)
    }
}
