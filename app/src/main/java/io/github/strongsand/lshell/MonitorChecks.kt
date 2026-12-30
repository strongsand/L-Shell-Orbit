package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * Hands the newest snapshot to [check] at most once per interval. A snapshot that arrives early
 * waits for its turn instead of being dropped: repeated offline snapshots are equal, so StateFlow
 * would never deliver the loss again. [elapsed] is monotonic; wall-clock changes cannot pause alerts.
 */
internal suspend fun Flow<DishySnapshot>.collectMonitorChecks(
    intervalMs: () -> Long, elapsed: () -> Long, check: (DishySnapshot) -> Unit
) {
    var nextCheckAt: Long? = null
    collectLatest { snapshot ->
        // The repository's placeholder is not an answer from the dish.
        if (snapshot.timestamp == 0L || !snapshot.isOnline && !snapshot.isFromCache &&
            snapshot.state == DishState.UNKNOWN) return@collectLatest
        nextCheckAt?.let { at -> (at - elapsed()).takeIf { it > 0L }?.let { delay(it) } }
        nextCheckAt = elapsed() + intervalMs()
        check(snapshot)
    }
}

internal enum class MonitorCommand { RUN, KEEP_RUNNING, TEST_AND_STOP, STOP }

internal object MonitorCommandPolicy {
    /** A disabled monitor still answers an explicit notification test, then stops. */
    fun decide(action: String?, enabled: Boolean, running: Boolean): MonitorCommand = when {
        action == DishyMonitorService.ACTION_STOP -> MonitorCommand.STOP
        !enabled -> if (action == DishyMonitorService.ACTION_TEST) MonitorCommand.TEST_AND_STOP else MonitorCommand.STOP
        running && (action == DishyMonitorService.ACTION_TEST || action == DishyMonitorService.ACTION_RESUME) ->
            MonitorCommand.KEEP_RUNNING
        else -> MonitorCommand.RUN
    }

    /** Only these broadcasts may start a foreground service from the background. */
    fun resumesAfter(action: String?): Boolean =
        action == "android.intent.action.BOOT_COMPLETED" || action == "android.intent.action.MY_PACKAGE_REPLACED"
}
