import XCTest

final class AutomaticTripControlsTests: XCTestCase {
    @MainActor
    func testAdaptiveVisualLayout() throws {
        let app = XCUIApplication()
        let ru = ProcessInfo.processInfo.environment["DT_AUDIT_RU"] == "1"
        app.launchArguments += ["-didShowPermissionOnboarding", "YES",
                                "-trackingMode", "single_trip",
                                "-usage_analytics_opt_in_v1", "NO",
                                "-app_language", ru ? "ru" : "en"]
        app.launch()
        func snap(_ name: String) {
            let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
            a.name = "layout18_" + name
            a.lifetime = .keepAlways
            add(a)
            print("LAYOUT18_SCREEN \(name) frame=\(app.frame)")
        }
        func reveal(_ element: XCUIElement) -> Bool {
            for _ in 0..<12 {
                if element.exists && element.isHittable { return true }
                app.swipeUp()
            }
            return element.exists && element.isHittable
        }
        XCTAssertTrue(app.buttons["manual_trip_start"].waitForExistence(timeout: 20))
        snap("home_top")
        XCTAssertTrue(reveal(app.switches["automatic_trip_monitoring"]))
        snap("monitor")
        let fish = app.buttons["save_fish_game"]
        XCTAssertTrue(reveal(fish))
        fish.tap()
        let close = app.buttons["fish_close"]
        XCTAssertTrue(close.waitForExistence(timeout: 10))
        XCTAssertTrue(close.isHittable)
        XCTAssertGreaterThanOrEqual(close.frame.minY, 20)
        XCTAssertGreaterThanOrEqual(close.frame.height, 44)
        let hint = app.staticTexts["fish_hint"]
        XCTAssertTrue(hint.exists)
        let initiallyVisible = app.frame.contains(hint.frame) && hint.isHittable
        snap("fish")
        print("LAYOUT18_FISH close=\(close.frame) hint=\(hint.frame) initiallyVisible=\(initiallyVisible)")
        XCTAssertTrue(reveal(hint))
        if !initiallyVisible { snap("fish_hint_scrolled") }
        for _ in 0..<12 { if close.isHittable { break }; app.swipeDown() }
        XCTAssertTrue(close.isHittable)
        close.tap()
        let video = app.buttons["video_archive"]
        for _ in 0..<12 { if video.exists && video.isHittable { break }; app.swipeDown() }
        XCTAssertTrue(video.exists && video.isHittable)
        video.tap()
        let select = app.buttons[ru ? "Выбрать все" : "Select all"].firstMatch
        _ = select.waitForExistence(timeout: 2)
        snap("video_archive")
        let back = app.buttons[ru ? "Закрыть" : "Close"].firstMatch
        if back.waitForExistence(timeout: 3) && back.isHittable { back.tap() }
        else { app.terminate(); app.launch() }
        let trip = app.buttons["trip_archive"]
        for _ in 0..<12 { if trip.exists && trip.isHittable { break }; app.swipeDown() }
        XCTAssertTrue(trip.exists && trip.isHittable)
        trip.tap()
        snap("trip_archive")
        app.terminate(); app.launch()
        let settings = app.buttons[ru ? "Настройки" : "Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 5))
        settings.tap()
        snap("settings")
    }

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
