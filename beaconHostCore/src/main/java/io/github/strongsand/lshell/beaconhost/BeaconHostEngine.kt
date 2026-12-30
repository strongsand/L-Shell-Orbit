package io.github.strongsand.lshell.beaconhost

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Lazy process-wide coordinator for Android Beacon Host collection, storage and LAN serving.
 * Construction performs no disk, SQLite, preference or network I/O.
 */
class BeaconHostEngine private constructor(private val appContext: Context) {
    internal val context: Context get() = appContext
    internal val store: BeaconStore by lazy { BeaconStore(appContext) }
    internal val tokenStore: HostTokenStore by lazy { HostTokenStoreFactory.create(appContext) }

    private val mutableState = MutableStateFlow(BeaconUiState())
    val state: StateFlow<BeaconUiState> = mutableState.asStateFlow()

    /** Returns true if `beacon-host.db` already exists on disk; never creates it. */
    fun hasLocalDatabase(): Boolean = appContext.getDatabasePath(DATABASE_NAME).exists()

    /** Returns the persisted beacon ID if the host database already exists; never creates it. */
    fun localBeaconIdOrNull(): String? {
        if (!hasLocalDatabase()) return null
        return runCatching { store.stats().beaconId.takeIf { it.isNotEmpty() } }.getOrNull()
    }

    /** Reconciles BootReceiver and HostNfcService component states without creating the DB. */
    fun reconcileGate() = BeaconHostGate.reconcile(appContext)

    /** Refreshes stats only when the host DB already exists; never creates `beacon-host.db`. */
    suspend fun refreshIfInitialized() = withContext(Dispatchers.IO) {
        if (!hasLocalDatabase()) return@withContext
        refresh()
    }

    /** Ensures collection is running only when the host DB already exists; never creates it. */
    suspend fun ensureRunningIfInitialized() = withContext(Dispatchers.IO) {
        if (!hasLocalDatabase()) return@withContext
        ensureRunningIfEnabled()
    }

    /** Clears the visible token-invalidation warning after the user acknowledges or re-pairs. */
    fun acknowledgeTokenInvalidation() {
        mutableState.update { it.copy(tokenInvalidated = false) }
    }

    internal fun loadToken(): String {
        val loaded = tokenStore.loadOrCreate()
        if (loaded.regeneratedAfterError) {
            mutableState.update { it.copy(tokenInvalidated = true) }
        }
        return loaded.token
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        try {
            refreshStats()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            storageFailed()
        }
    }

    suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        try {
            store.setEnabled(enabled)
            BeaconHostGate.syncBootReceiverForState(appContext, enabled)
            if (enabled) {
                BeaconService.requestStart(appContext)
            } else {
                appContext.stopService(Intent(appContext, BeaconService::class.java))
                runtime(false, null, null)
            }
            refreshStats()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            storageFailed()
        }
    }

    suspend fun ensureRunningIfEnabled() = withContext(Dispatchers.IO) {
        try {
            if (store.enabled() && !state.value.serviceActive) {
                BeaconService.requestStart(appContext)
            }
            refreshStats()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            storageFailed()
        }
    }

    suspend fun discardUnrecoverable(): Long = withContext(Dispatchers.IO) {
        try {
            val deleted = store.discardUnrecoverable()
            refreshStats()
            deleted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            storageFailed()
            throw e
        }
    }

    fun createNotificationChannel() = HostPlatform.createChannel(appContext)

    fun notificationsAllowed(): Boolean = HostPlatform.notificationsAllowed(appContext)

    fun backgroundConditions(): BackgroundConditions = HostPlatform.backgroundConditions(appContext)

    fun isCharging(): Boolean = HostPlatform.isCharging(appContext)

    fun <T> pairingController(activity: T): HostPairingController where T : Activity, T : LifecycleOwner =
        HostPairingController(activity, activity.lifecycle)

    internal fun refreshStats() {
        val stats = store.stats()
        mutableState.update { it.copy(stats = stats) }
    }

    internal fun runtime(active: Boolean, reachable: Boolean?, sample: HostSample?, dishPower: HostDishPower? = null) {
        mutableState.update {
            it.copy(
                serviceActive = active,
                reachable = reachable,
                sample = sample,
                dishPower = dishPower,
                heartbeat = System.currentTimeMillis(),
                storageError = if (active) false else it.storageError,
            )
        }
    }

    internal fun lan(address: String?, error: Boolean) {
        mutableState.update { it.copy(lanAddress = address, lanError = error) }
    }

    internal fun storageFailed() {
        mutableState.update { it.copy(storageError = true) }
    }

    companion object {
        internal const val DATABASE_NAME = "beacon-host.db"

        @Volatile
        private var instance: BeaconHostEngine? = null

        fun get(context: Context): BeaconHostEngine {
            val existing = instance
            if (existing != null) return existing
            val app = context.applicationContext ?: context
            return synchronized(this) {
                instance ?: BeaconHostEngine(app).also { instance = it }
            }
        }
    }
}
