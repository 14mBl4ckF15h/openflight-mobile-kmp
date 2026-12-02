// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion.swingspike

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A resolution and frame rate the back camera offers; [highSpeed] needs the constrained session. */
data class SpikeMode(
    val width: Int,
    val height: Int,
    val fps: Int,
    val highSpeed: Boolean,
) {
    val label: String get() = "${height}p$fps" + if (highSpeed) " (high speed)" else ""
}

/**
 * Swing camera Phase 0 spike (throwaway): Camera2 to a hardware encoder's input surface, encoded
 * samples into a ring, clips muxed with no re-encode. Call from the main thread; callbacks run on
 * [handler]'s thread.
 */
@RequiresApi(Build.VERSION_CODES.P)
@Suppress("TooManyFunctions", "ReturnCount") // One throwaway class holds the whole capture path.
class SpikeCamera(
    context: Context,
    private val onError: (String) -> Unit,
) {
    val frames = AtomicInteger()
    val gaps = AtomicInteger()

    @Volatile var ring = EncodedRing(RING_US)
        private set

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("swingspike-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val cameraId: String? =
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraMetadata.LENS_FACING_BACK
        }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var input: Surface? = null

    @Volatile private var stopped = true

    @Volatile private var format: MediaFormat? = null

    @Volatile private var ptsToNanoTimeNs = Long.MAX_VALUE
    private var lastPtsUs = 0L

    /** The modes offered, fastest first. */
    fun modes(): List<SpikeMode> {
        val id = cameraId ?: return emptyList()
        val traits = manager.getCameraCharacteristics(id)
        val map = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val fast =
            map.highSpeedVideoSizes.toList().filter { it in SIZES }.flatMap { size ->
                map
                    .getHighSpeedVideoFpsRangesFor(size)
                    .filter { it.lower == it.upper && it.upper <= MAX_FPS }
                    .map { SpikeMode(size.width, size.height, it.upper, highSpeed = true) }
            }
        val ranges = traits.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val normal =
            map.getOutputSizes(MediaCodec::class.java).orEmpty().filter { it in SIZES }.flatMap { size ->
                val minFrameNs = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
                NORMAL_FPS
                    .filter { fps -> Range(fps, fps) in ranges && minFrameNs <= NS_PER_S / fps + FRAME_SLACK_NS }
                    .map { SpikeMode(size.width, size.height, it, highSpeed = false) }
            }
        return (fast + normal).sortedWith(compareByDescending<SpikeMode> { it.fps }.thenByDescending { it.height })
    }

    @SuppressLint("MissingPermission") // The activity checks CAMERA first.
    fun start(
        mode: SpikeMode,
        preview: Surface,
    ) {
        val id = cameraId ?: return onError("No back camera")
        frames.set(0)
        gaps.set(0)
        lastPtsUs = 0
        ring = EncodedRing(RING_US)
        ptsToNanoTimeNs = Long.MAX_VALUE
        stopped = false
        val encoderInput = startEncoder(mode)
        manager.openCamera(
            id,
            executor,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    if (stopped) camera.close() else openSession(camera, mode, preview, encoderInput)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    onError("The camera was taken by another app")
                }

                override fun onError(
                    camera: CameraDevice,
                    error: Int,
                ) {
                    camera.close()
                    onError("Camera error $error")
                }
            },
        )
    }

    /** The encoded clip between two `System.nanoTime()` values, as an MP4. Blocks; call off the main thread. */
    fun save(
        file: File,
        fromNs: Long,
        toNs: Long,
    ): String {
        val outputFormat = checkNotNull(format) { "no video yet" }
        val offsetNs = ptsToNanoTimeNs
        val clip = ring.clip((fromNs - offsetNs) / NS_PER_US, (toNs - offsetNs) / NS_PER_US)
        check(clip.isNotEmpty()) { "the buffer is empty" }
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val rotation =
            cameraId?.let {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_ORIENTATION)
            }
        muxer.setOrientationHint(rotation ?: 0)
        val track = muxer.addTrack(outputFormat)
        muxer.start()
        val info = MediaCodec.BufferInfo()
        clip.forEach { sample ->
            val flags = if (sample.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, sample.bytes.size, sample.ptsUs - clip.first().ptsUs, flags)
            muxer.writeSampleData(track, ByteBuffer.wrap(sample.bytes), info)
        }
        muxer.stop()
        muxer.release()
        val seconds = (clip.last().ptsUs - clip.first().ptsUs) / US_PER_S
        return "%.2f s, %d frames".format(java.util.Locale.ROOT, seconds, clip.size)
    }

    fun stop() {
        stopped = true
        handler.post {
            session?.close()
            session = null
            device?.close()
            device = null
            codec?.run {
                stop()
                release()
            }
            codec = null
            input?.release()
            input = null
        }
    }

    fun release() {
        stop()
        thread.quitSafely()
    }

    private fun startEncoder(mode: SpikeMode): Surface {
        val hevc = encoder(MediaFormat.MIMETYPE_VIDEO_HEVC, mode)
        val made =
            hevc ?: checkNotNull(encoder(MediaFormat.MIMETYPE_VIDEO_AVC, mode)) { "No encoder for ${mode.label}" }
        val surface = made.createInputSurface()
        made.start()
        codec = made
        input = surface
        return surface
    }

    private fun encoder(
        mime: String,
        mode: SpikeMode,
    ): MediaCodec? {
        val made = MediaCodec.createEncoderByType(mime)
        val video = made.codecInfo.getCapabilitiesForType(mime).videoCapabilities
        if (video == null || !video.areSizeAndRateSupported(mode.width, mode.height, mode.fps.toDouble())) {
            made.release()
            return null
        }
        val settings =
            MediaFormat.createVideoFormat(mime, mode.width, mode.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, video.bitrateRange.clamp(if (mode.fps > FAST) HIGH_BPS else BPS))
                setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
                setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_S)
            }
        made.setCallback(encoderCallback(mode.fps), handler)
        made.configure(settings, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return made
    }

    private fun encoderCallback(fps: Int) =
        object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(
                codec: MediaCodec,
                index: Int,
            ) = Unit

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo,
            ) {
                if (stopped) return
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(bytes)
                    count(info.presentationTimeUs, fps)
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    ring.append(EncodedSample(info.presentationTimeUs, key, bytes))
                }
                codec.releaseOutputBuffer(index, false)
            }

            override fun onError(
                codec: MediaCodec,
                e: MediaCodec.CodecException,
            ) = onError("Encoder error: ${e.diagnosticInfo}")

            override fun onOutputFormatChanged(
                codec: MediaCodec,
                format: MediaFormat,
            ) {
                this@SpikeCamera.format = format
            }
        }

    private fun count(
        ptsUs: Long,
        fps: Int,
    ) {
        frames.incrementAndGet()
        if (lastPtsUs != 0L && ptsUs - lastPtsUs > GAP_FRAMES * US_PER_S / fps) gaps.incrementAndGet()
        lastPtsUs = ptsUs
        // Camera timestamps are on nanoTime's or elapsedRealtime's clock, depending on the phone.
        val ptsNs = ptsUs * NS_PER_US
        val now = System.nanoTime()
        val monotonicLagNs = now - ptsNs
        val bootOffsetNs = now - android.os.SystemClock.elapsedRealtimeNanos()
        val bootLagNs = monotonicLagNs - bootOffsetNs
        ptsToNanoTimeNs = if (abs(bootLagNs) < abs(monotonicLagNs)) bootOffsetNs else 0L
    }

    private fun openSession(
        camera: CameraDevice,
        mode: SpikeMode,
        preview: Surface,
        encoderInput: Surface,
    ) {
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    session = configured
                    if (!stopped) repeat(camera, configured, mode, listOf(preview, encoderInput))
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) =
                    onError("The camera refused ${mode.label}")
            }
        val type = if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(encoderInput))
        camera.createCaptureSession(SessionConfiguration(type, outputs, executor, callback))
    }

    private fun repeat(
        camera: CameraDevice,
        configured: CameraCaptureSession,
        mode: SpikeMode,
        targets: List<Surface>,
    ) {
        val request =
            camera
                .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                .apply {
                    targets.forEach(::addTarget)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(mode.fps, mode.fps))
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }.build()
        if (configured is CameraConstrainedHighSpeedCaptureSession) {
            configured.setRepeatingBurstRequests(
                configured.createHighSpeedRequestList(request),
                executor,
                object : CameraCaptureSession.CaptureCallback() {},
            )
        } else {
            configured.setSingleRepeatingRequest(request, executor, object : CameraCaptureSession.CaptureCallback() {})
        }
    }

    private companion object {
        val SIZES = setOf(Size(1920, 1080), Size(1280, 720))
        val NORMAL_FPS = listOf(60, 30)
        const val MAX_FPS = 240
        const val FAST = 120
        const val BPS = 25_000_000
        const val HIGH_BPS = 40_000_000
        const val KEY_FRAME_S = 0.5f
        const val RING_US = 8_000_000L
        const val NS_PER_US = 1000L
        const val NS_PER_S = 1_000_000_000L
        const val US_PER_S = 1_000_000.0
        const val FRAME_SLACK_NS = 200_000L
        const val GAP_FRAMES = 1.5
    }
}
