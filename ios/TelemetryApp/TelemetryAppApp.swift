//
//  TelemetryAppApp.swift
//  TelemetryApp
//

import SwiftUI
import UIKit

final class AppDelegate: NSObject, UIApplicationDelegate {

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        
//#if DEBUG
//   if UserDefaults.standard.bool(forKey: "reset_logs_two") == false {
//       FileLogger.shared.reset()
//       UserDefaults.standard.set(true, forKey: "reset_logs_two")
//   }
//#endif
        
//        cleanupSplashBoardSnapshots()
        
        SensorManager.shared.configure()
        let fromLocation = launchOptions?[.location] != nil
        DayMonitoringManager.shared.bootstrapFromPersistedIntent(
            reason: fromLocation ? "location_launch" : "process_launch")
        return true
    }
    
    func cleanupSplashBoardSnapshots() {
        let libraryURL = FileManager.default.urls(
            for: .libraryDirectory,
            in: .userDomainMask
        )[0]

        let splashBoardURL = libraryURL.appendingPathComponent("SplashBoard")
        try? FileManager.default.removeItem(at: splashBoardURL)
    }

    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        if identifier == "com.telemetryapp.dashcam.crashupload" {
            DashcamBackgroundSessionBridge.shared.completionHandler = completionHandler
        } else {
            completionHandler()
        }
    }
}

@main
struct TelemetryAppApp: App {
    
    @UIApplicationDelegateAdaptor(AppDelegate.self) var appDelegate
    @Environment(\.scenePhase) private var scenePhase

    @StateObject private var sensorManager = SensorManager.shared
    @StateObject private var dayMonitoring = DayMonitoringManager.shared
    @StateObject private var languageManager = LanguageManager()
    @StateObject private var dashcamManager: DashcamManager
    private let archiveStore: VideoArchiveStore

    init() {
        // 🔹 Однократная инициализация глобального состояния
        SensorManager.shared.configure()
        UsageAnalytics.shared.configure(deviceID: SensorManager.shared.deviceIdForDisplay)
        let stack = Self.makeDashcamStack(sensorManager: SensorManager.shared)
            _dashcamManager = StateObject(wrappedValue: stack.0)
            self.archiveStore = stack.1
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(sensorManager)
                .environmentObject(dayMonitoring)
                .environmentObject(languageManager)
                .environmentObject(dashcamManager)
                .onAppear {
                    if UIApplication.shared.applicationState == .active {
                        UsageAnalytics.shared.phaseChanged("app_foreground")
                    }
                }
                .onChange(of: scenePhase) { phase in
                    switch phase {
                    case .background:
                        UsageAnalytics.shared.phaseChanged("app_background")
                        dashcamManager.applicationWillResignActive()

                    case .active:
                        UsageAnalytics.shared.phaseChanged("app_foreground")
                        UsageAnalytics.shared.observePermissions(location: sensorManager.locationAuthorizationStatus, precise: sensorManager.hasPreciseLocationPermission)
                        dayMonitoring.bootstrapFromPersistedIntent(reason: "active")
                        NetworkManager.shared.recoverPendingTripsOnForeground()
                        dashcamManager.applicationDidBecomeActive()

                    case .inactive:
                        break

                    @unknown default:
                        break
                    }
                }
        }
        
        
    }
}

