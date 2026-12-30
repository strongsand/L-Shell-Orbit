package io.github.strongsand.lshell.beaconhost

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.FileInputStream

internal object AndroidBootIdentity {
    fun provider(context: Context, fallback: (Long, Boolean) -> PersistedBootGeneration) =
        BootIdentityProvider(Build.VERSION.SDK_INT, {
            // The provider never invokes this on API 21-23. No hidden settings fallback.
            if (Build.VERSION.SDK_INT >= 24) Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
            else null
        }, ::readKernelId, fallback)

    /** Optional, read-only and bounded. Permission/OEM failures become UNVERIFIED in the provider. */
    private fun readKernelId(): String? = FileInputStream("/proc/sys/kernel/random/boot_id")
        .reader(Charsets.US_ASCII).use { input ->
            val chars = CharArray(65)
            var count = 0
            while (count < chars.size) {
                val read = input.read(chars, count, chars.size - count)
                if (read < 0) return@use String(chars, 0, count)
                if (read == 0) return@use null
                count += read
            }
            null
        }
}
