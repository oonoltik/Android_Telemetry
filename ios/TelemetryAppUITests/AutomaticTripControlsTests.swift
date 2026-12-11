import XCTest

final class AutomaticTripControlsTests: XCTestCase {
    @MainActor
    func testPublicAutomaticModeUsesOnlyModeSelector() {
        let app = XCUIApplication()
        // Launch-only preferences, not a bypass of OS permission checks.
        app.launchArguments += ["-didShowPermissionOnboarding", "YES",
                                "-trackingMode", "day_monitoring",
                                "-usage_analytics_opt_in_v1", "NO"]
        app.launch()
        let mode = app.segmentedControls["trip_tracking_mode"]
        XCTAssertTrue(mode.waitForExistence(timeout: 15), "Public mode selector missing")
        XCTAssertEqual(mode.buttons.count, 2, "Both tracking modes must remain available")
        XCTAssertFalse(app.switches["automatic_trip_monitoring"].exists, "Redundant switch must be absent")
        app.swipeUp()
        XCTAssertFalse(app.switches["automatic_trip_monitoring"].exists, "Redundant switch must remain absent below fold")
    }
}
