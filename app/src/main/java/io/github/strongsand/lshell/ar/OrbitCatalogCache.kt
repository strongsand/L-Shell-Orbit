package io.github.strongsand.lshell.ar

import java.io.File

internal data class OrbitCatalog(val feed: String, val raw: String)

/**
 * The last downloaded satellite catalog. The feed is the first line of the same file, and a new
 * catalog replaces the old one by rename, so neither a partial file nor a wrong feed can be read.
 */
internal class OrbitCatalogCache(private val directory: File) {
    private val file = File(directory, "starlink_catalog.txt")

    /** A date in the future (clock moved back) proves nothing about age. */
    fun isFresh(now: Long, maxAgeMs: Long): Boolean =
        file.exists() && now - file.lastModified() in 0L until maxAgeMs

    fun read(): OrbitCatalog? = runCatching {
        if (file.exists()) file.bufferedReader().use { reader ->
            val feed = reader.readLine()?.takeIf { it in FEEDS } ?: return null
            OrbitCatalog(feed, reader.readText())
        } else legacy()
    }.getOrNull()

    /** Throws and keeps the previous catalog when the new one cannot be stored completely. */
    fun write(catalog: OrbitCatalog) {
        val pending = File(directory, "${file.name}.tmp")
        try {
            pending.outputStream().use { stream ->
                stream.bufferedWriter().apply {
                    write(catalog.feed); write("\n"); write(catalog.raw); flush()
                }
                stream.fd.sync()
            }
            check(pending.renameTo(file)) { "Cannot replace the satellite catalog." }
        } finally { pending.delete() }
        LEGACY_FILES.forEach { File(directory, it).delete() }
    }

    /** Files from previous versions, until the first download with this one. */
    private fun legacy(): OrbitCatalog? {
        val omm = File(directory, LEGACY_FILES[0])
        if (omm.exists()) return OrbitCatalog(runCatching { File(directory, LEGACY_FILES[1]).readText().trim() }.getOrNull()
            ?.takeIf { it in FEEDS } ?: FEEDS.first(), omm.readText())
        val tle = File(directory, LEGACY_FILES[2])
        return if (tle.exists()) OrbitCatalog(FEEDS.first(), tle.readText()) else null
    }

    private companion object {
        val FEEDS = listOf("celestrak_starlink", "celestrak_starlink_supgp")
        val LEGACY_FILES = listOf("starlink_omm.json", "starlink_omm_source.txt", "starlink_supplemental_tle.txt")
    }
}

/** Same age limit as the satellite candidates: an older orbit no longer tells where the satellite is. */
internal fun usableOrbits(orbits: List<TLE>, now: Long): List<TLE> =
    orbits.filter { ArLinkCandidatePolicy.usableEpoch(it.epochTimeMs, now) }
