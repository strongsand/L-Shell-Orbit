package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.runtimeStatusOrNull
import io.github.strongsand.lshell.beaconhost.BackgroundConditions
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostTimeState
import java.text.NumberFormat
import java.util.Locale

/** Pure presentation rules of the Beacon module; no Android, repository or engine access. */
internal enum class BeaconRole { CLIENT, HOST }
internal enum class BeaconLanding { LOADING, CHOICE, CLIENT, HOST }

/** An explicit choice wins; otherwise the role already in use opens directly. */
internal fun beaconLanding(
    selected: BeaconRole?,
    hasBeacon: Boolean,
    hostActive: Boolean,
    hostChecked: Boolean,
    clientBusy: Boolean = false,
): BeaconLanding = when {
    selected == BeaconRole.CLIENT -> BeaconLanding.CLIENT
    selected == BeaconRole.HOST -> BeaconLanding.HOST
    hasBeacon -> BeaconLanding.CLIENT
    hostActive -> BeaconLanding.HOST
    clientBusy -> BeaconLanding.CLIENT
    !hostChecked -> BeaconLanding.LOADING
    else -> BeaconLanding.CHOICE
}

/** Declared from most to least severe: the order is the priority. */
internal enum class BeaconWarningKind(val tone: HealthTone) {
    STORAGE_ERROR(HealthTone.DANGER),
    START_REFUSED(HealthTone.DANGER),
    OFFLINE(HealthTone.DANGER),
    CONNECTION_ERROR(HealthTone.DANGER),
    PAIRING_RENEWED(HealthTone.DANGER),
    DISH_UNREACHABLE(HealthTone.CAUTION),
    STORAGE_LOW(HealthTone.CAUTION),
    CLOCK(HealthTone.CAUTION),
    SYNC_FAILED(HealthTone.CAUTION),
    NOTIFICATIONS(HealthTone.CAUTION),
    NETWORK(HealthTone.CAUTION),
    BATTERY(HealthTone.CAUTION),
    NO_ANTENNA(HealthTone.CAUTION),
}

/** Its stored readings name no dish, the user has not linked it, and there is a dish to link it to. */
internal fun beaconNeedsAntenna(beaconId: String?, antennas: AntennaState): Boolean =
    beaconId != null && beaconId !in antennas.beaconLinks &&
        beaconId in antennas.legacy?.beaconIds.orEmpty() && antennas.profiles.isNotEmpty()

internal fun beaconClientWarnings(
    state: BeaconState,
    antennas: AntennaState = AntennaState(),
): List<BeaconWarningKind> = buildSet {
    if (beaconNeedsAntenna(state.beaconDeviceOrNull()?.id, antennas)) add(BeaconWarningKind.NO_ANTENNA)
    when (state) {
        is BeaconState.BeaconOffline -> add(BeaconWarningKind.OFFLINE)
        is BeaconState.Error -> add(when (state.code) {
            BeaconErrorCode.DISCOVERY_FAILED -> BeaconWarningKind.OFFLINE
            BeaconErrorCode.HISTORY_TIME_UNAVAILABLE -> BeaconWarningKind.CLOCK
            BeaconErrorCode.SYNC_FAILED -> BeaconWarningKind.SYNC_FAILED
            else -> BeaconWarningKind.CONNECTION_ERROR
        })
        else -> state.runtimeStatusOrNull()?.let { status ->
            if (!status.storageHealthy) add(BeaconWarningKind.STORAGE_ERROR)
            else if (state is BeaconState.StorageWarning) add(BeaconWarningKind.STORAGE_LOW)
            if (status.dishyAvailable == false) add(BeaconWarningKind.DISH_UNREACHABLE)
        }
    }
}.sorted()

internal fun beaconHostWarnings(
    state: BeaconUiState,
    conditions: BackgroundConditions,
    charging: Boolean,
): List<BeaconWarningKind> = buildSet {
    // These are never silent, even with the mode off.
    if (state.storageError) add(BeaconWarningKind.STORAGE_ERROR)
    if (state.stats.startIssue != 0) add(BeaconWarningKind.START_REFUSED)
    if (state.tokenInvalidated) add(BeaconWarningKind.PAIRING_RENEWED)
    if (state.stats.enabled || state.serviceActive) {
        if (!state.storageError && state.stats.storageWarning) add(BeaconWarningKind.STORAGE_LOW)
        if (state.serviceActive && state.reachable == false) add(BeaconWarningKind.DISH_UNREACHABLE)
        if (hostClockNeedsAttention(state)) add(BeaconWarningKind.CLOCK)
        if (!conditions.notifications) add(BeaconWarningKind.NOTIFICATIONS)
        if (state.serviceActive && state.lanError) add(BeaconWarningKind.NETWORK)
        // Android lifts its battery limits while charging, except an explicit background restriction.
        if (conditions.restricted || (!charging && (conditions.optimized || conditions.powerSave)))
            add(BeaconWarningKind.BATTERY)
    }
}.sorted()

/** While the clock is being confirmed, untimed readings are expected and may still be recovered. */
internal fun hostClockNeedsAttention(state: BeaconUiState): Boolean = when (state.stats.timeState) {
    HostTimeState.WAITING -> false
    HostTimeState.VERIFIED -> state.stats.invalidTimes > 0L
    HostTimeState.CLOCK_CHANGED, HostTimeState.BOOT_UNAVAILABLE -> hostStatsLoaded(state)
}

/** A card is only green when nothing is wrong. */
internal fun beaconStatusTone(base: HealthTone, warnings: List<BeaconWarningKind>): HealthTone {
    val worst = warnings.firstOrNull()?.tone ?: return base
    return if (base == HealthTone.DANGER) base else worst
}

internal enum class BeaconAgeUnit { NOW, MINUTES, HOURS, DAYS }
internal data class BeaconAge(val unit: BeaconAgeUnit, val value: Int = 0)

/** Null when the time is absent or lies in the future beyond ordinary clock skew. */
internal fun beaconAge(timestamp: Long?, now: Long): BeaconAge? {
    if (timestamp == null || timestamp <= 0L) return null
    val minutes = (now - timestamp).also { if (it < -60_000L) return null } / 60_000L
    return when {
        minutes < 1L -> BeaconAge(BeaconAgeUnit.NOW)
        minutes < 60L -> BeaconAge(BeaconAgeUnit.MINUTES, minutes.toInt())
        minutes < 1_440L -> BeaconAge(BeaconAgeUnit.HOURS, (minutes / 60L).toInt())
        else -> BeaconAge(BeaconAgeUnit.DAYS, (minutes / 1_440L).toInt())
    }
}

/** Decimal units, as in Android's own storage settings. Absent stays absent; measured zero stays zero. */
internal fun formatBeaconBytes(bytes: Long?, locale: Locale): String? {
    if (bytes == null || bytes < 0L) return null
    val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
    return when {
        bytes in 1L until 50_000L -> "< ${number.format(0.1)} MB"
        bytes < 999_950_000L -> "${number.format(bytes / 1_000_000.0)} MB"
        else -> "${number.format(bytes / 1_000_000_000.0)} GB"
    }
}

/** [event] is the most recent occurrence of the run. */
internal data class BeaconEventGroup(val event: BeaconUiEvent, val times: Int)

/** Merges only neighbours that would read the same, keeping the received order. */
internal fun groupBeaconEvents(events: List<BeaconUiEvent>): List<BeaconEventGroup> =
    events.fold(emptyList()) { groups, event ->
        val last = groups.lastOrNull()
        if (last != null && last.event.kind == event.kind && last.event.count == event.count)
            groups.dropLast(1) + BeaconEventGroup(event, last.times + 1)
        else groups + BeaconEventGroup(event, 1)
    }

/** A null [value] is unknown. [private] rows are shown on screen but never copied. */
internal data class BeaconTechRow(
    val label: String,
    val value: String?,
    val private: Boolean = false,
    val copyable: Boolean = false,
)
internal data class BeaconTechGroup(val title: String, val rows: List<BeaconTechRow>)

// Masks the rest of the line: "Authorization: Bearer x" has more than one word after the name.
private val namedSecret = Regex("(?i)(token|secret|nonce|hmac|password|senha|api[_-]?key|key|authorization|bearer)(\\s*[:=]\\s*|\\s+)[^\\n]+")
private val longSecret = Regex("[A-Za-z0-9+/_=-]{20,}")

/** Second barrier only: rows that may carry credentials must already be [BeaconTechRow.private]. */
internal fun redactBeaconSecrets(text: String): String =
    text.replace(namedSecret, "$1: [***]").replace(longSecret, "[***]")

internal fun beaconDiagnosticText(header: String, groups: List<BeaconTechGroup>, missing: String): String =
    (listOf(header) + groups.mapNotNull { group ->
        group.rows.filterNot { it.private }.takeIf { it.isNotEmpty() }?.joinToString("\n", "${group.title}\n") {
            "- ${it.label}: ${it.value?.let(::redactBeaconSecrets) ?: missing}"
        }
    }).joinToString("\n\n")
