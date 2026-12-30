package io.github.strongsand.lshell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

/** Optional correlation evidence for the current or most recent recording in this app process. */
internal object TrafficDeviceObservations {
    private const val maximumWindows = 240
    private val observations = MutableStateFlow<TrafficDeviceEvidence?>(null)
    val evidence = observations.asStateFlow()

    fun begin(session: TrafficSession) {
        if (!session.identifyDevices) observations.value = null
        else if (observations.value?.sessionId != session.id) observations.value = TrafficDeviceEvidence(session.id)
    }

    suspend fun collect(sessionId: String) {
        var previous: TrafficRouterReading? = null
        while (currentCoroutineContext().isActive && observations.value?.sessionId == sessionId) {
            val latest = try { RouterTelemetryRuntime.shared.readClientCounters().getOrNull() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            val before = previous
            if (before != null && latest != null) TrafficBurstAttribution.compare(before, latest)?.let { window ->
                observations.update { current ->
                    current?.takeIf { it.sessionId == sessionId }?.let {
                        it.copy(windows = (it.windows + window).takeLast(maximumWindows))
                    } ?: current
                }
            }
            previous = latest
            delay(if (latest == null) 15_000L else 4_000L)
        }
    }
}
