// SPDX-License-Identifier: AGPL-3.0-or-later
#if DEBUG
@preconcurrency import AVFoundation
import Shared
import UIKit
import VideoToolbox

// Swing camera Phase 0 spike (throwaway, debug builds only): can this phone hold high-frame-rate
// capture for 30 minutes, and how long after impact does the Pi's shot event arrive?

/// One frame rate the camera offers at 1080p (or 720p when 1080p can't reach it).
struct SpikeMode: Identifiable, Hashable {
    let width: Int32
    let height: Int32
    let fps: Int
    var id: String { label }
    var label: String { "\(height)p\(fps)" }
}

/// Encoded video only, trimmed from the front to `seconds`. Not thread-safe.
final class EncodedRing {
    let seconds: Double
    private var samples: [CMSampleBuffer] = []
    private var head = 0
    private(set) var bytes = 0

    init(seconds: Double) { self.seconds = seconds }

    var newest: CMTime? { samples.last.map { CMSampleBufferGetPresentationTimeStamp($0) } }

    func append(_ sample: CMSampleBuffer) {
        samples.append(sample)
        bytes += CMSampleBufferGetTotalSampleSize(sample)
        let now = CMSampleBufferGetPresentationTimeStamp(sample).seconds
        while head < samples.count, now - CMSampleBufferGetPresentationTimeStamp(samples[head]).seconds > seconds {
            bytes -= CMSampleBufferGetTotalSampleSize(samples[head])
            head += 1
        }
        if head > 1024 {
            samples.removeFirst(head)
            head = 0
        }
    }

    /// The samples from the last key frame at or before `start` up to `end`.
    func clip(from start: CMTime, to end: CMTime) -> [CMSampleBuffer] {
        let live = samples[head...]
        let firstKey = live.firstIndex { Self.isKey($0) }
        let key = live.lastIndex { Self.isKey($0) && CMSampleBufferGetPresentationTimeStamp($0) <= start } ?? firstKey
        guard let key else { return [] }
        return live[key...].filter { CMSampleBufferGetPresentationTimeStamp($0) <= end }
    }

    static func isKey(_ sample: CMSampleBuffer) -> Bool {
        let list = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        return !((list?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)
    }
}

/// Sharp sounds above the running noise floor, on the capture clock.
struct TransientDetector {
    private(set) var recent: [(time: Double, peak: Float)] = []
    private var floor: Float = 0.01
    private var lastHit = 0.0

    mutating func process(_ buffer: CMSampleBuffer) {
        guard let format = CMSampleBufferGetFormatDescription(buffer),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee,
              let block = CMSampleBufferGetDataBuffer(buffer) else { return }
        var length = 0
        var pointer: UnsafeMutablePointer<CChar>?
        guard CMBlockBufferGetDataPointer(
            block, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &length, dataPointerOut: &pointer
        ) == noErr, let pointer else { return }
        // Only 16-bit integer PCM, the output's default on iOS; anything else is ignored.
        guard asbd.mBitsPerChannel == 16, asbd.mFormatFlags & kAudioFormatFlagIsFloat == 0 else { return }
        let start = CMSampleBufferGetPresentationTimeStamp(buffer).seconds
        let channels = max(1, Int(asbd.mChannelsPerFrame))
        let window = max(1, Int(asbd.mSampleRate * 0.002)) * channels
        pointer.withMemoryRebound(to: Int16.self, capacity: length / 2) { pcm in
            let count = length / 2
            for offset in stride(from: 0, to: count, by: window) {
                var peak: Float = 0
                for index in offset ..< min(offset + window, count) {
                    peak = max(peak, abs(Float(pcm[index])) / 32768)
                }
                let time = start + Double(offset / channels) / asbd.mSampleRate
                if peak > 0.15, peak > floor * 8, time - lastHit > 0.05 {
                    lastHit = time
                    recent.append((time, peak))
                }
                floor = floor * 0.995 + peak * 0.005
            }
        }
        recent.removeAll { start - $0.time > 15 }
    }
}

@MainActor
final class SwingSpikeRecorder: NSObject, ObservableObject {
    @Published private(set) var modes: [SpikeMode] = []
    @Published var selected: SpikeMode?
    @Published private(set) var running = false
    @Published private(set) var status = "Idle"
    @Published private(set) var stats = ""
    @Published private(set) var log: [String] = []
    @Published private(set) var files: [URL] = []

    nonisolated let session = AVCaptureSession()
    nonisolated private let queue = DispatchQueue(label: "swingspike.capture", qos: .userInteractive)
    nonisolated private let audioQueue = DispatchQueue(label: "swingspike.audio")
    nonisolated private let pipeline: SpikePipeline

    private let bridge = SwingSpikeBridge()
    private var timer: Timer?
    private var synthetic: Timer?
    private var startedAt = Date()
    private var csv: FileHandle?
    private var eventsCsv: FileHandle?
    private var seen: Set<String> = []
    private var lastFrames = 0
    private var lastTick = 0.0
    private var lastRowSeconds = -10.0

    override init() {
        pipeline = SpikePipeline(queue: queue)
        super.init()
        pipeline.clock = { [session] in session.synchronizationClock }
        loadModes()
    }

    private var camera: AVCaptureDevice? {
        AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
    }

    private func format(for mode: SpikeMode, on device: AVCaptureDevice) -> AVCaptureDevice.Format? {
        device.formats.first { format in
            let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
            let type = CMFormatDescriptionGetMediaSubType(format.formatDescription)
            return size.width == mode.width && size.height == mode.height
                && type == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
                && format.videoSupportedFrameRateRanges.contains { $0.maxFrameRate >= Double(mode.fps) }
        }
    }

    private func loadModes() {
        guard let camera else {
            // The simulator has no camera: a drawn test pattern still exercises encode, ring and save.
            modes = [SpikeMode(width: 1920, height: 1080, fps: 60)]
            selected = modes.first
            status = "No camera here: using a test pattern"
            return
        }
        modes = [240, 120, 60].flatMap { fps in
            [SpikeMode(width: 1920, height: 1080, fps: fps), SpikeMode(width: 1280, height: 720, fps: fps)]
        }.filter { format(for: $0, on: camera) != nil }
        selected = modes.first { $0.fps == 120 } ?? modes.first
    }

    func toggle() {
        if running { stop() } else { Task { await start() } }
    }

    private func start() async {
        guard let mode = selected else { return }
        if camera != nil {
            guard await AVCaptureDevice.requestAccess(for: .video) else {
                status = "Camera permission denied (iOS Settings > OpenFlight)"
                return
            }
            _ = await AVCaptureDevice.requestAccess(for: .audio)
        }
        do {
            try pipeline.configure(mode: mode)
            if let camera { try configure(camera, mode: mode) }
        } catch {
            status = "Could not start: \(error.localizedDescription)"
            return
        }
        startedAt = Date()
        lastFrames = 0
        lastTick = CACurrentMediaTime()
        lastRowSeconds = -10
        seen = []
        openLogs(mode)
        UIApplication.shared.isIdleTimerDisabled = true
        UIDevice.current.isBatteryMonitoringEnabled = true
        running = true
        status = "Recording \(mode.label)"
        if camera != nil {
            let session = session
            queue.async { session.startRunning() }
        } else {
            startSynthetic(fps: mode.fps)
        }
        bridge.start { [weak self] event in
            MainActor.assumeIsolated { self?.received(event) }
        }
        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
    }

    func stop(reason: String = "Stopped") {
        guard running else { return }
        running = false
        timer?.invalidate()
        synthetic?.invalidate()
        bridge.stop()
        let session = session
        queue.async { if session.isRunning { session.stopRunning() } }
        pipeline.stop()
        UIApplication.shared.isIdleTimerDisabled = false
        try? csv?.close()
        try? eventsCsv?.close()
        csv = nil
        eventsCsv = nil
        status = reason
    }

    private func configure(_ device: AVCaptureDevice, mode: SpikeMode) throws {
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        session.inputs.forEach(session.removeInput)
        session.outputs.forEach(session.removeOutput)
        session.sessionPreset = .inputPriority
        let input = try AVCaptureDeviceInput(device: device)
        guard session.canAddInput(input) else { throw SpikeError.message("the camera input was refused") }
        session.addInput(input)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.setSampleBufferDelegate(pipeline, queue: queue)
        guard session.canAddOutput(output) else { throw SpikeError.message("the video output was refused") }
        session.addOutput(output)
        if let mic = AVCaptureDevice.default(for: .audio),
           AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
           let micInput = try? AVCaptureDeviceInput(device: mic), session.canAddInput(micInput) {
            session.addInput(micInput)
            let audio = AVCaptureAudioDataOutput()
            audio.setSampleBufferDelegate(pipeline, queue: audioQueue)
            if session.canAddOutput(audio) { session.addOutput(audio) }
        }
        guard let format = format(for: mode, on: device) else { throw SpikeError.message("no format for \(mode.label)") }
        try device.lockForConfiguration()
        device.activeFormat = format
        let duration = CMTime(value: 1, timescale: CMTimeScale(mode.fps))
        device.activeVideoMinFrameDuration = duration
        device.activeVideoMaxFrameDuration = duration
        device.unlockForConfiguration()
    }

    private func startSynthetic(fps: Int) {
        synthetic = Timer.scheduledTimer(withTimeInterval: 1 / Double(fps), repeats: true) { [pipeline] _ in
            pipeline.pushSynthetic()
        }
    }

    // MARK: Logging

    private func openLogs(_ mode: SpikeMode) {
        let stamp = ISO8601DateFormatter().string(from: startedAt).replacingOccurrences(of: ":", with: "-")
        csv = open(
            "health-\(stamp).csv",
            header: "elapsed_s,mode,fps,frames,dropped_by_camera,timestamp_gaps,encode_errors,thermal,battery_pct,charging,ring_mb\n"
        )
        eventsCsv = open(
            "events-\(stamp).csv",
            header: "elapsed_s,kind,pi_timestamp,detail,delays_after_sounds_ms(peak),clip\n"
        )
        append("\(UIDevice.current.model) iOS \(UIDevice.current.systemVersion), \(mode.label)")
    }

    private func open(_ name: String, header: String) -> FileHandle? {
        let url = SpikePipeline.folder.appendingPathComponent(name)
        FileManager.default.createFile(atPath: url.path, contents: Data(header.utf8))
        files.append(url)
        let handle = try? FileHandle(forWritingTo: url)
        _ = try? handle?.seekToEnd()
        return handle
    }

    private func append(_ line: String) { log = Array(([line] + log).prefix(60)) }

    private func tick() {
        let counts = pipeline.counts()
        let now = CACurrentMediaTime()
        let fps = Double(counts.frames - lastFrames) / max(0.001, now - lastTick)
        lastFrames = counts.frames
        lastTick = now
        let elapsed = Date().timeIntervalSince(startedAt)
        let thermal = ["nominal", "fair", "serious", "critical"][min(3, ProcessInfo.processInfo.thermalState.rawValue)]
        let battery = Int(UIDevice.current.batteryLevel * 100)
        let charging = UIDevice.current.batteryState != .unplugged
        let mb = Double(counts.ringBytes) / 1_048_576
        stats = String(
            format: "%02d:%02d  %.1f fps  dropped %d  gaps %d  errors %d\n%@  battery %d%%%@  buffer %.1f MB",
            Int(elapsed) / 60, Int(elapsed) % 60, fps, counts.dropped, counts.gaps, counts.errors,
            thermal, battery, charging ? " (charging)" : "", mb
        )
        guard elapsed - lastRowSeconds >= 10 else { return }
        lastRowSeconds = elapsed
        let row = String(
            format: "%.0f,%@,%.1f,%d,%d,%d,%d,%@,%d,%@,%.1f\n",
            elapsed, selected?.label ?? "", fps, counts.frames, counts.dropped, counts.gaps, counts.errors,
            thermal, battery, charging ? "yes" : "no", mb
        )
        try? csv?.write(contentsOf: Data(row.utf8))
    }

    private func received(_ event: SwingSpikeEvent) {
        let now = pipeline.clockNow()
        let elapsed = Date().timeIntervalSince(startedAt)
        let sounds = pipeline.transients()
            .filter { now - $0.time < 10 }
            .map { String(format: "%.0f(%.2f)", (now - $0.time) * 1000, $0.peak) }
            .joined(separator: " ")
        var clip = ""
        if event.isShot, seen.insert(event.timestamp).inserted {
            clip = "shot-\(seen.count)"
            save(name: clip, eventTime: now)
        }
        append(String(format: "%.1fs %@ %@ sounds[ms ago]: %@", elapsed, event.kind, event.timestamp, sounds))
        let detail = event.detail.replacingOccurrences(of: ",", with: ";")
        let row = String(format: "%.3f,%@,%@,%@,%@,%@\n", elapsed, event.kind, event.timestamp, detail, sounds, clip)
        try? eventsCsv?.write(contentsOf: Data(row.utf8))
    }

    func saveLastFive() { save(name: "manual-\(Int(Date().timeIntervalSince(startedAt)))", eventTime: pipeline.clockNow(), pre: 5, post: 0) }

    private func save(name: String, eventTime: Double, pre: Double = 4, post: Double = 1) {
        let pipeline = pipeline
        Task {
            // The encoder runs a few frames behind the camera, so leave it time to catch up.
            try? await Task.sleep(for: .seconds(post + 0.3))
            do {
                let result = try await pipeline.save(name: name, from: eventTime - pre, to: eventTime + post)
                files.append(result.url)
                append(String(format: "saved %@: %.2f s, %d frames", name, result.seconds, result.frames))
            } catch {
                append("save \(name) failed: \(error.localizedDescription)")
            }
        }
    }
}

enum SpikeError: LocalizedError {
    case message(String)
    var errorDescription: String? { if case let .message(text) = self { text } else { nil } }
}

/// Camera frames in, hardware HEVC, encoded ring out. The encoder lives on `queue`; `lock`
/// guards the rest, so the main thread never waits behind a frame and event times stay honest.
final class SpikePipeline: NSObject, @unchecked Sendable,
    AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    struct Counts { var frames = 0, dropped = 0, gaps = 0, errors = 0, ringBytes = 0 }

    static let folder: URL = {
        let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("SwingSpike", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }()

    private let queue: DispatchQueue
    private let lock = NSLock()
    private var detector = TransientDetector()
    private var ring = EncodedRing(seconds: 8)
    private var encoder: VTCompressionSession?
    private var tally = Counts()
    private var lastPts: Double?
    private var fps = 120
    private var pool: CVPixelBufferPool?
    private var syntheticBusy = false

    init(queue: DispatchQueue) { self.queue = queue }

    /// The clock the session stamps audio and video with (the microphone's can drift from the host's).
    var clock: () -> CMClock? = { nil }

    func clockNow() -> Double { CMClockGetTime(clock() ?? CMClockGetHostTimeClock()).seconds }

    func counts() -> Counts {
        lock.withLock {
            var result = tally
            result.ringBytes = ring.bytes
            return result
        }
    }

    func transients() -> [(time: Double, peak: Float)] { lock.withLock { detector.recent } }

    func configure(mode: SpikeMode) throws {
        try queue.sync {
            lastPts = nil
            fps = mode.fps
            lock.withLock {
                tally = Counts()
                ring = EncodedRing(seconds: 8)
                detector = TransientDetector()
                syntheticBusy = false
            }
            var created: VTCompressionSession?
            let result = VTCompressionSessionCreate(
                allocator: nil, width: mode.width, height: mode.height, codecType: kCMVideoCodecType_HEVC,
                encoderSpecification: nil, imageBufferAttributes: nil, compressedDataAllocator: nil,
                outputCallback: nil, refcon: nil, compressionSessionOut: &created
            )
            guard result == noErr, let created else { throw SpikeError.message("encoder error \(result)") }
            let properties: [CFString: Any] = [
                kVTCompressionPropertyKey_RealTime: true,
                kVTCompressionPropertyKey_AllowFrameReordering: false,
                kVTCompressionPropertyKey_ExpectedFrameRate: mode.fps,
                kVTCompressionPropertyKey_MaxKeyFrameInterval: mode.fps / 2,
                kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration: 0.5,
                kVTCompressionPropertyKey_AverageBitRate: mode.fps >= 240 ? 40_000_000 : 25_000_000,
            ]
            VTSessionSetProperties(created, propertyDictionary: properties as CFDictionary)
            VTCompressionSessionPrepareToEncodeFrames(created)
            encoder = created
            pool = nil
            CVPixelBufferPoolCreate(nil, nil, [
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                kCVPixelBufferWidthKey: mode.width,
                kCVPixelBufferHeightKey: mode.height,
                kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            ] as CFDictionary, &pool)
        }
    }

    func stop() {
        queue.async {
            if let encoder = self.encoder {
                VTCompressionSessionInvalidate(encoder)
            }
            self.encoder = nil
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput buffer: CMSampleBuffer, from _: AVCaptureConnection) {
        if output is AVCaptureAudioDataOutput {
            lock.withLock { detector.process(buffer) }
            return
        }
        guard let image = CMSampleBufferGetImageBuffer(buffer) else { return }
        encode(image, at: CMSampleBufferGetPresentationTimeStamp(buffer))
    }

    func captureOutput(_ output: AVCaptureOutput, didDrop _: CMSampleBuffer, from _: AVCaptureConnection) {
        if output is AVCaptureVideoDataOutput { lock.withLock { tally.dropped += 1 } }
    }

    func pushSynthetic() {
        // Like the camera output: a frame that arrives while one is being encoded is dropped.
        let busy = lock.withLock {
            if syntheticBusy { tally.dropped += 1 }
            defer { syntheticBusy = true }
            return syntheticBusy
        }
        guard !busy else { return }
        queue.async {
            defer { self.lock.withLock { self.syntheticBusy = false } }
            guard let pool = self.pool else { return }
            var image: CVPixelBuffer?
            CVPixelBufferPoolCreatePixelBuffer(nil, pool, &image)
            guard let image else { return }
            CVPixelBufferLockBaseAddress(image, [])
            for plane in 0 ..< 2 {
                if let base = CVPixelBufferGetBaseAddressOfPlane(image, plane) {
                    let size = CVPixelBufferGetBytesPerRowOfPlane(image, plane) * CVPixelBufferGetHeightOfPlane(image, plane)
                    memset(base, plane == 0 ? Int32(self.counts().frames % 256) : 128, size)
                }
            }
            CVPixelBufferUnlockBaseAddress(image, [])
            self.encode(image, at: CMClockGetTime(CMClockGetHostTimeClock()))
        }
    }

    private func encode(_ image: CVImageBuffer, at pts: CMTime) {
        guard let encoder else { return }
        let gap = lastPts.map { pts.seconds - $0 > 1.5 / Double(fps) } ?? false
        lock.withLock {
            tally.frames += 1
            if gap { tally.gaps += 1 }
        }
        lastPts = pts.seconds
        VTCompressionSessionEncodeFrame(
            encoder, imageBuffer: image, presentationTimeStamp: pts,
            duration: CMTime(value: 1, timescale: CMTimeScale(fps)), frameProperties: nil, infoFlagsOut: nil
        ) { [weak self] status, _, sample in
            guard let self else { return }
            self.lock.withLock {
                if status == noErr, let sample { self.ring.append(sample) } else { self.tally.errors += 1 }
            }
        }
    }

    /// Writes the encoded samples straight to an MP4, with no re-encode.
    func save(name: String, from: Double, to: Double) async throws -> (url: URL, seconds: Double, frames: Int) {
        let scale: CMTimeScale = 1_000_000
        let samples = lock.withLock {
            ring.clip(
                from: CMTime(seconds: from, preferredTimescale: scale), to: CMTime(seconds: to, preferredTimescale: scale)
            )
        }
        guard let first = samples.first, let last = samples.last else { throw SpikeError.message("the buffer is empty") }
        let stamp = Int(Date().timeIntervalSince1970)
        let url = Self.folder.appendingPathComponent("\(name)-\(stamp).mp4")
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let input = AVAssetWriterInput(
            mediaType: .video, outputSettings: nil, sourceFormatHint: CMSampleBufferGetFormatDescription(first)
        )
        // Back camera frames are landscape; the phone stands upright on the tripod.
        input.transform = CGAffineTransform(rotationAngle: .pi / 2)
        input.expectsMediaDataInRealTime = false
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? SpikeError.message("the writer did not start") }
        let start = CMSampleBufferGetPresentationTimeStamp(first)
        writer.startSession(atSourceTime: start)
        for sample in samples {
            while !input.isReadyForMoreMediaData { try await Task.sleep(for: .milliseconds(2)) }
            guard input.append(sample) else { throw writer.error ?? SpikeError.message("a frame was refused") }
        }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? SpikeError.message("the writer failed") }
        let seconds = (CMSampleBufferGetPresentationTimeStamp(last) - start).seconds
        return (url, seconds, samples.count)
    }
}
#endif
