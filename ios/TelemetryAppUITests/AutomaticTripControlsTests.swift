import XCTest

final class AutomaticTripControlsTests: XCTestCase {
    @MainActor
    func testManualControlsAndArchivesStayAvailableWithAutomaticTrips() {
        let app = XCUIApplication()
        app.launchArguments += ["-didShowPermissionOnboarding", "YES",
                                "-trackingMode", "day_monitoring",
                                "-usage_analytics_opt_in_v1", "NO"]
        app.launch()
        XCTAssertTrue(app.buttons["manual_trip_start"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.buttons["manual_trip_stop"].exists)
        XCTAssertTrue(app.buttons["trip_archive"].exists)
        XCTAssertTrue(app.buttons["video_archive"].exists)
        XCTAssertTrue(app.buttons["video_mode"].exists)
        XCTAssertFalse(app.segmentedControls["trip_tracking_mode"].exists)
        app.swipeUp()
        XCTAssertTrue(app.switches["automatic_trip_monitoring"].waitForExistence(timeout: 10))
    }
}
