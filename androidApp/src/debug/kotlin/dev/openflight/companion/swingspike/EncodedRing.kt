// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion.swingspike

/** One encoded frame. Plain class: the bytes are owned by the ring and never compared. */
class EncodedSample(
    val ptsUs: Long,
    val key: Boolean,
    val bytes: ByteArray,
)

/** Swing camera Phase 0 spike: encoded video only, trimmed from the front to [durationUs]. Thread-safe. */
class EncodedRing(
    private val durationUs: Long,
) {
    private val samples = ArrayDeque<EncodedSample>()
    private var byteCount = 0L

    @Synchronized
    fun append(sample: EncodedSample) {
        samples.addLast(sample)
        byteCount += sample.bytes.size
        while (sample.ptsUs - samples.first().ptsUs > durationUs) {
            byteCount -= samples.removeFirst().bytes.size
        }
    }

    @Synchronized
    fun bytes(): Long = byteCount

    /** The samples from the last key frame at or before [fromUs] up to [toUs]. */
    @Synchronized
    fun clip(
        fromUs: Long,
        toUs: Long,
    ): List<EncodedSample> {
        val before = samples.indexOfLast { it.key && it.ptsUs <= fromUs }
        val start = if (before >= 0) before else samples.indexOfFirst { it.key }
        if (start < 0) return emptyList()
        return samples.drop(start).filter { it.ptsUs <= toUs }
    }
}
