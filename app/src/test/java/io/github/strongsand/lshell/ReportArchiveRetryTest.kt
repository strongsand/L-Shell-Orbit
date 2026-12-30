package io.github.strongsand.lshell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class ReportArchiveRetryTest {
    @Test fun `a folder that is away for a while is tried again, but not forever`() {
        // Storage providers report a removed card or a failed write with any of these.
        listOf(FileNotFoundException(), IllegalStateException("Archive folder unavailable."), IllegalArgumentException()).forEach {
            assertTrue(archiveMayRetry(it, 0))
            assertTrue(archiveMayRetry(it, 3))
            assertFalse(archiveMayRetry(it, 4))
        }
    }

    @Test fun `what only the user can fix fails at once`() {
        assertFalse(archiveMayRetry(ArchiveBlockedException("Archive permission was revoked."), 0))
        assertFalse(archiveMayRetry(SecurityException(), 0))
    }
}
