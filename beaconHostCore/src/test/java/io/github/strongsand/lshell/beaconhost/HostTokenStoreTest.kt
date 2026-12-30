package io.github.strongsand.lshell.beaconhost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTokenStoreTest {

    private class FakeStorage : TokenBlobStorage {
        var blob: EncryptedBlob? = null
        var partialCorrupt: Boolean = false
        var clearedCount = 0

        override fun read(): EncryptedBlob? = blob
        override fun hasAnyData(): Boolean = blob != null || partialCorrupt
        override fun write(blob: EncryptedBlob): Boolean {
            this.blob = blob
            this.partialCorrupt = false
            return true
        }

        override fun clear() {
            clearedCount++
            blob = null
            partialCorrupt = false
        }
    }

    private class FakeCipher : TokenCipher {
        var failDecrypt = false
        val nextErrors = ArrayDeque<Exception>()
        var failNextEncrypt = false
        var resetCount = 0
        private var keyVersion: Byte = 1

        override fun encrypt(plaintext: ByteArray): EncryptedBlob {
            if (failNextEncrypt) {
                failNextEncrypt = false
                throw IllegalStateException("Keystore key invalidated")
            }
            val iv = byteArrayOf(keyVersion, 2, 3, 4)
            val ct = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor keyVersion.toInt()).toByte() }
            return EncryptedBlob(iv, ct)
        }

        override fun decrypt(blob: EncryptedBlob): ByteArray {
            nextErrors.removeFirstOrNull()?.let { throw it }
            if (failDecrypt || blob.iv.isEmpty() || blob.iv[0] != keyVersion) {
                throw javax.crypto.AEADBadTagException("GCM tag mismatch")
            }
            return ByteArray(blob.ciphertext.size) { i -> (blob.ciphertext[i].toInt() xor keyVersion.toInt()).toByte() }
        }

        override fun resetKey() {
            resetCount++
            keyVersion = (keyVersion + 1).toByte()
        }
    }

    @Test
    fun firstRunGeneratesAndPersistsValidTokenWithoutErrorFlag() {
        val storage = FakeStorage()
        val cipher = FakeCipher()
        val store = EncryptedHostTokenStore(storage, cipher)

        val first = store.loadOrCreate()
        assertTrue(EncryptedHostTokenStore.isValidManagementToken(first.token))
        assertFalse(first.regeneratedAfterError)
        assertEquals(0, cipher.resetCount)

        val second = store.loadOrCreate()
        assertEquals(first.token, second.token)
        assertFalse(second.regeneratedAfterError)
    }

    @Test
    fun decryptFailureResetsKeyRegeneratesTokenAndFlagsErrorVisibly() {
        val storage = FakeStorage()
        val cipher = FakeCipher()
        val store = EncryptedHostTokenStore(storage, cipher)

        val original = store.loadOrCreate()
        assertFalse(original.regeneratedAfterError)

        // Simulate Keystore wipe / AEADBadTagException on decrypt.
        cipher.failDecrypt = true
        val recovered = store.loadOrCreate()
        assertTrue(recovered.regeneratedAfterError)
        assertNotEquals(original.token, recovered.token)
        assertTrue(EncryptedHostTokenStore.isValidManagementToken(recovered.token))
        assertEquals(1, cipher.resetCount)
        assertEquals(1, storage.clearedCount)

        // Subsequent loads succeed cleanly with the new token.
        cipher.failDecrypt = false
        val afterRecovery = store.loadOrCreate()
        assertEquals(recovered.token, afterRecovery.token)
        assertFalse(afterRecovery.regeneratedAfterError)
    }

    @Test
    fun partialCorruptStorageRegeneratesAndFlagsErrorVisibly() {
        val storage = FakeStorage().apply { partialCorrupt = true }
        val cipher = FakeCipher()
        val store = EncryptedHostTokenStore(storage, cipher)

        val loaded = store.loadOrCreate()
        assertTrue(loaded.regeneratedAfterError)
        assertTrue(EncryptedHostTokenStore.isValidManagementToken(loaded.token))
        assertEquals(1, storage.clearedCount)
    }

    @Test
    fun encryptFailureRetriesOnceAfterKeyReset() {
        val storage = FakeStorage()
        val cipher = FakeCipher().apply { failNextEncrypt = true }
        val store = EncryptedHostTokenStore(storage, cipher)

        val loaded = store.loadOrCreate()
        assertFalse(loaded.regeneratedAfterError)
        assertEquals(1, cipher.resetCount)
        assertEquals(loaded.token, store.loadOrCreate().token)
    }

    private fun paired(storage: FakeStorage, cipher: FakeCipher, waits: MutableList<Long> = mutableListOf()) =
        EncryptedHostTokenStore(storage, cipher, pause = { waits += it }).let { it to it.loadOrCreate().token }

    @Test
    fun temporaryKeystoreFailureIsRetriedAndKeepsTheToken() {
        val waits = mutableListOf<Long>()
        val cipher = FakeCipher()
        val (store, token) = paired(FakeStorage(), cipher, waits)
        cipher.nextErrors += java.security.ProviderException("keystore busy")
        cipher.nextErrors += java.security.UnrecoverableKeyException("binder died")
        val loaded = store.loadOrCreate()
        assertEquals(token, loaded.token)
        assertFalse(loaded.regeneratedAfterError)
        assertEquals(listOf(100L, 400L), waits)
        assertEquals(0, cipher.resetCount)
    }

    @Test
    fun persistentButUnprovenFailureNeverUndoesThePairing() {
        val storage = FakeStorage()
        val cipher = FakeCipher()
        val (store, token) = paired(storage, cipher)
        repeat(3) { cipher.nextErrors += java.security.ProviderException("keystore busy") }
        org.junit.Assert.assertThrows(HostTokenUnavailableException::class.java) { store.loadOrCreate() }
        // A missing key among other errors is not proof either.
        cipher.nextErrors += listOf(TokenKeyMissingException(), java.security.ProviderException("busy"), TokenKeyMissingException())
        org.junit.Assert.assertThrows(HostTokenUnavailableException::class.java) { store.loadOrCreate() }
        assertEquals(0, storage.clearedCount)
        assertEquals(0, cipher.resetCount)
        assertEquals(token, store.loadOrCreate().token)
    }

    @Test
    fun onlyProvenLossRegenerates() {
        val losses = listOf(listOf(TokenBlobCorruptException()), List(3) { TokenKeyMissingException() },
            listOf(java.security.InvalidKeyException(javax.crypto.AEADBadTagException("tag"))))
        for (errors in losses) {
            val cipher = FakeCipher()
            val (store, token) = paired(FakeStorage(), cipher)
            cipher.nextErrors += errors
            val loaded = store.loadOrCreate()
            assertTrue(loaded.regeneratedAfterError)
            assertNotEquals(token, loaded.token)
            assertEquals(1, cipher.resetCount)
        }
    }
}
