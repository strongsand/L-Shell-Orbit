package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import java.util.UUID

internal data class HostClockObservation(val wall: Long, val elapsed: Long, val bootCount: Int?,
    val identity: BootIdentity = BootIdentity.count(bootCount))
internal data class HostBootState(val generation: String?, val bootCount: Int?, val lastWall: Long?, val lastElapsed: Long?,
    val identity: BootIdentity = BootIdentity.count(bootCount))
internal data class HostTimeAnchor(val generation: String, val wall: Long, val elapsed: Long)
enum class HostTimeState { WAITING, VERIFIED, CLOCK_CHANGED, BOOT_UNAVAILABLE }

/** Android-only policy. No wall time, timezone or Dishy counter is a boot identity. */
internal object HostTimePolicy {
    const val MAX_ELAPSED = 3_155_760_000_000L // Guard corrupted arithmetic; not a guessed timestamp.
    const val MAX_SKEW = 120_000L
    fun elapsed(value: Long) = value in 0..MAX_ELAPSED
    fun generation(old: HostBootState?, capture: HostClockObservation, create: () -> String = { UUID.randomUUID().toString() }): String? {
        if (!capture.identity.verified || !elapsed(capture.elapsed)) return null
        return old?.generation?.takeIf { it.isNotBlank() && old.identity == capture.identity &&
            old.lastElapsed != null && capture.elapsed >= old.lastElapsed } ?: create()
    }
    fun firstAnchor(generation: String, old: HostBootState?, capture: HostClockObservation): HostTimeAnchor? {
        if (!capture.identity.verified || old?.identity != capture.identity ||
            old.generation != generation || old.lastWall == null || old.lastElapsed == null ||
            !BeaconProtocol.absoluteTime(old.lastWall) || !BeaconProtocol.absoluteTime(capture.wall) ||
            !elapsed(old.lastElapsed) || !elapsed(capture.elapsed) || capture.elapsed <= old.lastElapsed) return null
        val predicted = add(old.lastWall, capture.elapsed - old.lastElapsed) ?: return null
        if (difference(capture.wall, predicted) > MAX_SKEW) return null
        return HostTimeAnchor(generation, capture.wall, capture.elapsed)
    }
    fun resolve(anchor: HostTimeAnchor?, generation: String?, sampleElapsed: Long?): Long? {
        if (anchor == null || generation == null || anchor.generation != generation ||
            sampleElapsed == null || !elapsed(sampleElapsed) || !elapsed(anchor.elapsed) ||
            !BeaconProtocol.absoluteTime(anchor.wall)) return null
        return add(anchor.wall, sampleElapsed - anchor.elapsed)?.takeIf(BeaconProtocol::absoluteTime)
    }
    fun changed(anchor: HostTimeAnchor, capture: HostClockObservation): Boolean {
        val predicted = resolve(anchor, anchor.generation, capture.elapsed) ?: return true
        return !BeaconProtocol.absoluteTime(capture.wall) || difference(capture.wall, predicted) > MAX_SKEW
    }
    /** Keep the known ring age: every row must not collapse to the RPC completion time. */
    fun sampleElapsed(captureElapsed: Long, age: Long): Long? =
        if (elapsed(captureElapsed) && age in 0..3_600_000L && age <= captureElapsed) captureElapsed - age else null
    /** Reject ring samples born permanently unrecoverable (pre-boot or outside an unverified process). */
    fun canPersist(capture: HostClockObservation, time: HostCaptureTime, age: Long?): Boolean {
        if (age == null) return false
        val point = sampleElapsed(capture.elapsed, age) ?: return false
        if (!capture.identity.verified) {
            val direct = time.direct ?: return false
            return direct.stable && point >= direct.processStarted && BeaconProtocol.absoluteTime(capture.wall)
        }
        return time.generation != null
    }
    fun legacyAge(capturedWall: Long, sampleWall: Long): Long? =
        subtract(capturedWall, sampleWall)?.takeIf { it in 0..3_600_000L }
    private fun difference(a: Long, b: Long): Long = subtract(a, b)?.let {
        if (it == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(it)
    } ?: Long.MAX_VALUE
    private fun add(a: Long, b: Long) = try { Math.addExact(a, b) } catch (_: ArithmeticException) { null }
    private fun subtract(a: Long, b: Long) = try { Math.subtractExact(a, b) } catch (_: ArithmeticException) { null }
}

internal data class HostDirectTime(val processStarted: Long, val stable: Boolean)

/** Current observations only. Never persisted/reloaded as an anchor and never repairs earlier rows. */
internal class HostDirectClock(private val processStarted: Long) {
    private var previous: HostClockObservation? = null
    fun observe(capture: HostClockObservation): HostDirectTime {
        val old = previous
        previous = capture
        val stable = old != null && BeaconProtocol.absoluteTime(old.wall) && BeaconProtocol.absoluteTime(capture.wall) &&
            HostTimePolicy.elapsed(old.elapsed) && HostTimePolicy.elapsed(capture.elapsed) &&
            old.elapsed >= processStarted && capture.elapsed > old.elapsed &&
            kotlin.math.abs((capture.wall - old.wall) - (capture.elapsed - old.elapsed)) <= HostTimePolicy.MAX_SKEW
        return HostDirectTime(processStarted, stable)
    }

    companion object {
        fun timestamp(proof: HostDirectTime?, capture: HostClockObservation, age: Long): Long? {
            if (capture.identity.verified || capture.identity.source != BootIdentitySource.PERSISTED_BOOT_GENERATION ||
                proof?.stable != true || !BeaconProtocol.absoluteTime(capture.wall)) return null
            val point = HostTimePolicy.sampleElapsed(capture.elapsed, age) ?: return null
            // A ring point before this continuously running process has no continuity proof here.
            if (point < proof.processStarted) return null
            return (capture.wall - age).takeIf(BeaconProtocol::absoluteTime)
        }
    }
}
