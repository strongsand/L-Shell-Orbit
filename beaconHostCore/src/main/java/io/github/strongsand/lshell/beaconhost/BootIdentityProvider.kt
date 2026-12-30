package io.github.strongsand.lshell.beaconhost

import java.security.MessageDigest
import java.util.Locale

internal enum class BootIdentitySource { BOOT_COUNT, KERNEL_BOOT_ID, PERSISTED_BOOT_GENERATION, UNVERIFIED }
internal enum class BootIdentityConfidence { STRONG, PROCESS_BOUND, UNVERIFIED }

/** Internal evidence only: never advertised, logged, or used as a device identifier. */
internal data class BootIdentity(val value: String?, val source: BootIdentitySource,
    val confidence: BootIdentityConfidence) {
    val verified get() = !value.isNullOrBlank() && confidence != BootIdentityConfidence.UNVERIFIED
    companion object {
        val UNVERIFIED = BootIdentity(null, BootIdentitySource.UNVERIFIED, BootIdentityConfidence.UNVERIFIED)
        fun count(count: Int?) = count?.takeIf { it >= 0 }?.let {
            BootIdentity("count:$it", BootIdentitySource.BOOT_COUNT, BootIdentityConfidence.STRONG)
        } ?: UNVERIFIED
    }
}

internal data class PersistedBootGeneration(val generation: Long, val lastElapsed: Long?)

/** Injected I/O keeps policy tests independent of the host computer's /proc and Android SDK. */
internal class BootIdentityProvider(private val api: Int, private val readCount: () -> Int?,
    private val readKernelId: () -> String?,
    private val persistFallback: (elapsed: Long, bootCompleted: Boolean) -> PersistedBootGeneration) {
    // A broadcast proves this process witnessed a boot. This proof is intentionally not persisted.
    private var witnessedGeneration: Long? = null

    @Synchronized fun bootCompleted(elapsed: Long) {
        if (api >= 24 || !HostTimePolicy.elapsed(elapsed)) return
        witnessedGeneration = persistFallback(elapsed, true).generation
    }

    @Synchronized fun identity(elapsed: Long): BootIdentity {
        if (!HostTimePolicy.elapsed(elapsed)) return BootIdentity.UNVERIFIED
        if (api >= 24) return BootIdentity.count(runCatching(readCount).getOrNull())
        if (api < 21) return BootIdentity.UNVERIFIED
        kernel(runCatching(readKernelId).getOrNull())?.let { return it }
        val persisted = persistFallback(elapsed, false)
        return if (witnessedGeneration != null && witnessedGeneration == persisted.generation) {
            BootIdentity("event:${persisted.generation}", BootIdentitySource.PERSISTED_BOOT_GENERATION,
                BootIdentityConfidence.PROCESS_BOUND)
        } else BootIdentity(null, BootIdentitySource.PERSISTED_BOOT_GENERATION, BootIdentityConfidence.UNVERIFIED)
    }

    companion object {
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        fun kernel(raw: String?): BootIdentity? {
            if (raw == null || raw.length > 64) return null
            val text = raw.trim().lowercase(Locale.ROOT)
            if (!uuid.matches(text) || text == "00000000-0000-0000-0000-000000000000") return null
            val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.US_ASCII))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return BootIdentity("kernel:$hash", BootIdentitySource.KERNEL_BOOT_ID, BootIdentityConfidence.STRONG)
        }

        /** Elapsed regression proves discontinuity; a larger value never proves continuity. */
        fun fallback(old: PersistedBootGeneration, elapsed: Long, bootCompleted: Boolean): PersistedBootGeneration {
            require(HostTimePolicy.elapsed(elapsed))
            val rotate = bootCompleted || (old.lastElapsed != null && elapsed < old.lastElapsed)
            check(!rotate || old.generation < Long.MAX_VALUE) { "Boot generation exhausted" }
            return PersistedBootGeneration(if (rotate) old.generation + 1 else old.generation, elapsed)
        }
    }
}
