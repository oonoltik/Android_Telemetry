import XCTest

final class AutomaticTripControlsTests: XCTestCase {
    @MainActor
    func testPublicAutomaticModeExposesSwitch() {
        let app = XCUIApplication()
        // Launch-only preferences, not a bypass of OS permission checks.
        app.launchArguments += ["-didShowPermissionOnboarding", "YES",
                                "-trackingMode", "day_monitoring",
                                "-usage_analytics_opt_in_v1", "NO"]
        app.launch()
        let mode = app.segmentedControls["trip_tracking_mode"]
        XCTAssertTrue(mode.waitForExistence(timeout: 15), "Public mode selector missing")
        let toggle = app.switches["automatic_trip_monitoring"]
        if !toggle.exists { app.swipeUp() }
        XCTAssertTrue(toggle.waitForExistence(timeout: 10), "Automatic monitoring switch missing")
    }
}
