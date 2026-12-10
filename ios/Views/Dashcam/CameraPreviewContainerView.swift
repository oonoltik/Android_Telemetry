import SwiftUI
import UIKit
import AVFoundation

final class CameraPreviewHostView: UIView {

    override class var layerClass: AnyClass {
        AVCaptureVideoPreviewLayer.self
    }

    private var previewLayer: AVCaptureVideoPreviewLayer {
        layer as! AVCaptureVideoPreviewLayer
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        layer.cornerRadius = 12
        layer.masksToBounds = true
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        backgroundColor = .black
        layer.cornerRadius = 12
        layer.masksToBounds = true
    }

    func bind(session: AVCaptureSession?) {
        previewLayer.videoGravity = .resizeAspectFill

        if previewLayer.session !== session {
            previewLayer.session = session
        }

        previewLayer.connection?.isEnabled = true
    }

    private var desiredVisible = false
    private var reportedVisible = false
    private var visibilityCallback: ((Bool) -> Void)?

    func updateVisibility(_ visible: Bool, callback: @escaping (Bool) -> Void) {
        desiredVisible = visible
        visibilityCallback = callback
        reportVisibility()
    }

    private func reportVisibility() {
        let attached = desiredVisible && window != nil && bounds.width > 0 && bounds.height > 0
            && previewLayer.session?.isRunning == true
        guard attached != reportedVisible else { return }
        reportedVisible = attached
        visibilityCallback?(attached)
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        reportVisibility()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        previewLayer.frame = bounds
        reportVisibility()
    }
}

struct CameraPreviewContainerView: UIViewRepresentable {

    let sessionProvider: DashcamPreviewSessionProvider
    let visible: Bool
    let onSurfaceVisibility: (Bool) -> Void

    func makeUIView(context: Context) -> CameraPreviewHostView {
        let view = CameraPreviewHostView()
        view.backgroundColor = .black
        view.bind(session: sessionProvider.previewSession)
        view.updateVisibility(visible, callback: onSurfaceVisibility)
        return view
    }

    func updateUIView(_ uiView: CameraPreviewHostView, context: Context) {
        uiView.bind(session: sessionProvider.previewSession)
        uiView.updateVisibility(visible, callback: onSurfaceVisibility)
        uiView.setNeedsLayout()
    }
}
