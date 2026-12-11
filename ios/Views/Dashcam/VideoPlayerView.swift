import SwiftUI
import AVKit
import Combine

struct VideoPlayerView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = AVPlayer(url: url)
        return vc
    }

    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {}
}

/// Retain one player for the sheet lifetime. A ready item is not yet a played video.
@MainActor
private final class ArchivePlaybackAnalytics: ObservableObject {
    let player: AVPlayer
    private let kind: String
    private let videoSessionID: String?
    private var observations: [NSKeyValueObservation] = []
    private var failureObserver: NSObjectProtocol?
    private var started = false
    private var failed = false
    private var active = false

    init(url: URL, kind: String, videoSessionID: String?) {
        self.player = AVPlayer(url: url)
        self.kind = kind
        self.videoSessionID = videoSessionID
    }

    func begin() {
        guard !active else { return }
        active = true
        observations = [
            player.observe(\.timeControlStatus, options: [.initial, .new]) { [weak self] _, _ in
                Task { @MainActor in self?.checkState() }
            },
            player.observe(\.status, options: [.initial, .new]) { [weak self] _, _ in
                Task { @MainActor in self?.checkState() }
            }
        ]
        if let item = player.currentItem {
            observations.append(item.observe(\.status, options: [.initial, .new]) { [weak self] _, _ in
                Task { @MainActor in self?.checkState() }
            })
            failureObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemFailedToPlayToEndTime, object: item, queue: .main
            ) { [weak self] _ in
                Task { @MainActor in self?.recordFailure() }
            }
        }
    }

    private func checkState() {
        guard active else { return }
        if player.status == .failed || player.currentItem?.status == .failed { recordFailure(); return }
        if !started && player.timeControlStatus == .playing {
            started = true
            UsageAnalytics.shared.record("video_play_started", videoSessionID: videoSessionID, kind: kind)
        }
    }

    private func recordFailure() {
        guard active, !failed else { return }
        failed = true
        UsageAnalytics.shared.record("video_play_failed", videoSessionID: videoSessionID,
                                     kind: kind, result: "playback_error")
    }

    func end() {
        active = false
        player.pause()
        observations.removeAll()
        if let token = failureObserver { NotificationCenter.default.removeObserver(token) }
        failureObserver = nil
    }
}

struct AnalyticsArchivePlayer: View {
    @StateObject private var tracking: ArchivePlaybackAnalytics

    init(url: URL, kind: String, videoSessionID: String?) {
        _tracking = StateObject(wrappedValue: ArchivePlaybackAnalytics(url: url, kind: kind, videoSessionID: videoSessionID))
    }

    var body: some View {
        VideoPlayer(player: tracking.player)
            .onAppear { tracking.begin() }
            .onDisappear { tracking.end() }
    }
}
