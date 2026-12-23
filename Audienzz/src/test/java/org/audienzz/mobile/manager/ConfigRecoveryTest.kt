package org.audienzz.mobile.manager

import android.util.Log
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.PublisherConfig
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.repository.RemoteConfigRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * First launch without network: the first fetch fails and there is no cache. The manager must keep
 * fetching until a config arrives, hand the publisher config to the SDK, and release views waiting
 * in [RemoteConfigManager.awaitAdUnitConfig]. Before, nothing fetched again until the next launch.
 */
class ConfigRecoveryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val publisherConfig: PublisherConfig =
        json.decodeFromString("""{"id":35,"prebidServer":{"url":"https://pbs.example.test","accountId":4242}}""")
    private val adConfig = mockk<RemoteAdUnitConfig>(relaxed = true)

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    /** A repository that is "offline" until [online] is set: refreshes fill nothing. */
    private fun repository(online: AtomicBoolean, refreshes: AtomicInteger): RemoteConfigRepository {
        val filled = AtomicBoolean(false)
        return mockk {
            coEvery { refreshConfig("35") } coAnswers {
                refreshes.incrementAndGet()
                if (online.get()) filled.set(true)
            }
            coEvery { getPublisherConfig("35") } coAnswers { if (filled.get()) publisherConfig else null }
            coEvery { getAdUnitConfig("46") } coAnswers { if (filled.get()) adConfig else null }
        }
    }

    @Test fun retriesUntilTheConfigArrivesAndReportsIt() = runBlocking {
        withTimeout(5000) {
            val online = AtomicBoolean(false)
            val refreshes = AtomicInteger()
            val manager = RemoteConfigManager(repository(online, refreshes))
            manager.recoveryDelaysMs = listOf(20L)
            val recovered = CompletableDeferred<PublisherConfig>()
            manager.onPublisherConfigRecovered = { recovered.complete(it) }

            manager.initialize("35")
            while (refreshes.get() < 3) delay(5) // Offline: the first fetch and two retries fail.
            assertTrue("keeps trying while offline", manager.isRecoveringConfig)

            online.set(true)
            assertEquals(4242, recovered.await().prebidServerConfig.accountId)
            assertFalse("stops once the config is there", manager.isRecoveringConfig)
        }
    }

    @Test fun networkBackRetriesAtOnce() = runBlocking {
        withTimeout(5000) {
            val online = AtomicBoolean(false)
            val refreshes = AtomicInteger()
            val manager = RemoteConfigManager(repository(online, refreshes))
            manager.recoveryDelaysMs = listOf(60_000L) // The timer alone would not fire in this test.
            val recovered = CompletableDeferred<PublisherConfig>()
            manager.onPublisherConfigRecovered = { recovered.complete(it) }

            manager.initialize("35")
            while (!manager.isRecoveringConfig) delay(5)

            online.set(true)
            manager.onNetworkAvailable()
            assertEquals(4242, recovered.await().prebidServerConfig.accountId)
            assertEquals("the first fetch and one retry", 2, refreshes.get())
        }
    }

    @Test fun aWaitingViewGetsItsConfigWhenItArrives() = runBlocking {
        withTimeout(5000) {
            val online = AtomicBoolean(false)
            val refreshes = AtomicInteger()
            val manager = RemoteConfigManager(repository(online, refreshes))
            manager.recoveryDelaysMs = listOf(60_000L)
            manager.initialize("35")
            while (!manager.isRecoveringConfig) delay(5)

            var applied = false
            manager.onPublisherConfigRecovered = { delay(20); applied = true }
            var appliedWhenReleased = false
            val waiting = async {
                manager.awaitAdUnitConfig("46").also { appliedWhenReleased = applied }
            }
            yield()
            assertFalse("no config yet", waiting.isCompleted)

            online.set(true)
            manager.onNetworkAvailable()
            assertSame(adConfig, waiting.await())
            assertTrue("released only after the publisher config is applied", appliedWhenReleased)
        }
    }

    @Test fun noRecoveryWhenTheFirstFetchWorks() = runBlocking {
        withTimeout(5000) {
            val refreshes = AtomicInteger()
            val repository = repository(AtomicBoolean(true), refreshes)
            val manager = RemoteConfigManager(repository)
            manager.initialize("35")

            assertEquals(4242, manager.getPublisherConfig("35")?.prebidServerConfig?.accountId)
            assertFalse(manager.isRecoveringConfig)
            coVerify(exactly = 1) { repository.refreshConfig("35") }
        }
    }
}
