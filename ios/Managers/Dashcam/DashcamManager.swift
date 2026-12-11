import Foundation
import AVFoundation
import AVKit
import UIKit
import Combine
import CoreLocation

protocol DashcamPreviewSessionProvider: AnyObject {
    var previewSession: AVCaptureSession? { get }
}


@MainActor
final class DashcamManager: NSObject, ObservableObject {
    
    // DEBUG LOG EXPORT
    func debug_shareSessionLog() {
        let url = FileLogger.shared.currentLogURL()
        let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)

        guard let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene,
              let root = scene.windows.first?.rootViewController else { return }

        root.present(vc, animated: true)
    }

    func debug_printSessionLog() {
        let url = FileLogger.shared.currentLogURL()
        print("LOG FILE =", url.path)

        if let text = try? String(contentsOf: url, encoding: .utf8) {
            print("===== SESSION.LOG =====")
            print(text)
            print("===== END LOG =====")
        } else {
            print("failed to read log")
        }
    }
    
    nonisolated private static func __dbg(_ message: String) {
        FileLogger.shared.log(message)
    }
    
    @Published private(set) var state: DashcamRecordingState = .idle {
        didSet {
            sensorManager.suppressAutoFinishWhileDashcamActive =
                (state == .recording || state == .preparing || state == .stopping)
        }
    }

    
    @Published private(set) var timerText: String = "00:00:00"
    @Published private(set) var activeVideoSessionId: String?
    @Published private(set) var lastError: DashcamError?

    @Published private(set) var stopProgressText: String?
    @Published private(set) var stopProgressValue: Double = 0
    
    @Published private(set) var previewState: DashcamPreviewState = .hidden
    @Published private(set) var actualRecording = false
    @Published private(set) var actualDms = false
    @Published private(set) var pendingVideoResume: DashcamResumeRequest?
    private var resumeTask: Task<Void, Never>?
    private var captureEpoch = UUID()
    private var multitaskingCameraEnabled = false

    private var supportsActiveMultitaskingCamera: Bool {
        if #available(iOS 16.0, *) {
            return multitaskingCameraEnabled && captureSession.isMultitaskingCameraAccessSupported
                && captureSession.isMultitaskingCameraAccessEnabled
        }
        return false
    }

    private var allowsCurrentCapture: Bool {
        UIApplication.shared.applicationState == .active ||
            (supportsActiveMultitaskingCamera && !sessionInterrupted)
    }

    private func reportCameraCapability(stage: String) {
        if #available(iOS 16.0, *) {
            Self.__dbg("[CAMERA_CAPABILITY] stage=\(stage) multitaskingSupported=\(captureSession.isMultitaskingCameraAccessSupported) enabled=\(captureSession.isMultitaskingCameraAccessEnabled) pipSupported=\(AVPictureInPictureController.isPictureInPictureSupported())")
        }
    }

    private func endDms() {
        actualDms = false
        driverMonitoring.endMonitoring()
    }

    private func rememberVideoResume() {
        guard pendingVideoResume == nil, sensorManager.isCollectingNow,
              let tripID = tripCoordinator.currentTripSessionId() else { return }
        pendingVideoResume = DashcamResumeRequest(tripSessionID: tripID,
            previewWasVisible: previewState == .visible, ownership: tripCoordinator.currentTripOwnership())
    }

    func cancelPendingVideoResume() {
        pendingVideoResume = nil
        resumeTask?.cancel()
        resumeTask = nil
    }

    private func resumeVideoIfNeeded() {
        guard state == .idle, resumeTask == nil, let request = pendingVideoResume else { return }
        guard request.canResume(activeTripID: sensorManager.isCollectingNow ? tripCoordinator.currentTripSessionId() : nil,
                                isForeground: UIApplication.shared.applicationState == .active) else {
            if !sensorManager.isCollectingNow || tripCoordinator.currentTripSessionId() != request.tripSessionID {
                pendingVideoResume = nil
            }
            return
        }
        pendingVideoResume = nil
        resumeTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.resumeTask = nil }
            guard !Task.isCancelled,
                  request.canResume(activeTripID: self.sensorManager.isCollectingNow ? self.tripCoordinator.currentTripSessionId() : nil,
                                    isForeground: UIApplication.shared.applicationState == .active) else { return }
            do {
                try await self.startVideoMode(trigger: .resumeAfterInterruption, resume: request)
                if request.previewWasVisible { self.showPreview() }
            } catch {
                Self.__dbg("[DASHCAM][RESUME] foreground restart failed")
            }
        }
    }

    // Always enqueue shutdown, even if an interrupted session reports false.
    private func stopCaptureHardware() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            sessionQueue.async {
                self.driverFrameOutput.setSampleBufferDelegate(nil, queue: nil)
                self.captureSession.stopRunning()
                // Drain callbacks from this capture before any new delegate is attached.
                self.driverFrameQueue.sync {}
                continuation.resume()
            }
        }
    }
    @Published private(set) var cameraMode: DashcamCameraMode = .rear
    
    @Published private(set) var driverEyeOpenScore: CGFloat = 0
    @Published private(set) var driverPerclos: Double = 0
    @Published private(set) var driverFatigueScore: Double = 0

    @Published private(set) var driverFatigueState: DriverFatigueState = .normal
    
    var driverFatigueWarningThreshold: Double {
        driverMonitoring.warningPerclosThreshold
    }

    var driverFatigueCriticalThreshold: Double {
        driverMonitoring.criticalPerclosThreshold
    }


    private let sensorManager: SensorManager
    private let networkManager: NetworkManager
    private let archiveStore: VideoArchiveStore
    private let tripCoordinator: DashcamTripCoordinator
    private var crashCoordinator: CrashClipCoordinator!
    private let quotaManager: StorageQuotaManager
    private let capabilityService: CameraCapabilityService
    private let settingsStore: DashcamSettingsStore

    private let captureSession = AVCaptureSession()
    private let movieOutput = AVCaptureMovieFileOutput()
    
    private let driverFrameOutput = AVCaptureVideoDataOutput()
    private let driverFrameQueue = DispatchQueue(label: "dashcam.driver.monitoring.frame.queue")
//    private let previewVideoOutput = AVCaptureVideoDataOutput()
    private let sessionQueue = DispatchQueue(label: "dashcam.capture.session.queue")

    private var timer: Timer?
    private var segmentCheckTimer: Timer?

    private struct SegmentUsageRef {
        let video: String
        let trip: String?
        let camera: String
        let index: Int64
        let consent: UUID
    }
    private var segmentUsageRefs: [URL: SegmentUsageRef] = [:]
    private var analyticsSegmentIndex: Int64 = 0
    private var analyticsStartedVideo: String?
    private var analyticsStartedUptime: TimeInterval?
    private var analyticsStartedConsent: UUID?
    private var previewUsageVideo: String?
    private var currentSegmentId: String?
    private var currentSegmentURL: URL?

    private var currentSegmentStartedAt: Date?
    private var recordingStartedAt: Date?
    private var recordingStartCoordinate: CLLocationCoordinate2D?

    private var pendingStopTrigger: DashcamStopTrigger?
    private var isSegmentFinishing = false

    private var isCrashUploadDrainScheduled = false
    private var pendingRuntimeRecoveryTask: Task<Void, Never>?
    private var lastRuntimeRecoveryAttemptAt: Date?

    // Оставляем только как пассивный snapshot для final camera log / отладки,
    // но без старой crash-оркестрации внутри manager.
    private var crashEventCancellable: AnyCancellable?
    private var lastCrashEvent: CrashEvent?
    private var recentCrashAt: Date?

    private var segmentWatchdogTimer: Timer?
    private var lastSegmentFinishRequestedAt: Date?
    private var captureObserversInstalled = false
    private var sessionInterrupted = false
    private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
    private var backgroundStopStartedAt: Date?
    private var isFinalizingStop = false
    private var shouldStopAfterCurrentSegment = false
    private var lastQuotaCheckUptime: TimeInterval?
    private var periodicMaintenanceRunning = false
    private var quotaStopErrorMessage: String?

    private var stopProgressTimer: Timer?
    private var lastStoppedVideoSessionId: String?
    private var lastStoppedVideoSessionEndedAt: Date?
    private let postStopCrashGraceSec: TimeInterval = 15

    private var shouldResumeAfterInterruption = false
    private var pendingInterruptionResumeTask: Task<Void, Never>?
    private var lastSegmentStartAt: Date?
    private var pendingPreviewRotation = false
    
    private let driverMonitoring = DriverMonitoringService()
    private lazy var driverFrameDelegate = DriverMonitoringFrameDelegate(
        driverMonitoring: driverMonitoring
    )

    private var driverMonitoringCancellables = Set<AnyCancellable>()
    

   
    
    init(
        sensorManager: SensorManager,
        networkManager: NetworkManager,
        archiveStore: VideoArchiveStore,
        tripCoordinator: DashcamTripCoordinator,
        quotaManager: StorageQuotaManager,
        capabilityService: CameraCapabilityService,
        settingsStore: DashcamSettingsStore
    ) {
        self.sensorManager = sensorManager
        self.networkManager = networkManager
        self.archiveStore = archiveStore
        self.tripCoordinator = tripCoordinator
        self.quotaManager = quotaManager
        self.capabilityService = capabilityService
        self.settingsStore = settingsStore
        super.init()

        sensorManager.suppressAutoFinishWhileDashcamActive = false
        registerCaptureObservers()
        bindDriverMonitoring()
        reportCameraCapability(stage: "init")
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        segmentWatchdogTimer?.invalidate()
        pendingRuntimeRecoveryTask?.cancel()
        pendingInterruptionResumeTask?.cancel()
    }
    
    private func bindDriverMonitoring() {
        driverMonitoring.$eyeOpenScore
            .removeDuplicates()
            .throttle(for: .milliseconds(200), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] value in
                self?.driverEyeOpenScore = value
            }
            .store(in: &driverMonitoringCancellables)
        
        

        driverMonitoring.$perclos
            .removeDuplicates()
            .throttle(for: .milliseconds(200), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] value in
                self?.driverPerclos = value
            }
            .store(in: &driverMonitoringCancellables)
        
        driverMonitoring.$fatigueScore
            .removeDuplicates()
            .throttle(for: .milliseconds(200), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] value in
                self?.driverFatigueScore = value
            }
            .store(in: &driverMonitoringCancellables)
        
        driverMonitoring.$driverFatigueState
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] value in
                self?.driverFatigueState = value
            }
            .store(in: &driverMonitoringCancellables)
    }
        

    func crashVideoSessionIdForLateEvents() -> String? {
        if let activeVideoSessionId {
            return activeVideoSessionId
        }

        guard let lastStoppedVideoSessionId,
              let lastStoppedVideoSessionEndedAt else {
            return nil
        }

        if Date().timeIntervalSince(lastStoppedVideoSessionEndedAt) <= postStopCrashGraceSec {
            return lastStoppedVideoSessionId
        }

        return nil
    }

    var isVideoModeActive: Bool {
        state == .recording || state == .preparing || state == .stopping
    }

    var allowsManualTripStartDuringVideo: Bool {
        isVideoModeActive && tripCoordinator.currentTripOwnership() == .videoImplicit
    }

    var shouldBlockTripStopButton: Bool {
        isVideoModeActive && tripCoordinator.currentTripOwnership() == .videoImplicit
    }

    func currentContext() -> DashcamContextSnapshot {
        DashcamContextSnapshot(
            videoSessionId: activeVideoSessionId,
            tripOwnership: tripCoordinator.currentTripOwnership(),
            isRecording: state == .recording,
            previewState: previewState
        )
    }

    func attachCrashCoordinator(_ coordinator: CrashClipCoordinator) {
        self.crashCoordinator = coordinator
        coordinator.attach()
        bindCrashEventsForSnapshotOnly()
    }

    func requestPermissionsIfNeeded() async throws {
        let cameraGranted = await capabilityService.requestCameraAccess()
        UsageAnalytics.shared.observePermission("CAMERA", granted: cameraGranted)
        guard cameraGranted else { throw DashcamError.cameraPermissionDenied }

        if settingsStore.enableMicrophone {
            let micGranted = await capabilityService.requestMicrophoneAccess()
            UsageAnalytics.shared.observePermission("RECORD_AUDIO", granted: micGranted)
            guard micGranted else { throw DashcamError.microphonePermissionDenied }
        }
    }
    
    func requestSegmentFinishForAcceptedCrash(after delay: TimeInterval) {
        sessionQueue.asyncAfter(deadline: .now() + delay) { [weak self] in
            self?.requestSegmentFinishForCrash()
        }
    }

    private func bindCrashEventsForSnapshotOnly() {
        crashEventCancellable = sensorManager.crashEventPublisher
            .sink { [weak self] event in
                guard let self else { return }

                DispatchQueue.main.async {
                    self.lastCrashEvent = event
                    self.recentCrashAt = Date()
                    print("[DASHCAM] crash snapshot received at \(event.at)")
                    Self.__dbg("[DASHCAM] crash snapshot received at \(event.at)")
                }

            }
    }

    private func scheduleCrashUploadDrain(after delay: TimeInterval = 1.5) {
        
        guard !isCrashUploadDrainScheduled else { return }
        isCrashUploadDrainScheduled = true

        Task { @MainActor in
            let ns = UInt64(max(0, delay) * 1_000_000_000)
            if ns > 0 {
                try? await Task.sleep(nanoseconds: ns)
            }

            defer { self.isCrashUploadDrainScheduled = false }

            guard self.state == .idle || self.state == .stopping || self.state == .recording else { return }

            Self.__dbg("[DASHCAM][DRAIN] scheduled crash upload drain state=\(self.state)")
            await self.crashCoordinator.attemptPendingServerVideoSessionStarts()
            await self.crashCoordinator.attemptPendingCrashMetadataUpload()
            await self.crashCoordinator.attemptPendingCrashVideoUploads()
        }
    }

    private func startStopProgressUI() {
        stopStopProgressUI()

        stopProgressText = LocalizationCatalog.text(.videoSavingInProgress)
        stopProgressValue = 0.05

        stopProgressTimer = Timer.scheduledTimer(withTimeInterval: 0.12, repeats: true) { [weak self] _ in
            guard let self else { return }

            if self.stopProgressValue < 0.9 {
                self.stopProgressValue += 0.04
            } else {
                self.stopProgressValue = 0.9
            }
        }
    }

    private func finishStopProgressUI() {
        stopProgressTimer?.invalidate()
        stopProgressTimer = nil
        stopProgressValue = 1.0
    }

    private func stopStopProgressUI() {
        stopProgressTimer?.invalidate()
        stopProgressTimer = nil
        stopProgressText = nil
        stopProgressValue = 0
    }

    private func finalizeStoppedSessionWithFallback(
        trigger: DashcamStopTrigger,
        fallbackMessage: String? = nil
    ) async {
        await finalizeStoppedSession(trigger: trigger)

        if state != .idle && !isFinalizingStop {
            if let fallbackMessage {
                lastError = .unknown(fallbackMessage)
            }
            await forceResetAfterInterruptedStop()
        }
    }

    private func registerCaptureObservers() {
        guard !captureObserversInstalled else { return }
        captureObserversInstalled = true

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleCaptureSessionInterrupted(_:)),
            name: .AVCaptureSessionWasInterrupted,
            object: captureSession
        )

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleCaptureSessionInterruptionEnded(_:)),
            name: .AVCaptureSessionInterruptionEnded,
            object: captureSession
        )

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleCaptureSessionRuntimeError(_:)),
            name: .AVCaptureSessionRuntimeError,
            object: captureSession
        )
    }

    private func beginBackgroundTaskIfNeeded() {
        guard backgroundTaskId == .invalid else { return }

        backgroundTaskId = UIApplication.shared.beginBackgroundTask(withName: "DashcamStop") { [weak self] in
            guard let self else { return }

            Task { @MainActor in
                if self.state == .stopping || self.state == .recording || self.state == .preparing {
                    await self.finalizeStoppedSessionWithFallback(
                        trigger: self.pendingStopTrigger ?? .appBackground,
                        fallbackMessage: LocalizationCatalog.text(.dashcamBackgroundFinishFailed)
                    )
                } else {
                    self.endBackgroundTaskIfNeeded()
                }
            }
        }
    }

    private func endBackgroundTaskIfNeeded() {
        guard backgroundTaskId != .invalid else { return }
        UIApplication.shared.endBackgroundTask(backgroundTaskId)
        backgroundTaskId = .invalid
    }

    private func forceResetAfterInterruptedStop() async {
        guard !isFinalizingStop else { return }
        state = .stopping
        captureEpoch = UUID()
        endDms()
        actualRecording = false
        videoUsage("video_error", kind: "interrupted_reset", result: "error")
        finishVideoUsage(reason: "capture_interrupted")
        stopStopProgressUI()
        timer?.invalidate()
        segmentCheckTimer?.invalidate()
        timer = nil
        segmentCheckTimer = nil
        stopSegmentWatchdog()

        pendingRuntimeRecoveryTask?.cancel()
        pendingRuntimeRecoveryTask = nil
        lastRuntimeRecoveryAttemptAt = nil
        isCrashUploadDrainScheduled = false

        UIApplication.shared.isIdleTimerDisabled = false

        await stopCaptureHardware()

        if let sessionID = activeVideoSessionId {
            let endedAt = Date()
            try? archiveStore.finishVideoSession(id: sessionID, endedAt: endedAt,
                finalLinkedTripSessionId: tripCoordinator.currentTripSessionId(),
                stopReason: .captureInterrupted)
            lastStoppedVideoSessionId = sessionID
            lastStoppedVideoSessionEndedAt = endedAt
        }
        tripCoordinator.detachVideoFromTrip()
        pendingInterruptionResumeTask?.cancel()
        pendingInterruptionResumeTask = nil
        shouldResumeAfterInterruption = false
        sessionInterrupted = false
        activeVideoSessionId = nil
        currentSegmentId = nil
        currentSegmentURL = nil
        currentSegmentStartedAt = nil
        recordingStartedAt = nil
        timerText = "00:00:00"
        pendingStopTrigger = nil
        isSegmentFinishing = false
        lastCrashEvent = nil
        recentCrashAt = nil
        backgroundStopStartedAt = nil
        state = .idle

        shouldStopAfterCurrentSegment = false
        quotaStopErrorMessage = nil

        endBackgroundTaskIfNeeded()
        resumeVideoIfNeeded()
        Self.__dbg("[DASHCAM][STOP] forceResetAfterInterruptedStop complete lastStoppedVideoSessionId=\(lastStoppedVideoSessionId ?? "nil")")
    }
    
    private func attemptResumeAfterInterruption(force: Bool = false) async {
        let appState = UIApplication.shared.applicationState
        guard appState == .active else {
            if force {
                print("[DashcamCapture] forced resume deferred: app in background")
                Self.__dbg("[DashcamCapture] forced resume deferred: app in background")
            }
            return
        }

        guard state == .recording || state == .preparing else {
            print("[DashcamCapture] resume skipped: invalid state \(state)")
            return
        }

        let resumeEpoch = captureEpoch
        guard let resumeSessionID = activeVideoSessionId else {
            print("[DashcamCapture] resume skipped: no activeVideoSessionId")
            return
        }

        if isSegmentFinishing && !force {
            print("[DashcamCapture] resume skipped: segment still finishing")
            return
        }

        if movieOutput.isRecording && !captureSession.isInterrupted {
            print("[DashcamCapture] movieOutput still recording")
            sessionInterrupted = false
            actualRecording = true
            if cameraMode == .front, let video = activeVideoSessionId {
                driverMonitoring.beginMonitoring(video: video, trip: tripCoordinator.currentTripSessionId())
                actualDms = true
            }
            state = .recording
            return
        }

        do {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                sessionQueue.async {
                    if !self.captureSession.isRunning {
                        self.captureSession.startRunning()
                    }
                    continuation.resume()
                }
            }

            guard captureEpoch == resumeEpoch, activeVideoSessionId == resumeSessionID,
                  state == .recording || state == .preparing,
                  UIApplication.shared.applicationState == .active else { return }
            currentSegmentId = nil
            currentSegmentURL = nil
            currentSegmentStartedAt = nil
            isSegmentFinishing = false
            lastSegmentFinishRequestedAt = nil

            guard !captureSession.isInterrupted else { return }
            sessionInterrupted = false
            try startNextSegment()
            state = .recording

            print("[DashcamCapture] recording resumed after interruption")
            Self.__dbg("[DashcamCapture] recording resumed after interruption")
        } catch {
            print("[DashcamCapture] forced resume failed: \(error)")
            Self.__dbg("[DashcamCapture] forced resume failed: \(error)")
            lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamResumeAfterInterruptionFailedFormat), error.localizedDescription))
            await finalizeStoppedSession(trigger: .fatalError)
        }
    }

    @objc private func handleCaptureSessionInterrupted(_ notification: Notification) {
        if !sessionInterrupted && (state == .recording || state == .preparing) {
            videoUsage("video_interrupted", kind: "capture_interruption")
        }
        sessionInterrupted = true
        actualRecording = false
        endDms()

        let reasonValue = notification.userInfo?[AVCaptureSessionInterruptionReasonKey] as? NSNumber
        let reason = reasonValue.flatMap { AVCaptureSession.InterruptionReason(rawValue: $0.intValue) }

        print("[DashcamCapture] interrupted reason=\(String(describing: reason))")
        Self.__dbg("[DashcamCapture] interrupted reason=\(String(describing: reason))")

        if (state == .recording || state == .preparing) &&
            (UIApplication.shared.applicationState == .background || reason == .videoDeviceNotAvailableInBackground) {
            rememberVideoResume()
            Task { @MainActor in
                await self.stopVideoMode(trigger: .appBackground)
            }
            return
        }
        shouldResumeAfterInterruption = (state == .recording || state == .preparing)

        pendingInterruptionResumeTask?.cancel()
        pendingInterruptionResumeTask = Task { [weak self] in
            guard let self else { return }

            try? await Task.sleep(nanoseconds: 4_000_000_000)

            guard !Task.isCancelled else { return }
            guard self.shouldResumeAfterInterruption else { return }
            guard self.state == .recording || self.state == .preparing else { return }
            guard !self.movieOutput.isRecording else { return }

            let appState = UIApplication.shared.applicationState
            guard appState != .background else {
                print("[DashcamCapture] interruption watchdog skipped: app in background")
                return
            }

            print("[DashcamCapture] interruption watchdog fired -> forcing resume, appState=\(appState.rawValue)")
            Self.__dbg("[DashcamCapture] interruption watchdog fired -> forcing resume, appState=\(appState.rawValue)")
            await self.attemptResumeAfterInterruption(force: true)
        }
    }
    
    @objc private func handleCaptureSessionInterruptionEnded(_ notification: Notification) {
        print("[DashcamCapture] interruption ended")
        Self.__dbg("[DashcamCapture] interruption ended")
        sessionInterrupted = false

        guard shouldResumeAfterInterruption else { return }
        shouldResumeAfterInterruption = false

        pendingInterruptionResumeTask?.cancel()
        pendingInterruptionResumeTask = nil

        guard state == .recording || state == .preparing else { return }

        Task { @MainActor in
            await attemptResumeAfterInterruption()
        }
    }

    @objc private func handleCaptureSessionRuntimeError(_ notification: Notification) {
        let nsError = notification.userInfo?[AVCaptureSessionErrorKey] as? NSError
        let text = nsError?.localizedDescription ?? LocalizationCatalog.text(.dashcamUnknownCameraError)

        if state == .recording || state == .preparing {
            videoUsage("video_error", kind: "camera_runtime", result: "error")
        }
        print("[DashcamCapture] runtime error: \(text)")
        Self.__dbg("[DashcamCapture] runtime error: \(text)")

        guard state == .recording || state == .preparing else { return }

        if sessionInterrupted, let nsError, nsError.domain == AVFoundationErrorDomain {
            print("[DashcamCapture] runtime error during interruption ignored: \(nsError.code)")
            return
        }

        let now = Date()
        if let lastAttempt = lastRuntimeRecoveryAttemptAt,
           now.timeIntervalSince(lastAttempt) < 5 {
            print("[DashcamCapture] runtime error repeated too soon, stopping session")
            lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamCameraErrorFormat), text))

            Task { @MainActor in
                let trigger = self.pendingStopTrigger ?? .fatalError
                await self.finalizeStoppedSession(trigger: trigger)
            }
            return
        }

        lastRuntimeRecoveryAttemptAt = now
        pendingRuntimeRecoveryTask?.cancel()

        let recoveryEpoch = captureEpoch
        pendingRuntimeRecoveryTask = Task { @MainActor in
            guard self.captureEpoch == recoveryEpoch,
                  self.state == .recording || self.state == .preparing else { return }

            self.actualRecording = false
            self.endDms()
            print("[DashcamCapture] attempting soft recovery")
            Self.__dbg("[DashcamCapture] attempting soft recovery")

            self.stopSegmentWatchdog()
            self.isSegmentFinishing = false
            self.lastSegmentFinishRequestedAt = nil
            self.currentSegmentURL = nil
            self.currentSegmentStartedAt = nil
            self.currentSegmentId = nil

            do {
                try await withCheckedThrowingContinuation { continuation in
                    self.sessionQueue.async {
                        if self.captureSession.isRunning {
                            self.captureSession.stopRunning()
                        }

                        self.captureSession.startRunning()
                        continuation.resume(returning: ())
                    }
                }

                guard self.captureEpoch == recoveryEpoch,
                      self.state == .recording || self.state == .preparing else { return }
                guard UIApplication.shared.applicationState == .active else {
                    print("[DashcamCapture] app not active, skipping immediate segment restart after recovery")
                    return
                }

                try self.startNextSegment()
                self.state = .recording
                print("[DashcamCapture] soft recovery succeeded")
                Self.__dbg("[DashcamCapture] soft recovery succeeded")
            } catch {
                self.lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamCameraRecoveryFailedFormat), text, error.localizedDescription))
                let trigger = self.pendingStopTrigger ?? .fatalError
                await self.finalizeStoppedSession(trigger: trigger)
            }
        }
    }

    var analyticsCamera: String { cameraMode == .front ? "driver" : "road" }

    private func videoUsage(_ type: String, kind: String? = nil, result: String? = nil,
                            duration: Int64? = nil) {
        UsageAnalytics.shared.record(type, videoSessionID: activeVideoSessionId,
            tripSessionID: sensorManager.isCollectingNow ? sensorManager.currentSessionId : nil,
            camera: analyticsCamera, kind: kind, result: result, durationMS: duration)
    }

    private func emitSegmentUsage(_ type: String, ref: SegmentUsageRef,
                                  result: String? = nil, duration: Int64? = nil, bytes: Int64? = nil) {
        guard ref.consent == UsageAnalytics.shared.consentEpoch else { return }
        UsageAnalytics.shared.record(type, videoSessionID: ref.video, tripSessionID: ref.trip,
            camera: ref.camera, result: result, durationMS: duration, count: ref.index, bytes: bytes)
    }

    private func finishVideoUsage(reason: String) {
        if let started = analyticsStartedUptime, analyticsStartedVideo == activeVideoSessionId {
            let duration = analyticsStartedConsent == UsageAnalytics.shared.consentEpoch
                ? Int64(min(604800, max(0, ProcessInfo.processInfo.systemUptime - started)) * 1000) : nil
            videoUsage("video_stopped", kind: reason, duration: duration)
        }
        analyticsStartedVideo = nil
        analyticsStartedUptime = nil
        analyticsStartedConsent = nil
        endDms()
        actualRecording = false
        previewSurfaceChanged(visible: false, videoID: previewUsageVideo)
    }

    func previewSurfaceChanged(visible: Bool, videoID: String?) {
        guard let videoID else { return }
        if visible {
            guard videoID == activeVideoSessionId, state == .recording, previewUsageVideo != videoID else { return }
            previewUsageVideo = videoID
            videoUsage("video_preview_opened")
        } else if previewUsageVideo == videoID {
            previewUsageVideo = nil
            UsageAnalytics.shared.record("video_preview_closed", videoSessionID: videoID,
                tripSessionID: sensorManager.isCollectingNow ? sensorManager.currentSessionId : nil,
                camera: analyticsCamera)
        }
    }

    func startVideoMode(trigger: DashcamStartTrigger, resume: DashcamResumeRequest? = nil) async throws {
        guard state == .idle, UIApplication.shared.applicationState == .active else { return }
        if trigger == .userButton { cancelPendingVideoResume() }
        captureEpoch = UUID()
        let startEpoch = captureEpoch
        sessionInterrupted = false
        shouldResumeAfterInterruption = false
        actualRecording = false
        actualDms = false
        analyticsSegmentIndex = 0
        analyticsStartedVideo = nil
        analyticsStartedUptime = nil
        analyticsStartedConsent = nil
        videoUsage("video_start_requested", kind: trigger == .userButton ? "user_button" : "resume_after_interruption")

        print("[DASHCAM][START] startVideoMode begin trigger=\(trigger.rawValue)")
        Self.__dbg("[DASHCAM][START] startVideoMode begin trigger=\(trigger.rawValue)")
        state = .preparing
        lastStoppedVideoSessionId = nil
        lastStoppedVideoSessionEndedAt = nil
        sensorManager.suppressAutoFinishWhileDashcamActive = true
        lastError = nil
        pendingStopTrigger = nil
        lastCrashEvent = nil
        recentCrashAt = nil
        
        driverMonitoring.reset()

        do {
            print("[DASHCAM][START] ensure quota")
            Self.__dbg("[DASHCAM][START] ensure quota")
            guard try quotaManager.ensureCanStartRecording() else {
                throw DashcamError.insufficientSpaceForNextSegment
            }
            lastQuotaCheckUptime = ProcessInfo.processInfo.systemUptime
            guard captureEpoch == startEpoch, state == .preparing,
                  UIApplication.shared.applicationState == .active else { throw DashcamError.interrupted }

            print("[DASHCAM][START] validate camera mode=\(cameraMode.rawValue)")
            Self.__dbg("[DASHCAM][START] validate camera mode=\(cameraMode.rawValue)")
            try capabilityService.validateCameraAvailable(position: cameraMode.avPosition)

            print("[DASHCAM][START] ensure trip for video start")
            Self.__dbg("[DASHCAM][START] ensure trip for video start")
            if let resume {
                guard !Task.isCancelled,
                      resume.canResume(activeTripID: sensorManager.isCollectingNow ? tripCoordinator.currentTripSessionId() : nil,
                                       isForeground: UIApplication.shared.applicationState == .active) else {
                    throw DashcamError.interrupted
                }
            }
            var ownership = try await tripCoordinator.ensureTripForVideoStart()
            guard captureEpoch == startEpoch, state == .preparing,
                  UIApplication.shared.applicationState == .active else { throw DashcamError.interrupted }
            if let resume {
                guard resume.canResume(activeTripID: tripCoordinator.currentTripSessionId(), isForeground: true) else {
                    throw DashcamError.interrupted
                }
                tripCoordinator.restoreResumeOwnership(resume)
                ownership = tripCoordinator.currentTripOwnership()
            }

            print("[DASHCAM][START] configure capture session")
            Self.__dbg("[DASHCAM][START] configure capture session")
            try configureSessionIfNeeded()

            let linkedTrip = tripCoordinator.currentTripSessionId()
            print("[DASHCAM][START] create archive video session linkedTrip=\(linkedTrip ?? "nil")")
            Self.__dbg("[DASHCAM][START] create archive video session linkedTrip=\(linkedTrip ?? "nil")")
            let sessionId = try archiveStore.createVideoSession(
                startedAt: Date(),
                linkedTripSessionId: linkedTrip
            )

            activeVideoSessionId = sessionId
            recordingStartedAt = Date()
            recordingStartCoordinate = sensorManager.latestKnownLocationCoordinate()

            UIApplication.shared.isIdleTimerDisabled = true

            print("[DASHCAM][START] start captureSession running")
            Self.__dbg("[DASHCAM][START] start captureSession running")
            try await startCaptureSessionWithTimeout()
            guard captureEpoch == startEpoch, state == .preparing,
                  UIApplication.shared.applicationState == .active else { throw DashcamError.interrupted }

            print("[DASHCAM][START] configure audio session after capture start")
            Self.__dbg("[DASHCAM][START] configure audio session after capture start")
            try configureAudioSessionIfNeeded()

            print("[DASHCAM][START] start first segment")
            Self.__dbg("[DASHCAM][START] start first segment")
            try startNextSegment()

            state = .recording
            startTimers()
            print("[DASHCAM][START] recording started sessionId=\(sessionId)")
            Self.__dbg("[DASHCAM][START] recording started sessionId=\(sessionId)")

            Task {
                print("[DASHCAM][START] post /video/session/start")
                Self.__dbg("[DASHCAM][START] post /video/session/start")

                crashCoordinator.markServerVideoSessionPending(
                    localVideoSessionId: sessionId,
                    tripSessionId: linkedTrip,
                    startedAt: Date(),
                    deviceId: sensorManager.deviceIdForDisplay,
                    driverId: sensorManager.driverId,
                    tripSourceRaw: (ownership == .videoImplicit ? "video_implicit" : "manual"),
                    cameraMode: cameraMode.backendValue,
                    audioEnabled: settingsStore.enableMicrophone,
                    appVersion: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String,
                    iosVersion: UIDevice.current.systemVersion,
                    deviceModel: UIDevice.current.model
                )

                do {
                    try await networkManager.startVideoSession(
                        VideoSessionStartRequest(
                                        video_session_id: sessionId,
                                        device_id: sensorManager.deviceIdForDisplay,
                                        driver_id: sensorManager.driverId,
                                        started_at: ISO8601DateFormatter().string(from: Date()),
                                        linked_trip_session_id: linkedTrip,
                                        trip_source: (ownership == .videoImplicit ? .videoImplicit : .manual),
                                        camera_mode: cameraMode.backendValue,
                                        audio_enabled: settingsStore.enableMicrophone,
                                        app_version: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String,
                                        ios_version: UIDevice.current.systemVersion,
                                        device_model: UIDevice.current.model
                                    )
                                )
                    crashCoordinator.markServerVideoSessionConfirmed(localVideoSessionId: sessionId)
                    Self.__dbg("[DASHCAM][START] /video/session/start SUCCESS sessionId=\(sessionId)")
                } catch {
                    print("[DASHCAM][START] /video/session/start deferred, error=\(error)")
                    Self.__dbg("[DASHCAM][START] /video/session/start deferred, error=\(error)")
                    Task {
                        await crashCoordinator.attemptPendingServerVideoSessionStarts()
                    }
                }
                        }
        } catch {
            guard captureEpoch == startEpoch, state == .preparing || state == .recording else { throw error }
            videoUsage("video_start_failed", kind: "startup", result: "error")
            captureEpoch = UUID()
            endDms()
            actualRecording = false
            state = .stopping
            await stopCaptureHardware()
            tripCoordinator.detachVideoFromTrip()
            if let sessionID = activeVideoSessionId {
                try? archiveStore.finishVideoSession(id: sessionID, endedAt: Date(),
                    finalLinkedTripSessionId: tripCoordinator.currentTripSessionId(), stopReason: .fatalError)
            }
            activeVideoSessionId = nil
            currentSegmentURL = nil
            currentSegmentId = nil
            currentSegmentStartedAt = nil
            print("[DASHCAM][START] FAILED error=\(error)")
            Self.__dbg("[DASHCAM][START] FAILED error=\(error)")
            lastError = (error as? DashcamError) ?? .unknown(String(format: LocalizationCatalog.text(.dashcamBeginRecordingFailedFormat), error.localizedDescription))
            sensorManager.suppressAutoFinishWhileDashcamActive = false
            UIApplication.shared.isIdleTimerDisabled = false
            state = .idle
            throw error
        }
    }
    
    private func startCaptureSessionWithTimeout() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let lock = NSLock()
            var resumed = false

            func finish(_ result: Result<Void, Error>) {
                lock.lock()
                defer { lock.unlock() }
                guard !resumed else { return }
                resumed = true
                continuation.resume(with: result)
            }

            let timeoutWorkItem = DispatchWorkItem {
                finish(.failure(DashcamError.unknown("captureSession.startRunning timeout")))
            }

            DispatchQueue.global().asyncAfter(deadline: .now() + 5, execute: timeoutWorkItem)

            sessionQueue.async {
                print("[DASHCAM][START] captureSession.startRunning() begin")
                Self.__dbg("[DASHCAM][START] captureSession.startRunning() begin")

                if self.captureSession.isRunning {
                    print("[DASHCAM][START] captureSession already running")
                    Self.__dbg("[DASHCAM][START] captureSession already running")
                    timeoutWorkItem.cancel()
                    finish(.success(()))
                    return
                }

                self.captureSession.startRunning()

                print("[DASHCAM][START] captureSession.startRunning() end isRunning=\(self.captureSession.isRunning)")
                Self.__dbg("[DASHCAM][START] captureSession.startRunning() end isRunning=\(self.captureSession.isRunning)")

                timeoutWorkItem.cancel()

                if self.captureSession.isRunning {
                    finish(.success(()))
                } else {
                    finish(.failure(DashcamError.unknown("captureSession did not start running")))
                }
            }
        }

        guard captureSession.isRunning else {
            throw DashcamError.unknown("captureSession did not start running")
        }
    }
    
    private func evaluateQuotaForNextSegment(force: Bool = false) {
        guard state == .recording, !shouldStopAfterCurrentSegment else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if !force, let last = lastQuotaCheckUptime, now - last < 5 { return }
        lastQuotaCheckUptime = now
        do {
            if try !quotaManager.canContinueRecordingAfterSegmentCommit() {
                shouldStopAfterCurrentSegment = true
                quotaStopErrorMessage = DashcamError.insufficientSpaceForNextSegment.errorDescription
            }
        } catch {
            shouldStopAfterCurrentSegment = true
            quotaStopErrorMessage = error.localizedDescription
        }
    }

    func stopVideoMode(trigger: DashcamStopTrigger) async {
        if trigger == .userButton { cancelPendingVideoResume() }
        guard state == .recording || state == .preparing else { return }
        captureEpoch = UUID()
        endDms()
        actualRecording = false
        if trigger == .userButton {
            videoUsage("video_stop_requested", kind: trigger.rawValue)
        }

        Self.__dbg("[DASHCAM][STOP] stopVideoMode begin trigger=\(trigger.rawValue) state=\(state)")
        state = .stopping
        pendingStopTrigger = trigger
        startStopProgressUI()

        timer?.invalidate()
        segmentCheckTimer?.invalidate()
        timer = nil
        segmentCheckTimer = nil

        if movieOutput.isRecording {
            requestSegmentFinish()
            startSegmentWatchdog()
            return
        }

        await finalizeStoppedSession(trigger: trigger)
    }

    func prepareManualTripStartDuringVideo() async {
        let ownership = tripCoordinator.currentTripOwnership()

        if ownership == .videoImplicit {
            await tripCoordinator.beginManualTripDuringVideo()
            return
        }

        tripCoordinator.handleManualTripStartedOutsideVideo()
    }

    func restoreImplicitTripAfterManualTripStopIfNeeded() async {
        await tripCoordinator.restoreImplicitTripAfterManualTripStopIfNeeded(videoStillActive: isVideoModeActive)
    }

    func manualTripStartedOutsideVideo() {
        tripCoordinator.handleManualTripStartedOutsideVideo()
    }

    func applicationWillResignActive() {
        guard state == .recording || state == .preparing else { return }
        if state == .recording, actualRecording, supportsActiveMultitaskingCamera,
           !sessionInterrupted, movieOutput.isRecording {
            Self.__dbg("[CAMERA_CAPABILITY] continuing authorized multitasking capture")
            return
        }
        rememberVideoResume()
        hidePreview()
        beginBackgroundTaskIfNeeded()
        backgroundStopStartedAt = Date()
        Task { @MainActor in
            await self.stopVideoMode(trigger: .appBackground)
        }
    }

    func applicationDidBecomeActive() {
        Self.__dbg("[DASHCAM][APP] applicationDidBecomeActive state=\(state) movieOutput.isRecording=\(movieOutput.isRecording)")
        backgroundStopStartedAt = nil
        if state == .idle {
            resumeVideoIfNeeded()
            return
        }
        if state == .stopping { return }
        if state == .recording && !movieOutput.isRecording && !isSegmentFinishing {
            rememberVideoResume()
            lastError = .unknown(LocalizationCatalog.text(.dashcamRecordingStoppedInBackground))
            Task { @MainActor in
                await self.stopVideoMode(trigger: .captureInterrupted)
            }
            return
        }
        if state == .recording && movieOutput.isRecording && !captureSession.isInterrupted {
            sessionInterrupted = false
            actualRecording = true
            if cameraMode == .front, let video = activeVideoSessionId {
                driverMonitoring.beginMonitoring(video: video, trip: tripCoordinator.currentTripSessionId())
                actualDms = true
            }
        }
    }

    private func configureAudioSessionIfNeeded() throws {
        guard settingsStore.enableMicrophone else {
            print("[DASHCAM][AUDIO] microphone disabled -> skip audio session config")
            Self.__dbg("[DASHCAM][AUDIO] microphone disabled -> skip audio session config")
            return
        }

        print("[DASHCAM][AUDIO] configure begin")
        Self.__dbg("[DASHCAM][AUDIO] configure begin")
        let audioSession = AVAudioSession.sharedInstance()
        try audioSession.setCategory(
            .playAndRecord,
            mode: .videoRecording,
            options: [
                .mixWithOthers,
                .defaultToSpeaker,
                .allowBluetoothA2DP
            ]
        )
        print("[DASHCAM][AUDIO] configure success")
        Self.__dbg("[DASHCAM][AUDIO] configure success")
    }


    private func configureSessionIfNeeded() throws {
        captureSession.beginConfiguration()

        for input in captureSession.inputs {
            captureSession.removeInput(input)
        }

        for output in captureSession.outputs {
            captureSession.removeOutput(output)
        }

        captureSession.sessionPreset = capabilityService.recommendedPreset()

        guard let camera = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: cameraMode.avPosition) else {
            captureSession.commitConfiguration()
            throw DashcamError.cameraUnavailable
        }

        let videoInput = try AVCaptureDeviceInput(device: camera)
        guard captureSession.canAddInput(videoInput) else {
            captureSession.commitConfiguration()
            throw DashcamError.cannotCreateOutput
        }
        captureSession.addInput(videoInput)

        if settingsStore.enableMicrophone, let mic = AVCaptureDevice.default(for: .audio) {
            let audioInput = try AVCaptureDeviceInput(device: mic)
            if captureSession.canAddInput(audioInput) {
                captureSession.addInput(audioInput)
            }
        }

        guard captureSession.canAddOutput(movieOutput) else {
            captureSession.commitConfiguration()
            throw DashcamError.cannotCreateOutput
        }
//        if captureSession.canAddOutput(previewVideoOutput) {
//            previewVideoOutput.alwaysDiscardsLateVideoFrames = true
//            captureSession.addOutput(previewVideoOutput)
//            print("[PREVIEW] previewVideoOutput added")
//        } else {
//            print("[PREVIEW] cannot add previewVideoOutput")
//        }

        captureSession.addOutput(movieOutput)

        if cameraMode == .front {
            driverFrameOutput.alwaysDiscardsLateVideoFrames = true
            if captureSession.canAddOutput(driverFrameOutput) {
                captureSession.addOutput(driverFrameOutput)
                let supported = driverFrameOutput.availableVideoPixelFormatTypes
                let preferred = [kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                 kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                 kCVPixelFormatType_32BGRA]
                if let format = preferred.first(where: { supported.contains($0) }) {
                    driverFrameOutput.videoSettings = [
                        kCVPixelBufferPixelFormatTypeKey as String: format
                    ]
                }
                driverFrameOutput.setSampleBufferDelegate(
                    driverFrameDelegate,
                    queue: driverFrameQueue
                )
                print("[DRIVER_MONITORING] frame output added")
            } else {
                print("[DRIVER_MONITORING] cannot add frame output")
            }
        } else {
            driverFrameOutput.setSampleBufferDelegate(nil, queue: nil)
        }

        captureSession.commitConfiguration()
        multitaskingCameraEnabled = false
        if #available(iOS 16.0, *), captureSession.isMultitaskingCameraAccessSupported {
            captureSession.isMultitaskingCameraAccessEnabled = true
            multitaskingCameraEnabled = captureSession.isMultitaskingCameraAccessEnabled
        }
        reportCameraCapability(stage: "configured")
    }

        

    private func startNextSegment() throws {
        guard allowsCurrentCapture, !sessionInterrupted else { throw DashcamError.interrupted }
        if movieOutput.isRecording {
            print("[DASHCAM][SEGMENT] skip startNextSegment: already recording")
            Self.__dbg("[DASHCAM][SEGMENT] skip startNextSegment: already recording")
            return
        }

        if isSegmentFinishing {
            print("[DASHCAM][SEGMENT] skip startNextSegment: segment finishing in progress")
            Self.__dbg("[DASHCAM][SEGMENT] skip startNextSegment: segment finishing in progress")
            return
        }

        guard let activeVideoSessionId else { throw DashcamError.cannotStartRecording }

        print("[DASHCAM][SEGMENT] startNextSegment begin sessionId=\(activeVideoSessionId)")
        Self.__dbg("[DASHCAM][SEGMENT] startNextSegment begin sessionId=\(activeVideoSessionId)")

        if !captureSession.isRunning {
            print("[DASHCAM][SEGMENT] captureSession not running -> startRunning again")
            Self.__dbg("[DASHCAM][SEGMENT] captureSession not running -> startRunning again")
            let semaphore = DispatchSemaphore(value: 0)
            sessionQueue.async {
                self.captureSession.startRunning()
                semaphore.signal()
            }
            _ = semaphore.wait(timeout: .now() + 3)
        }

        guard captureSession.isRunning else {
            print("[DASHCAM][SEGMENT] captureSession is still not running")
            Self.__dbg("[DASHCAM][SEGMENT] captureSession is still not running")
            throw DashcamError.cannotStartRecording
        }

        let now = Date()
        if let last = lastSegmentStartAt, now.timeIntervalSince(last) < 1.0 {
            print("[DASHCAM][SEGMENT] skip startNextSegment: too soon after previous start")
            Self.__dbg("[DASHCAM][SEGMENT] skip startNextSegment: too soon after previous start")
            return
        }
        lastSegmentStartAt = now

        let dir = try archiveStore.urlForSession(sessionId: activeVideoSessionId)
        let url = dir.appendingPathComponent("segment_\(UUID().uuidString).mov")

        if FileManager.default.fileExists(atPath: url.path) {
            try? FileManager.default.removeItem(at: url)
        }

        print("[DASHCAM][SEGMENT] outputURL=\(url.path)")
        Self.__dbg("[DASHCAM][SEGMENT] outputURL=\(url.path)")

        currentSegmentId = UUID().uuidString
        currentSegmentURL = url
        currentSegmentStartedAt = now
        isSegmentFinishing = false
        lastSegmentFinishRequestedAt = nil

        print("[SEG_ROTATE] startNextSegment begin at=\(Date()) state=\(state) currentSegmentId=\(currentSegmentId ?? "nil") currentVideoSessionId=\(activeVideoSessionId ?? "nil")")
        Self.__dbg("[SEG_ROTATE] startNextSegment begin at=\(Date()) state=\(state) currentSegmentId=\(currentSegmentId ?? "nil") currentVideoSessionId=\(activeVideoSessionId ?? "nil")")
        print("[SEG_ROTATE] startNextSegment outputURL=\(url.path)")
        Self.__dbg("[SEG_ROTATE] startNextSegment outputURL=\(url.path)")
        print("[SEG_ROTATE] segment assigned at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil") currentSegmentStartedAt=\(currentSegmentStartedAt?.formatted(.iso8601) ?? "nil")")
        Self.__dbg("[SEG_ROTATE] segment assigned at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil") currentSegmentStartedAt=\(currentSegmentStartedAt?.formatted(.iso8601) ?? "nil")")

        analyticsSegmentIndex += 1
        segmentUsageRefs[url] = SegmentUsageRef(video: activeVideoSessionId,
            trip: sensorManager.isCollectingNow ? sensorManager.currentSessionId : nil,
            camera: analyticsCamera, index: analyticsSegmentIndex,
            consent: UsageAnalytics.shared.consentEpoch)
        movieOutput.startRecording(to: url, recordingDelegate: self)
        print("[DASHCAM][SEGMENT] movieOutput.startRecording CALLED url=\(url.path)")
        Self.__dbg("[DASHCAM][SEGMENT] movieOutput.startRecording CALLED url=\(url.path)")

        startSegmentWatchdog()
    }
    
    private func startSegmentWatchdog() {
        stopSegmentWatchdog()

        segmentWatchdogTimer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in
            guard let self else { return }
            self.checkSegmentWatchdog()
        }
    }

    private func stopSegmentWatchdog() {
        segmentWatchdogTimer?.invalidate()
        segmentWatchdogTimer = nil
    }

    private func checkSegmentWatchdog() {
        guard state == .recording || state == .stopping else { return }

        let now = Date()

        if let startedAt = currentSegmentStartedAt, !isSegmentFinishing {
            let hardLimit = TimeInterval(max(20, min(45, settingsStore.maxSegmentDurationSeconds + 10)))
            if now.timeIntervalSince(startedAt) > hardLimit {
                print("[DashcamWatchdog] segment exceeded hard limit, forcing finish")
                requestSegmentFinish()
                return
            }
        }

        if isSegmentFinishing, let finishRequestedAt = lastSegmentFinishRequestedAt {
            if now.timeIntervalSince(finishRequestedAt) > 10 {
                print("[DashcamWatchdog] segment finish stalled, stopping video with fatal error")
                lastError = .unknown(LocalizationCatalog.text(.dashcamSegmentTimeout))
                Task { @MainActor in
                    if state == .stopping {
                        await finalizeStoppedSession(trigger: pendingStopTrigger ?? .fatalError)
                    } else {
                        await stopVideoMode(trigger: .fatalError)
                    }
                }
            }
        }
    }

    private func startTimers() {
        stopTimers()

        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            guard let self else { return }
            guard let started = self.recordingStartedAt else { return }

            let total = max(0, Int(Date().timeIntervalSince(started)))
            self.timerText = String(format: "%02d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
            self.driverMonitoring.usage.updateTrip(self.sensorManager.isCollectingNow ? self.sensorManager.currentSessionId : nil)
            self.driverMonitoring.usage.flushIfDue()
            self.driverMonitoring.silenceIfFramesMissing()
        }

        segmentCheckTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            guard let self else { return }

            self.checkSegmentRotationIfNeeded()

            guard !self.periodicMaintenanceRunning,
                  self.crashCoordinator.hasReadyMaintenanceWork() else { return }
            self.periodicMaintenanceRunning = true
            Task { @MainActor in
                defer { self.periodicMaintenanceRunning = false }
                await self.crashCoordinator.processTimerReadyCrashClips()
                await self.crashCoordinator.attemptPendingServerVideoSessionStarts()
                await self.crashCoordinator.attemptPendingCrashMetadataUpload()
                await self.crashCoordinator.attemptPendingCrashVideoUploads()
            }
        }
    }

    private func stopTimers() {
        timer?.invalidate()
        segmentCheckTimer?.invalidate()
        timer = nil
        segmentCheckTimer = nil
        stopSegmentWatchdog()
    }

    private func checkSegmentRotationIfNeeded() {
        guard state == .recording else { return }
        guard movieOutput.isRecording else { return }
        guard !isSegmentFinishing else { return }
        guard let segmentStarted = currentSegmentStartedAt else { return }

        evaluateQuotaForNextSegment()
        if shouldStopAfterCurrentSegment {
            requestSegmentFinish()
            return
        }

        let maxDuration = max(10, min(120, settingsStore.maxSegmentDurationSeconds))
        let elapsed = Date().timeIntervalSince(segmentStarted)
        if elapsed >= TimeInterval(maxDuration) {
            print("[SEG_ROTATE] regular rotation after \(elapsed)s maxDuration=\(maxDuration)")
            Self.__dbg("[SEG_ROTATE] regular rotation after \(elapsed)s maxDuration=\(maxDuration)")
            requestSegmentFinish()
        }
    }

    private func requestSegmentFinish() {
        guard movieOutput.isRecording else {
            print("[SEG_ROTATE] requestSegmentFinish skipped: movieOutput.isRecording == false")
            Self.__dbg("[SEG_ROTATE] requestSegmentFinish skipped: movieOutput.isRecording == false")
            return
        }
        guard !isSegmentFinishing else {
            print("[SEG_ROTATE] requestSegmentFinish skipped: already finishing")
            Self.__dbg("[SEG_ROTATE] requestSegmentFinish skipped: already finishing")
            return
        }

        isSegmentFinishing = true
        lastSegmentFinishRequestedAt = Date()
        print("[SEG_ROTATE] movieOutput.stopRecording CALLED at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil")")
        Self.__dbg("[SEG_ROTATE] movieOutput.stopRecording CALLED at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil")")
        movieOutput.stopRecording()
    }
    
    func requestSegmentFinishForCrash() {
        if state == .idle {
            print("[SEG_ROTATE] requestSegmentFinishForCrash skipped: state=idle")
            Self.__dbg("[SEG_ROTATE] requestSegmentFinishForCrash skipped: state=idle")
            return
        }

        if isSegmentFinishing {
            print("[SEG_ROTATE] requestSegmentFinishForCrash: already finishing, keep waiting for didFinishRecording")
            Self.__dbg("[SEG_ROTATE] requestSegmentFinishForCrash: already finishing, keep waiting for didFinishRecording")
            return
        }

        guard movieOutput.isRecording else {
            print("[SEG_ROTATE] requestSegmentFinishForCrash skipped: movieOutput.isRecording == false")
            Self.__dbg("[SEG_ROTATE] requestSegmentFinishForCrash skipped: movieOutput.isRecording == false")
            return
        }

        isSegmentFinishing = true
        lastSegmentFinishRequestedAt = Date()
        print("[SEG_ROTATE] requestSegmentFinishForCrash stopRecording at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil")")
        Self.__dbg("[SEG_ROTATE] requestSegmentFinishForCrash stopRecording at=\(Date()) currentSegmentURL=\(currentSegmentURL?.path ?? "nil")")
        movieOutput.stopRecording()
    }

    private func fileSize(_ url: URL?) -> Int64 {
        guard
            let url,
            let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
            let n = attrs[.size] as? NSNumber
        else {
            return 0
        }

        return n.int64Value
    }

    private func finalizeStoppedSession(trigger: DashcamStopTrigger) async {
        guard state != .idle, !isFinalizingStop else { return }
        isFinalizingStop = true
        defer { isFinalizingStop = false }
        state = .stopping
        captureEpoch = UUID()
        pendingStopTrigger = trigger
        endDms()
        actualRecording = false
        hidePreview()
        stopTimers()
        // The recovery task may itself have initiated this finalization.
        // State .stopping prevents further recovery; cancel only after I/O.
        shouldResumeAfterInterruption = false

        let stopDate = Date()
        finishVideoUsage(reason: trigger == .userButton ? "user_stop" : trigger.rawValue)
        Self.__dbg("[DASHCAM][STOP] finalizeStoppedSession begin trigger=\(trigger.rawValue) activeVideoSessionId=\(activeVideoSessionId ?? "nil")")

        finishStopProgressUI()
        UIApplication.shared.isIdleTimerDisabled = false
        stopSegmentWatchdog()

        await stopCaptureHardware()

        await crashCoordinator.processCrashClipsForStop(stopDate: stopDate)
        scheduleCrashUploadDrain(after: 0.5)

        if let sessionId = activeVideoSessionId {
            let segmentsCount = try? archiveStore.segmentsCount(for: sessionId)
            let totalSize = try? archiveStore.totalUsageBytes()

            
            if crashCoordinator.isServerVideoSessionConfirmed(sessionId) {
                Self.__dbg("[DASHCAM][STOP] Posting server stop + camera-log sessionId=\(sessionId)")
                try? await networkManager.stopVideoSession(
                    VideoSessionStopRequest(
                        video_session_id: sessionId,
                        ended_at: ISO8601DateFormatter().string(from: stopDate),
                        stop_reason: trigger.rawValue,
                        final_linked_trip_session_id: tripCoordinator.currentTripSessionId(),
                        segments_count: segmentsCount,
                        total_size_bytes: totalSize
                    )
                )

                await postFinalCameraLog(trigger: trigger)
            } else {
                print("[DASHCAM] Skipping server stop/camera-log until video session is confirmed")
                Self.__dbg("[DASHCAM][STOP] Skipping server stop/camera-log until video session is confirmed sessionId=\(sessionId)")
            }

            try? archiveStore.finishVideoSession(
                id: sessionId,
                endedAt: stopDate,
                finalLinkedTripSessionId: tripCoordinator.currentTripSessionId(),
                stopReason: trigger
            )
        }

        await tripCoordinator.handleVideoStop(trigger: trigger)

        if let sessionId = activeVideoSessionId {
            lastStoppedVideoSessionId = sessionId
            lastStoppedVideoSessionEndedAt = stopDate
        }

        activeVideoSessionId = nil
        currentSegmentId = nil
        currentSegmentURL = nil
        currentSegmentStartedAt = nil
        recordingStartedAt = nil
        recordingStartCoordinate = nil
        timerText = "00:00:00"
        pendingStopTrigger = nil
        isSegmentFinishing = false
        lastCrashEvent = nil
        recentCrashAt = nil
        backgroundStopStartedAt = nil
        sessionInterrupted = false
        shouldStopAfterCurrentSegment = false
        quotaStopErrorMessage = nil
        pendingInterruptionResumeTask?.cancel()
        pendingInterruptionResumeTask = nil
        pendingRuntimeRecoveryTask?.cancel()
        pendingRuntimeRecoveryTask = nil
        lastRuntimeRecoveryAttemptAt = nil
        isCrashUploadDrainScheduled = false
        sensorManager.suppressAutoFinishWhileDashcamActive = false
        state = .idle

        Self.__dbg("[DASHCAM][STOP] finalizeStoppedSession complete trigger=\(trigger.rawValue) lastStoppedVideoSessionId=\(lastStoppedVideoSessionId ?? "nil")")
        endBackgroundTaskIfNeeded()
        resumeVideoIfNeeded()
    }

    private func postFinalCameraLog(trigger: DashcamStopTrigger) async {
        guard let sessionId = activeVideoSessionId, let started = recordingStartedAt else { return }

        let stats = (try? archiveStore.archiveStats()) ?? (0, 0, 0, 0)
        let totalSize = try? archiveStore.totalUsageBytes()
        let segmentsCount = try? archiveStore.segmentsCount(for: sessionId)
        let endCoordinate = sensorManager.latestKnownLocationCoordinate()

        let endedAt = Date()
        let sessionRange = started...endedAt

        let sessionSamples = sensorManager.samples(in: sessionRange)
        let sessionEvents = sensorManager.events(in: sessionRange)

        let sessionStartSample = sensorManager.nearestSample(to: started)
        let sessionEndSample = sensorManager.nearestSample(to: endedAt)
        let sessionStartSpeedKmh = sessionStartSample?.speed_m_s.flatMap { speed in
            speed >= 0 ? speed * 3.6 : nil
        }

        let sessionEndSpeedKmh = sessionEndSample?.speed_m_s.flatMap { speed in
            speed >= 0 ? speed * 3.6 : nil
        }

        let sessionEventTypes = Array(Set(sessionEvents.map { $0.type.rawValue })).sorted()

        let payload = DashcamCameraLogRequest(
            video_session_id: sessionId,
            linked_trip_session_id: tripCoordinator.currentTripSessionId(),
            driver_id: sensorManager.driverId,
            device_id: sensorManager.deviceIdForDisplay,
            started_at: ISO8601DateFormatter().string(from: started),
            ended_at: ISO8601DateFormatter().string(from: endedAt),
            recording_start_lat: recordingStartCoordinate?.latitude,
            recording_start_lon: recordingStartCoordinate?.longitude,
            recording_end_lat: endCoordinate?.latitude,
            recording_end_lon: endCoordinate?.longitude,
            session_start_sample_t: sessionStartSample?.t,
            session_end_sample_t: sessionEndSample?.t,
            total_samples: sessionSamples.count,
            total_events: sessionEvents.count,
            session_start_speed_kmh: sessionStartSpeedKmh,
            session_end_speed_kmh: sessionEndSpeedKmh,
            session_event_types: sessionEventTypes,
            stop_reason: trigger.rawValue,
            camera_mode: cameraMode.backendValue,
            audio_enabled: settingsStore.enableMicrophone,
            is_crash_log: false,
            crash_detected_at: lastCrashEvent.map { ISO8601DateFormatter().string(from: $0.at) },
            crash_lat: lastCrashEvent?.latitude,
            crash_lon: lastCrashEvent?.longitude,
            crash_max_g: lastCrashEvent?.gForce,
            total_size_bytes: totalSize,
            total_segments_count: segmentsCount,
            archive_normal_count: stats.0,
            archive_crash_count: stats.1,
            archive_normal_size_bytes: stats.2,
            archive_crash_size_bytes: stats.3
        )

        Self.__dbg("[DASHCAM][STOP] postFinalCameraLog sessionId=\(sessionId) trigger=\(trigger.rawValue)")
        try? await networkManager.postDashcamCameraLog(payload)
    }
    
    
    
    func showPreview() {
        videoUsage("video_preview_requested", result: "open")
        guard state == .recording else { return }
        guard previewState != .visible else { return }

        pendingPreviewRotation = false
        previewState = .visible
    }

    func hidePreview() {
        pendingPreviewRotation = false
        previewState = .hidden
    }

    func updatePreviewLayout() {
        // layout теперь обслуживает CameraPreviewHostView
    }
    
    func setCameraMode(_ mode: DashcamCameraMode) {
        guard state == .idle else { return }
        cancelPendingVideoResume()
        let changed = cameraMode != mode
        cameraMode = mode
        videoUsage("camera_selected")
        if changed { videoUsage("camera_switched") }
    }
    
    
}
extension DashcamManager: DashcamPreviewSessionProvider {
    var previewSession: AVCaptureSession? {
        return captureSession
    }
}

private extension DashcamStopTrigger {
    var tripFinishReason: TripFinishReason {
        switch self {
        case .userButton:
            return .userStop
        case .fatalError:
            return .fatalError
        case .appLifecycle:
            return .lifecycleStop
        case .diskLimit:
            return .diskLimit
        case .captureInterrupted:
            return .captureInterrupted
        case .appBackground:
            return .backgroundStop
        }
    }
}

extension DashcamManager: AVCaptureFileOutputRecordingDelegate {
    nonisolated func fileOutput(
        _ output: AVCaptureFileOutput,
        didStartRecordingTo fileURL: URL,
        from connections: [AVCaptureConnection]
    ) {
        let started = ProcessInfo.processInfo.systemUptime
        Task { @MainActor in
            guard state == .recording || state == .preparing,
                  allowsCurrentCapture, !sessionInterrupted,
                  let ref = segmentUsageRefs[fileURL], currentSegmentURL == fileURL,
                  activeVideoSessionId == ref.video else { return }
            actualRecording = true
            if ref.camera == "driver" {
                driverMonitoring.beginMonitoring(video: ref.video, trip: ref.trip)
                actualDms = true
            }
            if analyticsStartedVideo != ref.video {
                analyticsStartedVideo = ref.video
                analyticsStartedUptime = started
                analyticsStartedConsent = UsageAnalytics.shared.consentEpoch
                videoUsage("video_started", kind: "recording")
                if ref.camera != "driver" {
                    driverMonitoring.usage.begin(video: ref.video, trip: ref.trip, full: false)
                }
            }
            emitSegmentUsage("video_segment_started", ref: ref)
        }
    }

    nonisolated func fileOutput(
        _ output: AVCaptureFileOutput,
        didFinishRecordingTo outputFileURL: URL,
        from connections: [AVCaptureConnection],
        error: Error?
    ) {
        Task { @MainActor in
            let usageRef = segmentUsageRefs.removeValue(forKey: outputFileURL)
            guard state != .idle, activeVideoSessionId != nil else {
                // Keep late files on disk for recovery, never restart an ended video.
                if let ref = usageRef {
                    emitSegmentUsage("video_error", ref: ref, result: "late_completion")
                }
                return
            }
            // A late completion from another recording must not clear the new segment.
            let belongsToOtherVideo = usageRef.map { ref in
                activeVideoSessionId != nil && activeVideoSessionId != ref.video
            } ?? false
            if belongsToOtherVideo || (currentSegmentURL != nil && currentSegmentURL != outputFileURL) {
                if let ref = usageRef {
                    emitSegmentUsage("video_error", ref: ref, result: "stale_callback")
                }
                Self.__dbg("[DASHCAM] stale completion retained on disk; active segment untouched")
                return
            }
            let expectedSegmentURL = currentSegmentURL
            let segmentStartedAt = currentSegmentStartedAt ?? Date()
            let segmentEndedAt = Date()
            print("[SEG_ROTATE] didFinishRecording ENTER at=\(Date()) outputFileURL=\(outputFileURL.path) expectedSegmentURL=\(expectedSegmentURL?.path ?? "nil") segmentStartedAt=\(segmentStartedAt.formatted(.iso8601)) segmentEndedAt=\(segmentEndedAt.formatted(.iso8601)) currentSegmentId=\(currentSegmentId ?? "nil") state=\(state)")
            Self.__dbg("[SEG_ROTATE] didFinishRecording ENTER at=\(Date()) outputFileURL=\(outputFileURL.path) expectedSegmentURL=\(expectedSegmentURL?.path ?? "nil") segmentStartedAt=\(segmentStartedAt.formatted(.iso8601)) segmentEndedAt=\(segmentEndedAt.formatted(.iso8601)) currentSegmentId=\(currentSegmentId ?? "nil") state=\(state)")

            currentSegmentURL = nil
            currentSegmentStartedAt = nil
            isSegmentFinishing = false
            lastSegmentFinishRequestedAt = nil
            
            stopSegmentWatchdog()
            
            var segmentURL = outputFileURL

            if let error {
                actualRecording = false
                endDms()
                if let ref = usageRef { emitSegmentUsage("video_error", ref: ref, result: "capture_error") }
                let fm = FileManager.default
                let actualURL: URL? = {
                    if fm.fileExists(atPath: outputFileURL.path) {
                        return outputFileURL
                    }

                    if let expectedSegmentURL,
                       fm.fileExists(atPath: expectedSegmentURL.path) {
                        return expectedSegmentURL
                    }

                    return nil
                }()

                let actualSize: Int = {
                    guard let actualURL else { return 0 }
                    return (try? actualURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                }()

               
                print("[Dashcam] didFinishRecordingTo warning = \(error.localizedDescription), fileExists=\(actualURL != nil), size=\(actualSize)")
                Self.__dbg("[Dashcam] didFinishRecordingTo warning = \(error.localizedDescription), fileExists=\(actualURL != nil), size=\(actualSize)")

                if let actualURL, actualSize > 0 {
                    segmentURL = actualURL
                } else {
                    if let ref = usageRef { emitSegmentUsage("video_segment_finalized", ref: ref, result: "error") }
                    lastSegmentStartAt = nil

                    if let actualURL {
                        try? fm.removeItem(at: actualURL)
                    }

                    lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamSystemInterruptedFormat), error.localizedDescription))

                    if state == .stopping || UIApplication.shared.applicationState == .background {
                        if state != .stopping { rememberVideoResume() }
                        await finalizeStoppedSession(trigger: pendingStopTrigger ?? .appBackground)
                        return
                    }
                    if shouldResumeAfterInterruption || sessionInterrupted {
                        print("[Dashcam] segment interrupted, waiting for automatic resume after interruption end")
                        Self.__dbg("[Dashcam] segment interrupted, waiting for automatic resume after interruption end")

                        currentSegmentId = nil
                        currentSegmentURL = nil
                        currentSegmentStartedAt = nil
                        isSegmentFinishing = false
                        lastSegmentFinishRequestedAt = nil

                        pendingInterruptionResumeTask?.cancel()
                        pendingInterruptionResumeTask = Task { [weak self] in
                            guard let self else { return }

                            try? await Task.sleep(nanoseconds: 5_000_000_000)

                            guard !Task.isCancelled else { return }
                            guard self.state == .recording || self.state == .preparing else { return }
                            guard !self.movieOutput.isRecording else { return }

                            let appState = UIApplication.shared.applicationState
                            guard appState != .background else {
                                print("[Dashcam] didFinish watchdog skipped: app in background, waiting for interruption-ended resume")
                                return
                            }

                            print("[Dashcam] didFinish watchdog fired -> forcing resume after interrupted segment, appState=\(appState.rawValue)")
                            Self.__dbg("[Dashcam] didFinish watchdog fired -> forcing resume after interrupted segment, appState=\(appState.rawValue)")
                            await self.attemptResumeAfterInterruption(force: true)
                        }

                        return
                    }

                    currentSegmentId = nil
                    currentSegmentURL = nil
                    currentSegmentStartedAt = nil
                    isSegmentFinishing = false
                    lastSegmentFinishRequestedAt = nil

                    if captureSession.isRunning, state == .recording {
                        print("[Dashcam] didFinish real failure while session is alive -> restarting next segment")
                        Self.__dbg("[Dashcam] didFinish real failure while session is alive -> restarting next segment")

                        do {
                            try startNextSegment()
                            return
                        } catch {
                            print("[Dashcam] failed to restart segment after didFinish error: \(error.localizedDescription)")
                            Self.__dbg("[Dashcam] failed to restart segment after didFinish error: \(error.localizedDescription)")
                            lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamSegmentRestartFailedFormat), error.localizedDescription))
                        }
                    }

                    let trigger = pendingStopTrigger ?? .fatalError
                    await finalizeStoppedSession(trigger: trigger)
                    return
                }
            }

            let sessionIdForSegment: String
            if let ref = usageRef {
                sessionIdForSegment = ref.video
            } else if let activeVideoSessionId {
                sessionIdForSegment = activeVideoSessionId
            } else if let fallback = lastStoppedVideoSessionId {
                sessionIdForSegment = fallback
                print("[SEG_ROTATE] using lastStoppedVideoSessionId fallback = \(fallback)")
                Self.__dbg("[SEG_ROTATE] using lastStoppedVideoSessionId fallback = \(fallback)")
            } else {
                print("[SEG_ROTATE] no session id for completed segment, file will not be indexed")
                Self.__dbg("[SEG_ROTATE] no session id for completed segment, file will not be indexed")
                return
            }

           
            guard FileManager.default.fileExists(atPath: segmentURL.path) else {
                if let ref = usageRef { emitSegmentUsage("video_segment_finalized", ref: ref, result: "error") }
                print("[Dashcam] recorded file missing after successful finish")
                Self.__dbg("[Dashcam] recorded file missing after successful finish")
                if state == .stopping { await finalizeStoppedSession(trigger: pendingStopTrigger ?? .captureInterrupted) }
                return
            }

            let size = fileSize(segmentURL)

            let range = segmentStartedAt...segmentEndedAt
            let samplesInRange = sensorManager.samples(in: range)
            let eventsInRange = sensorManager.events(in: range)

            let startSample = sensorManager.nearestSample(to: segmentStartedAt)
            let endSample = sensorManager.nearestSample(to: segmentEndedAt)

            let startSpeedKmh = startSample?.speed_m_s.flatMap { speed in
                speed >= 0 ? speed * 3.6 : nil
            }

            let endSpeedKmh = endSample?.speed_m_s.flatMap { speed in
                speed >= 0 ? speed * 3.6 : nil
            }

            let eventTypesNearby = Array(Set(eventsInRange.map { $0.type.rawValue })).sorted()

            do {
                print("[SEG_ROTATE] addCompletedSegment CALL at=\(Date()) sessionId=\(sessionIdForSegment) fileURL=\(segmentURL.path) startedAt=\(segmentStartedAt.formatted(.iso8601)) endedAt=\(segmentEndedAt.formatted(.iso8601)) size=\(size)")
                Self.__dbg("[SEG_ROTATE] addCompletedSegment CALL at=\(Date()) sessionId=\(sessionIdForSegment) fileURL=\(segmentURL.path) startedAt=\(segmentStartedAt.formatted(.iso8601)) endedAt=\(segmentEndedAt.formatted(.iso8601)) size=\(size)")
                try archiveStore.addCompletedSegment(
                    sessionId: sessionIdForSegment,
                    fileURL: segmentURL,
                    startedAt: segmentStartedAt,
                    endedAt: segmentEndedAt,
                    sizeBytes: size,
                    timelineStartSampleT: startSample?.t,
                    timelineEndSampleT: endSample?.t,
                    startLat: startSample?.lat,
                    startLon: startSample?.lon,
                    endLat: endSample?.lat,
                    endLon: endSample?.lon,
                    startSpeedKmh: startSpeedKmh,
                    endSpeedKmh: endSpeedKmh,
                    samplesCount: samplesInRange.count,
                    eventsCount: eventsInRange.count,
                    eventTypesNearby: eventTypesNearby
                )
                
                print("[SEG_ROTATE] addCompletedSegment DONE at=\(Date()) sessionId=\(sessionIdForSegment) fileURL=\(segmentURL.path)")
                Self.__dbg("[SEG_ROTATE] addCompletedSegment DONE at=\(Date()) sessionId=\(sessionIdForSegment) fileURL=\(segmentURL.path)")
                
            } catch {
                if let ref = usageRef { emitSegmentUsage("video_segment_finalized", ref: ref, result: "error") }
                print("❌ archiveStore.addCompletedSegment failed: \(error)")
                Self.__dbg("❌ archiveStore.addCompletedSegment failed: \(error)")
                lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamSegmentSaveFailedFormat), error.localizedDescription))
                let trigger = pendingStopTrigger ?? .fatalError
                await finalizeStoppedSession(trigger: trigger)
                return
            }

            if let ref = usageRef {
                let file = segmentURL
                let result = error == nil && size > 0 ? "ok" : "error"
                // Measure media duration from the completed asset, not the stop-request clock.
                Task { @MainActor in
                    let seconds = (try? await AVURLAsset(url: file).load(.duration)).map { CMTimeGetSeconds($0) }
                    let duration = seconds.flatMap { value -> Int64? in
                        guard value.isFinite, value >= 0, value <= 604800 else { return nil }
                        return Int64(value * 1000)
                    }
                    self.emitSegmentUsage("video_segment_finalized", ref: ref, result: result,
                                          duration: duration, bytes: max(0, size))
                }
            }
            if state != .recording {
                await quotaManager.notifySegmentCommitted(sizeBytes: size)
            }
            await crashCoordinator.processTimerReadyCrashClips()

            // This callback may have awaited I/O while another video began.
            guard activeVideoSessionId == sessionIdForSegment else { return }
            if state == .stopping {
                scheduleCrashUploadDrain(after: 0.5)
                let trigger = pendingStopTrigger ?? .captureInterrupted
                await finalizeStoppedSession(trigger: trigger)
                return
            }

            guard state == .recording else { return }
            if UIApplication.shared.applicationState == .background && !allowsCurrentCapture {
                rememberVideoResume()
                await finalizeStoppedSession(trigger: .appBackground)
                return
            }
            guard allowsCurrentCapture, !sessionInterrupted else {
                actualRecording = false
                endDms()
                rememberVideoResume()
                await finalizeStoppedSession(trigger: .captureInterrupted)
                return
            }

            evaluateQuotaForNextSegment(force: true)
            if shouldStopAfterCurrentSegment {
                lastError = .unknown(quotaStopErrorMessage ?? DashcamError.insufficientSpaceForNextSegment.localizedDescription)
                await finalizeStoppedSession(trigger: .diskLimit)
                return
            }
            scheduleCrashUploadDrain(after: 2.0)

            do {
                try startNextSegment()
            } catch {
                lastError = .unknown(String(format: LocalizationCatalog.text(.dashcamNextSegmentStartFailedFormat), error.localizedDescription))
                let trigger = pendingStopTrigger ?? .fatalError
                await finalizeStoppedSession(trigger: trigger)
                return
            }
        }
    }
}
