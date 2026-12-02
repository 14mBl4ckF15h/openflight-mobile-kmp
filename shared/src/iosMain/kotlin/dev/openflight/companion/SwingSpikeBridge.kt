// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.openflight.companion

import dev.openflight.companion.core.data.PiSessionRepository
import dev.openflight.companion.core.data.ShotRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/** Swing camera Phase 0 spike (throwaway): [swingSpikeEvents] as a main-thread callback for Swift. */
class SwingSpikeBridge : KoinComponent {
    private var scope: CoroutineScope? = null

    fun start(onEvent: (SwingSpikeEvent) -> Unit) {
        stop()
        val started = MainScope()
        scope = started
        swingSpikeEvents(get<ShotRepository>(), get<PiSessionRepository>()).onEach { onEvent(it) }.launchIn(started)
    }

    fun stop() {
        scope?.cancel()
        scope = null
    }
}
