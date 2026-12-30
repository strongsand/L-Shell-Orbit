package io.github.strongsand.lshell

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.BeaconUiEventKind
import io.github.strongsand.lshell.beacon.runtimeStatusOrNull

internal enum class BeaconSyncPillState { SYNCING, SYNCED, ERROR }

/** Presentation from existing evidence only; a page ACK timestamp is not sync completion. */
internal fun beaconSyncPillState(state: BeaconState, events: List<BeaconUiEvent>): BeaconSyncPillState? {
    if (state is BeaconState.Syncing) return BeaconSyncPillState.SYNCING
    if (state is BeaconState.Error && state.code in setOf(BeaconErrorCode.SYNC_FAILED,
            BeaconErrorCode.HISTORY_TIME_UNAVAILABLE)) return BeaconSyncPillState.ERROR
    val runtime = state.runtimeStatusOrNull() ?: return null
    if ((runtime.pendingRecords ?: 0L) > 0L) return null
    val outcome = events.lastOrNull { it.kind == BeaconUiEventKind.SYNC_COMPLETE || it.kind == BeaconUiEventKind.ERROR }
    return BeaconSyncPillState.SYNCED.takeIf { outcome?.kind == BeaconUiEventKind.SYNC_COMPLETE }
}

/** Spoken state of the sync button; null while it is simply available. */
@Composable
internal fun beaconSyncSpokenState(state: BeaconState, completed: Boolean): String? = when {
    state is BeaconState.Syncing -> stringResource(R.string.beacon_pill_syncing)
    state is BeaconState.Error -> stringResource(R.string.beacon_pill_sync_error)
    completed -> stringResource(R.string.beacon_pill_synced_accessible)
    else -> null
}
