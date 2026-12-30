package io.github.strongsand.lshell.beaconhost

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.strongsand.lshell.beaconhost.core.R
import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Result of loading or creating the Beacon Host management token. */
data class HostTokenLoad(
    val token: String,
    val regeneratedAfterError: Boolean = false,
)

/** Abstraction for storing the Beacon Host management token. */
interface HostTokenStore {
    fun loadOrCreate(): HostTokenLoad
}

/**
 * Legacy SharedPreferences token store used by standalone `:beaconHost` (`host_management_private`).
 * Preserves existing pairings with zero migration on API 21+.
 */
internal class PrefsHostTokenStore(context: Context) : HostTokenStore {
    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun loadOrCreate(): HostTokenLoad {
        val token = BeaconProtocol.managementToken(
            { preferences.getString(KEY_TOKEN, null) },
            { preferences.edit().putString(KEY_TOKEN, it).commit() },
        )
        return HostTokenLoad(token = token, regeneratedAfterError = false)
    }

    companion object {
        const val PREFS_NAME = "host_management_private"
        private const val KEY_TOKEN = "token"
    }
}

/** Encrypted payload pair (IV + ciphertext) persisted for Keystore-backed token storage. */
internal data class EncryptedBlob(val iv: ByteArray, val ciphertext: ByteArray)

internal interface TokenBlobStorage {
    fun read(): EncryptedBlob?
    fun hasAnyData(): Boolean
    fun write(blob: EncryptedBlob): Boolean
    fun clear()
}

internal interface TokenCipher {
    fun encrypt(plaintext: ByteArray): EncryptedBlob
    fun decrypt(blob: EncryptedBlob): ByteArray
    fun resetKey()
}

/** The key is not in the Keystore. Trusted only when repeated: a busy Keystore can also answer this. */
internal class TokenKeyMissingException : IllegalStateException("Keystore key missing")
/** The stored payload cannot be a token written by this app. */
internal class TokenBlobCorruptException : IllegalStateException("Stored token corrupt")
/** The saved token is untouched and may be read later. */
class HostTokenUnavailableException(cause: Throwable) : IllegalStateException("Host token temporarily unavailable", cause)

/** Only these prove that the saved token can never be read again. Anything else may pass. */
internal fun isPermanentTokenFailure(error: Throwable): Boolean =
    generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(8).any {
        it is javax.crypto.AEADBadTagException || it is TokenBlobCorruptException ||
            it.javaClass.name == "android.security.keystore.KeyPermanentlyInvalidatedException" ||
            (Build.VERSION.SDK_INT >= 33 && KeystoreErrors.permanent(it))
    }

@androidx.annotation.RequiresApi(33)
private object KeystoreErrors {
    fun permanent(error: Throwable) = error is android.security.KeyStoreException && !error.isTransientFailure &&
        (error.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_CORRUPTED ||
            error.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST)
}

/**
 * Pure, JVM-testable AES-GCM token store logic.
 * On corruption or a permanently lost key, resets the key, generates a new management token,
 * persists it, and flags [HostTokenLoad.regeneratedAfterError] = true so the UI can warn the user.
 * A temporary Keystore failure keeps everything and throws, because a new token undoes every pairing.
 */
internal class EncryptedHostTokenStore(
    private val storage: TokenBlobStorage,
    private val cipher: TokenCipher,
    private val generateToken: () -> String = { generateRandomManagementToken() },
    private val pause: (Long) -> Unit = Thread::sleep,
) : HostTokenStore {

    @Synchronized
    override fun loadOrCreate(): HostTokenLoad {
        val existing = storage.read()
        if (existing != null) {
            val decrypted = decrypt(existing)
            if (decrypted != null) {
                return HostTokenLoad(token = decrypted, regeneratedAfterError = false)
            }
            // The stored payload is unreadable for good: visibly regenerate.
            return regenerate(afterError = true)
        }
        val hadCorruptPartialState = storage.hasAnyData()
        return regenerate(afterError = hadCorruptPartialState)
    }

    /** Null only when the token is lost for good. */
    private fun decrypt(blob: EncryptedBlob): String? {
        val failures = mutableListOf<Exception>()
        for (wait in RETRY_WAITS_MS) {
            if (wait > 0L) pause(wait)
            try {
                return cipher.decrypt(blob).toString(Charsets.UTF_8).takeIf(::isValidManagementToken)
            } catch (e: Exception) {
                if (isPermanentTokenFailure(e)) return null
                failures += e
            }
        }
        val temporary = failures.firstOrNull { it !is TokenKeyMissingException } ?: return null
        throw HostTokenUnavailableException(temporary)
    }

    private fun regenerate(afterError: Boolean): HostTokenLoad {
        if (afterError) {
            runCatching { cipher.resetKey() }
            storage.clear()
        }
        val fresh = generateToken()
        require(isValidManagementToken(fresh)) { "Generated invalid management token" }
        val encrypted = try {
            cipher.encrypt(fresh.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
            cipher.resetKey()
            cipher.encrypt(fresh.toByteArray(Charsets.UTF_8))
        }
        check(storage.write(encrypted)) { "Could not persist encrypted host token" }
        return HostTokenLoad(token = fresh, regeneratedAfterError = afterError)
    }

    companion object {
        private val RETRY_WAITS_MS = longArrayOf(0L, 100L, 400L)
        private val TOKEN_PATTERN = Regex("^[0-9a-f]{64}$")

        internal fun isValidManagementToken(value: String): Boolean = TOKEN_PATTERN.matches(value)

        internal fun generateRandomManagementToken(): String {
            var generated = ""
            BeaconProtocol.managementToken({ null }, { generated = it; true })
            return generated
        }
    }
}

/** SharedPreferences-backed blob storage (`beacon_host_private`), excluded from backup/D2D. */
internal class SharedPrefsTokenBlobStorage(context: Context) : TokenBlobStorage {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): EncryptedBlob? {
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val ctB64 = prefs.getString(KEY_CT, null) ?: return null
        return runCatching {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            if (iv.isEmpty() || ct.isEmpty()) null else EncryptedBlob(iv, ct)
        }.getOrNull()
    }

    override fun hasAnyData(): Boolean = prefs.contains(KEY_IV) || prefs.contains(KEY_CT)

    override fun write(blob: EncryptedBlob): Boolean = prefs.edit()
        .putString(KEY_IV, Base64.encodeToString(blob.iv, Base64.NO_WRAP))
        .putString(KEY_CT, Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
        .commit()

    override fun clear() {
        prefs.edit().remove(KEY_IV).remove(KEY_CT).commit()
    }

    companion object {
        const val PREFS_NAME = "beacon_host_private"
        private const val KEY_IV = "token_iv"
        private const val KEY_CT = "token_ct"
    }
}

/** Android Keystore AES-256-GCM cipher (API 23+). */
internal class AndroidKeystoreAesGcmCipher(
    private val alias: String = KEY_ALIAS,
) : TokenCipher {

    override fun encrypt(plaintext: ByteArray): EncryptedBlob {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = cipher.doFinal(plaintext)
        return EncryptedBlob(iv = cipher.iv, ciphertext = ct)
    }

    override fun decrypt(blob: EncryptedBlob): ByteArray {
        if (blob.iv.size != GCM_IV_BYTES || blob.ciphertext.size <= GCM_TAG_BITS / 8) throw TokenBlobCorruptException()
        val key = existingKey() ?: throw TokenKeyMissingException()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, blob.iv))
        return cipher.doFinal(blob.ciphertext)
    }

    override fun resetKey() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
    }

    private fun existingKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val KEY_ALIAS = "lshell_beacon_host_token_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
    }
}

/**
 * Android Keystore AES-GCM token store for embedded `:app` (API 23+).
 * Falls back to [PrefsHostTokenStore] only if invoked on API < 23.
 */
class KeystoreHostTokenStore(context: Context) : HostTokenStore {
    private val delegate: HostTokenStore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        EncryptedHostTokenStore(
            storage = SharedPrefsTokenBlobStorage(context.applicationContext ?: context),
            cipher = AndroidKeystoreAesGcmCipher(),
        )
    } else {
        PrefsHostTokenStore(context.applicationContext ?: context)
    }

    override fun loadOrCreate(): HostTokenLoad = delegate.loadOrCreate()
}

internal object HostTokenStoreFactory {
    fun create(context: Context): HostTokenStore {
        val app = context.applicationContext ?: context
        val useKeystore = runCatching {
            app.resources.getBoolean(R.bool.beacon_host_token_keystore)
        }.getOrDefault(false)
        return if (useKeystore && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            KeystoreHostTokenStore(app)
        } else {
            PrefsHostTokenStore(app)
        }
    }
}
