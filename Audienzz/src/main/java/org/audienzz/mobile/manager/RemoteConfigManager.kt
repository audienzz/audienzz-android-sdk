package org.audienzz.mobile.manager

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.audienzz.mobile.api.config.PublisherConfig
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.repository.RemoteConfigRepository
import org.audienzz.mobile.event.AnalyticsBatchSettings
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteConfigManager @Inject constructor(
    private val repository: RemoteConfigRepository,
) {

    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "CoroutineScope exception", throwable)
        },
    )

    /** The in-flight initial network refresh, awaited once by readers on a cold-start cache miss. */
    private var initialRefreshJob: Job? = null

    /**
     * Fetches again while the first launch has no config (offline, or the request failed). Without
     * it nothing fetched until the next app start, so no remote ad loaded for the whole session.
     */
    private var recoveryJob: Job? = null

    /** Wakes [recoveryJob] early, e.g. when the network comes back ([onNetworkAvailable]). */
    private val retryNow = Channel<Unit>(Channel.CONFLATED)

    /** Bumped whenever new configs land in the cache; [awaitAdUnitConfig] waits on it. */
    private val configsVersion = MutableStateFlow(0)

    /**
     * Called once with the publisher config when [recoveryJob] finally fetches it, so the SDK can
     * apply what it had to initialize without (Prebid account and server, ortb, GAM volume).
     * Views waiting in [awaitAdUnitConfig] are released only after it returns, so their first
     * auction carries the publisher config, not the defaults.
     */
    @Volatile
    var onPublisherConfigRecovered: (suspend (PublisherConfig) -> Unit)? = null

    /** Delays between recovery attempts; the last one repeats. Overridden by tests. */
    internal var recoveryDelaysMs: List<Long> = listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L)

    /** Ad configs fetched outside the SDK (see [registerAdUnitConfigs]); read before the cache. */
    private val registeredConfigs = ConcurrentHashMap<String, RemoteAdUnitConfig>()

    /**
     * Adds ad configs that were fetched outside the SDK, for bridges that fetch them themselves
     * (the Flutter plugin does, in Dart). A config replaces the one with the same id. Kept in memory
     * only, and read before the SDK's own cache.
     */
    fun registerAdUnitConfigs(configs: List<RemoteAdUnitConfig>) {
        configs.forEach { registeredConfigs[it.id.toString()] = it }
        configsVersion.update { it + 1 }
    }

    fun initialize(publisherId: String) {
        Log.d(TAG, "Initializing RemoteConfigManager for publisher: $publisherId")
        AnalyticsBatchSettings.applyBackendConfig(null)
        initialRefreshJob = scope.launch {
            // Apply cached policy first, then the newly fetched publisher configuration. Reading
            // only in initializeRemoteSdk races a cold cache against this async refresh.
            AnalyticsBatchSettings.applyBackendConfig(repository.getPublisherConfig(publisherId)?.analyticsBatchSize)
            repository.refreshConfig(publisherId)
            val publisherConfig = repository.getPublisherConfig(publisherId)
            AnalyticsBatchSettings.applyBackendConfig(publisherConfig?.analyticsBatchSize)
            configsVersion.update { it + 1 }
            if (publisherConfig == null) startRecovery(publisherId)
        }
    }

    /**
     * First launch without a config: fetch again after [recoveryDelaysMs], or as soon as
     * [onNetworkAvailable] says the network is back, until a publisher config arrives.
     */
    private fun startRecovery(publisherId: String) {
        if (recoveryJob?.isActive == true) return
        Log.w(TAG, "No remote config for $publisherId after the first fetch — retrying in the background")
        recoveryJob = scope.launch {
            var attempt = 0
            while (isActive) {
                val wait = recoveryDelaysMs[minOf(attempt, recoveryDelaysMs.lastIndex)]
                withTimeoutOrNull(wait) { retryNow.receive() }
                attempt++
                Log.d(TAG, "Remote config retry $attempt for publisher: $publisherId")
                repository.refreshConfig(publisherId)
                val publisherConfig = repository.getPublisherConfig(publisherId) ?: continue
                Log.d(TAG, "Remote config arrived on retry $attempt for publisher: $publisherId")
                AnalyticsBatchSettings.applyBackendConfig(publisherConfig.analyticsBatchSize)
                runCatching { onPublisherConfigRecovered?.invoke(publisherConfig) }
                    .onFailure { Log.e(TAG, "Applying the recovered config failed", it) }
                configsVersion.update { it + 1 }
                return@launch
            }
        }
    }

    /** The network is back: a pending recovery fetches now instead of waiting for its timer. */
    fun onNetworkAvailable() {
        if (recoveryJob?.isActive == true) retryNow.trySend(Unit)
    }

    /** Whether the first fetch failed and the SDK is still trying to get a config. */
    val isRecoveringConfig: Boolean
        get() = recoveryJob?.isActive == true

    /**
     * The ad config [configId], waiting as long as it takes for it to arrive: for a view that would
     * otherwise give up on a first launch without network. Cancel the caller to stop waiting.
     */
    suspend fun awaitAdUnitConfig(configId: String): RemoteAdUnitConfig {
        while (true) {
            val seen = configsVersion.value
            registeredConfigs[configId]?.let { return it }
            repository.getAdUnitConfig(configId)?.let { return it }
            configsVersion.first { it > seen }
        }
    }

    suspend fun getAdUnitConfig(configId: String): RemoteAdUnitConfig? {
        Log.d(TAG, "Getting ad unit config for ID: $configId")
        registeredConfigs[configId]?.let { return it }
        var config = repository.getAdUnitConfig(configId)
        if (config == null) {
            // H8: on a cold start the cache is empty only because the initial network refresh is
            // still in flight. Await it once, then re-read — instead of returning null and leaving
            // the caller (e.g. AudienzzRemoteBannerView) to log-and-give-up with no retry.
            Log.d(TAG, "No cached config for ID: $configId — awaiting initial refresh, then retrying")
            initialRefreshJob?.join()
            config = repository.getAdUnitConfig(configId)
        }
        if (config == null) {
            Log.w(TAG, "No config found for ID: $configId (after awaiting initial refresh)")
        } else {
            Log.d(TAG, "Config found for ID: $configId")
        }
        return config
    }

    /**
     * The cached publisher config. On the first launch after install the cache is empty only
     * because the initial refresh is still in flight: await it once and read again, as
     * [getAdUnitConfig] does. Returning null there made initialization fall back to the default
     * Prebid server and account, while the ad configs (which do wait) carried the publisher's
     * stored request IDs — so the first session after install got no bids.
     */
    suspend fun getPublisherConfig(publisherId: String): PublisherConfig? {
        repository.getPublisherConfig(publisherId)?.let { return it }
        Log.d(TAG, "No cached publisher config for $publisherId — awaiting initial refresh, then retrying")
        initialRefreshJob?.join()
        return repository.getPublisherConfig(publisherId).also {
            if (it == null) Log.w(TAG, "No publisher config for $publisherId (after awaiting initial refresh)")
        }
    }

    companion object {
        private const val TAG = "RemoteConfigManager"
    }
}
