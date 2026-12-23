package org.audienzz.mobile.manager

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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

    /** Ad configs fetched outside the SDK (see [registerAdUnitConfigs]); read before the cache. */
    private val registeredConfigs = ConcurrentHashMap<String, RemoteAdUnitConfig>()

    /**
     * Adds ad configs that were fetched outside the SDK, for bridges that fetch them themselves
     * (the Flutter plugin does, in Dart). A config replaces the one with the same id. Kept in memory
     * only, and read before the SDK's own cache.
     */
    fun registerAdUnitConfigs(configs: List<RemoteAdUnitConfig>) {
        configs.forEach { registeredConfigs[it.id.toString()] = it }
    }

    fun initialize(publisherId: String) {
        Log.d(TAG, "Initializing RemoteConfigManager for publisher: $publisherId")
        AnalyticsBatchSettings.applyBackendConfig(null)
        initialRefreshJob = scope.launch {
            // Apply cached policy first, then the newly fetched publisher configuration. Reading
            // only in initializeRemoteSdk races a cold cache against this async refresh.
            AnalyticsBatchSettings.applyBackendConfig(repository.getPublisherConfig(publisherId)?.analyticsBatchSize)
            repository.refreshConfig(publisherId)
            AnalyticsBatchSettings.applyBackendConfig(repository.getPublisherConfig(publisherId)?.analyticsBatchSize)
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
