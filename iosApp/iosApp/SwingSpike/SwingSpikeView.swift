// SPDX-License-Identifier: AGPL-3.0-or-later
#if DEBUG
import AVFoundation
import SwiftUI

/// Swing camera Phase 0 spike (throwaway, debug builds only): see `SwingSpikeRecorder`.
struct SwingSpikeView: View {
    @StateObject private var recorder = SwingSpikeRecorder()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                SpikePreview(session: recorder.session)
                    .frame(height: 300)
                    .background(Theme.bgElevated)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                Text(recorder.status).font(.of(.headline))
                Text(recorder.stats).font(.system(.footnote, design: .monospaced))
                Picker("Mode", selection: $recorder.selected) {
                    ForEach(recorder.modes) { mode in Text(mode.label).tag(Optional(mode)) }
                }
                .disabled(recorder.running)
                HStack {
                    Button(recorder.running ? "Stop" : "Arm") { recorder.toggle() }
                        .accessibilityIdentifier("swingSpike.arm")
                    Spacer()
                    Button("Save last 5 s") { recorder.saveLastFive() }
                        .disabled(!recorder.running)
                        .accessibilityIdentifier("swingSpike.save")
                    Spacer()
                    if !recorder.files.isEmpty, !recorder.running {
                        ShareLink("Share results", items: recorder.files)
                    }
                }
                .buttonStyle(.borderedProminent)
                Text("Recording stops if you leave the app.").font(.of(.caption)).foregroundStyle(Theme.warning)
                ForEach(Array(recorder.log.enumerated()), id: \.offset) { _, line in
                    Text(line).font(.system(.caption2, design: .monospaced))
                }
            }
            .padding()
        }
        .screenBackground()
        .navigationTitle("Swing camera test")
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { recorder.stop(reason: "Stopped: the app left the screen") }
        }
        .onDisappear { recorder.stop() }
    }
}

private struct SpikePreview: UIViewRepresentable {
    let session: AVCaptureSession

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer? { layer as? AVCaptureVideoPreviewLayer }
    }

    func makeUIView(context _: Context) -> PreviewView {
        let view = PreviewView()
        view.previewLayer?.session = session
        view.previewLayer?.videoGravity = .resizeAspect
        return view
    }

    func updateUIView(_: PreviewView, context _: Context) {}
}
#endif
