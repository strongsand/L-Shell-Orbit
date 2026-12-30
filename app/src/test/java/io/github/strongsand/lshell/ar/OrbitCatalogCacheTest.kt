package io.github.strongsand.lshell.ar

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OrbitCatalogCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Test fun `a catalog replaces the previous one with its own feed`() {
        val cache = OrbitCatalogCache(folder.root)
        assertNull(cache.read())
        cache.write(OrbitCatalog("celestrak_starlink", "[1]"))
        cache.write(OrbitCatalog("celestrak_starlink_supgp", "[2]\nsecond line"))
        assertEquals(OrbitCatalog("celestrak_starlink_supgp", "[2]\nsecond line"), cache.read())
        assertEquals(listOf("starlink_catalog.txt"), folder.root.list()!!.toList())
    }

    @Test fun `a write that fails keeps the previous catalog`() {
        val cache = OrbitCatalogCache(folder.root)
        cache.write(OrbitCatalog("celestrak_starlink", "good"))
        // The temporary name is taken by a folder with content, so nothing can be written.
        val blocked = File(folder.root, "starlink_catalog.txt.tmp").apply { mkdir() }
        File(blocked, "x").writeText("x")
        assertThrows(Exception::class.java) { cache.write(OrbitCatalog("celestrak_starlink_supgp", "new")) }
        assertEquals(OrbitCatalog("celestrak_starlink", "good"), cache.read())
    }

    @Test fun `an interrupted download is never read as the catalog`() {
        val cache = OrbitCatalogCache(folder.root)
        cache.write(OrbitCatalog("celestrak_starlink", "good"))
        File(folder.root, "starlink_catalog.txt.tmp").writeText("celestrak_starlink_supgp\n[{\"OBJ")
        assertEquals("good", cache.read()!!.raw)
    }

    @Test fun `files of the previous version still serve until the first download`() {
        File(folder.root, "starlink_omm.json").writeText("[old]")
        File(folder.root, "starlink_omm_source.txt").writeText("celestrak_starlink_supgp")
        val cache = OrbitCatalogCache(folder.root)
        assertEquals(OrbitCatalog("celestrak_starlink_supgp", "[old]"), cache.read())
        assertFalse(cache.isFresh(System.currentTimeMillis(), day))
        cache.write(OrbitCatalog("celestrak_starlink", "[new]"))
        assertEquals("[new]", cache.read()!!.raw)
        assertFalse(File(folder.root, "starlink_omm.json").exists())
    }

    @Test fun `freshness has a limit and does not trust a future date`() {
        val cache = OrbitCatalogCache(folder.root)
        cache.write(OrbitCatalog("celestrak_starlink", "x"))
        val written = File(folder.root, "starlink_catalog.txt").lastModified()
        assertTrue(cache.isFresh(written + 1_000L, 6 * 3_600_000L))
        assertFalse(cache.isFresh(written + 6 * 3_600_000L, 6 * 3_600_000L))
        assertFalse(cache.isFresh(written - 1_000L, 6 * 3_600_000L))
    }

    @Test fun `saved orbits older than seven days are not drawn`() {
        fun orbit(name: String, epoch: Long) = TLE(name, "", "", 0.0, 0.0, 0.0, 0.0, 15.0, epoch)
        val orbits = listOf(orbit("recent", now - day), orbit("limit", now - 7 * day),
            orbit("old", now - 7 * day - 1), orbit("undated", 0L), orbit("future", now + day))
        assertEquals(listOf("recent", "limit"), usableOrbits(orbits, now).map { it.name })
    }
}
