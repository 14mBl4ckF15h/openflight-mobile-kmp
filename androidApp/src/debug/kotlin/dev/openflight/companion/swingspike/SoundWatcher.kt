// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion.swingspike

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/** A sharp sound above the running noise floor, on `System.nanoTime()`'s clock. */
class Transient(
    val timeNs: Long,
    val peak: Float,
)

/** Swing camera Phase 0 spike: listens for the strike. Needs `RECORD_AUDIO` granted before [start]. */
class SoundWatcher {
    private val hits = ArrayDeque<Transient>()

    @Volatile private var running = false
    private var worker: Thread? = null

    fun recent(sinceNs: Long): List<Transient> = synchronized(hits) { hits.filter { it.timeNs >= sinceNs } }

    @SuppressLint("MissingPermission") // The activity checks RECORD_AUDIO first.
    fun start() {
        val minBytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record =
            AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBytes, RATE),
            )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }
        running = true
        worker = thread(name = "swingspike-audio") { listen(record) }
    }

    fun stop() {
        running = false
        worker?.join(JOIN_MS)
        worker = null
    }

    private fun listen(record: AudioRecord) {
        val window = ShortArray(RATE * WINDOW_MS / MS_PER_S)
        val stamp = AudioTimestamp()
        var framesRead = 0L
        var floor = INITIAL_FLOOR
        var lastHitNs = 0L
        record.startRecording()
        while (running) {
            val count = record.read(window, 0, window.size)
            if (count <= 0) continue
            val peak = (0 until count).maxOf { abs(window[it].toInt()) } / FULL_SCALE
            val timed = record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            val timeNs =
                if (timed) stamp.nanoTime + (framesRead - stamp.framePosition) * NS_PER_S / RATE else System.nanoTime()
            framesRead += count
            if (peak > MIN_PEAK && peak > floor * FLOOR_RATIO && timeNs - lastHitNs > REARM_NS) {
                lastHitNs = timeNs
                synchronized(hits) {
                    hits.addLast(Transient(timeNs, peak))
                    while (hits.size > MAX_HITS) hits.removeFirst()
                }
            }
            floor = floor * FLOOR_DECAY + peak * (1 - FLOOR_DECAY)
        }
        record.stop()
        record.release()
    }

    private companion object {
        const val RATE = 48_000
        const val WINDOW_MS = 2
        const val MS_PER_S = 1000
        const val NS_PER_S = 1_000_000_000L
        const val FULL_SCALE = 32_768f
        const val INITIAL_FLOOR = 0.01f
        const val MIN_PEAK = 0.15f
        const val FLOOR_RATIO = 8f
        const val FLOOR_DECAY = 0.995f
        const val REARM_NS = 50_000_000L
        const val MAX_HITS = 100
        const val JOIN_MS = 200L
    }
}
