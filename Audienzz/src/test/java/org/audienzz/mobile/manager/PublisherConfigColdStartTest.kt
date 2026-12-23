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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.PublisherConfig
import org.audienzz.mobile.repository.RemoteConfigRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * First launch after install: the publisher config cache is empty until the initial refresh
 * lands. [RemoteConfigManager.getPublisherConfig] must wait for it, as `getAdUnitConfig` does,
 * instead of returning null and leaving initialization on the default Prebid server and account.
 */
class PublisherConfigColdStartTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val config: PublisherConfig =
        json.decodeFromString("""{"id":35,"prebidServer":{"url":"https://pbs.example.test","accountId":4242}}""")

    @Before fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
    }

    @After fun tearDown() = unmockkStatic(Log::class)

    @Test fun coldCacheWaitsForTheInitialRefresh() = runBlocking {
        withTimeout(5000) {
            val repository = mockk<RemoteConfigRepository>()
            val finish = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            var refreshed = false
            coEvery { repository.getPublisherConfig("35") } coAnswers { if (refreshed) config else null }
            coEvery { repository.refreshConfig("35") } coAnswers { started.complete(Unit); finish.await(); refreshed = true }
            val manager = RemoteConfigManager(repository)
            manager.initialize("35")
            started.await()

            val read = async { manager.getPublisherConfig("35") }
            yield() // Let the read run until it suspends.
            assertFalse("must not answer before the refresh lands", read.isCompleted)
            finish.complete(Unit)

            val result = read.await()
            assertEquals(4242, result?.prebidServerConfig?.accountId)
        }
    }

    @Test fun warmCacheAnswersWithoutWaiting() = runBlocking {
        withTimeout(5000) {
            val repository = mockk<RemoteConfigRepository>()
            val never = CompletableDeferred<Unit>()
            coEvery { repository.getPublisherConfig("35") } returns config
            coEvery { repository.refreshConfig("35") } coAnswers { never.await() }
            val manager = RemoteConfigManager(repository)
            manager.initialize("35")

            assertEquals(4242, manager.getPublisherConfig("35")?.prebidServerConfig?.accountId)
        }
    }

    @Test fun failedRefreshStillReturnsNull() = runBlocking {
        withTimeout(5000) {
            val repository = mockk<RemoteConfigRepository>()
            coEvery { repository.getPublisherConfig("35") } returns null
            coEvery { repository.refreshConfig("35") } throws IllegalStateException("offline")
            val manager = RemoteConfigManager(repository)
            manager.initialize("35")

            assertNull(manager.getPublisherConfig("35"))
            coVerify(atLeast = 2) { repository.getPublisherConfig("35") }
        }
    }

    @Test fun withoutInitializeItDoesNotHang() = runBlocking {
        withTimeout(5000) {
            val repository = mockk<RemoteConfigRepository>()
            coEvery { repository.getPublisherConfig("35") } returns null
            assertNull(RemoteConfigManager(repository).getPublisherConfig("35"))
        }
    }
}
