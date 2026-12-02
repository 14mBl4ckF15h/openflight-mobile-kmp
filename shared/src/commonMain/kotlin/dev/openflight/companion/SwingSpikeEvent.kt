// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion

import com.rickclephas.kmp.nativecoroutines.NativeCoroutinesIgnore
import dev.openflight.companion.core.data.PiSessionRepository
import dev.openflight.companion.core.data.ShotRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Swing camera Phase 0 spike (throwaway): one event from the Pi, tagged with where it came from, so
 * the spike can log when each arrives on the phone.
 *
 * @property kind `shot`, `shot_update` (Socket.IO), `processing` or `latest` (the SSE/BLE stream).
 * @property timestamp the Pi's shot timestamp; empty for `processing`.
 */
data class SwingSpikeEvent(
    val kind: String,
    val timestamp: String,
    val detail: String,
) {
    /** A shot the spike cuts a clip for; the same [timestamp] can arrive from both streams. */
    val isShot: Boolean get() = kind == "shot" || kind == "latest"
}

/** Swing camera Phase 0 spike (throwaway): every shot-related event, as it arrives. Swift uses `SwingSpikeBridge`. */
@NativeCoroutinesIgnore
fun swingSpikeEvents(
    shots: ShotRepository,
    pi: PiSessionRepository,
): Flow<SwingSpikeEvent> =
    merge(
        pi.liveShots.map { live ->
            SwingSpikeEvent(
                kind = if (live.isUpdate) "shot_update" else "shot",
                timestamp = live.detail.timestamp,
                detail = "ball_mph=${live.detail.ballSpeedMph} provisional=${live.provisional}",
            )
        },
        // The first value is whatever was there before the spike opened, not a new shot.
        shots.latestShot.drop(1).filterNotNull().map { shot ->
            SwingSpikeEvent("latest", shot.timestamp, "ball_mph=${shot.ballSpeedMph} final=${shot.final}")
        },
        pi.shotProcessing
            .drop(1)
            .filterNotNull()
            .map { SwingSpikeEvent("processing", "", it.name) },
    )
