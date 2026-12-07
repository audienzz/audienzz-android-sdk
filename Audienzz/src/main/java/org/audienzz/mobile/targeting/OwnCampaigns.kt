package org.audienzz.mobile.targeting

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publisher self-bookings and other "own" campaigns (Xandr line items with priority >= 17 or
 * roadblocks) bid at a price of zero, so Prebid sends `hb_pb=0.00` and the 0.00 Prebid line item in
 * GAM loses to AdX — the campaign wins Xandr but never shows.
 *
 * On web, htag removes these creatives from mediation via the same list. The SDK instead marks the
 * GAM request with [KEY]`=1` when such a creative wins, so a sponsorship line item in GAM targeting
 * that key serves the Prebid creative above AdX. All `hb_*` keys stay as they are.
 *
 * The list is global (not per publisher), served by ws-appnexus-proxy as a JSON array of Xandr
 * creative ids, and rebuilt server-side every 30 minutes. It is kept in memory and on disk and
 * refreshed in the background; a missing or stale list only means the key is not sent, which is
 * exactly today's behaviour.
 */
internal object OwnCampaigns {
    /** GAM key set on the request when the winning bid is an own campaign. */
    const val KEY = "au_mediationExcl"
    const val VALUE = "1"

    const val LIST_URL = "https://api.adnz.co/api/ws-appnexus-proxy/creatives/mediation-excluded"

    @VisibleForTesting internal const val REFRESH_INTERVAL_MS = 30 * 60 * 1000L

    @VisibleForTesting internal const val RETRY_INTERVAL_MS = 5 * 60 * 1000L

    /** The list holds Xandr creative ids, so only an `appnexus` win can match it. */
    private const val XANDR_BIDDER = "appnexus"

    /**
     * Only a zero-price win needs help: a priced own campaign already competes in GAM through the
     * regular Prebid line items. Keeping the same rule as iOS (which has to look the creative id up
     * in the Prebid cache) keeps both platforms tagging the same auctions.
     */
    private const val ZERO_PRICE_BUCKET = "0.00"

    private const val TAG = "AudienzzOwnCampaigns"
    private const val PREFS = "audienzz_own_campaigns"
    private const val PREF_IDS = "ids"
    private const val PREF_FETCHED_AT = "fetched_at"

    @Volatile private var ids: Set<String> = emptySet()

    @Volatile private var fetchedAtMs = 0L

    @Volatile private var lastAttemptMs = 0L

    private val inFlight = AtomicBoolean(false)
    private var prefs: SharedPreferences? = null

    @VisibleForTesting internal var clock: () -> Long = System::currentTimeMillis

    /** Fetches the raw list body; `null` on any failure. Replaced in tests. */
    @VisibleForTesting
    internal var fetcher: ((onResult: (String?) -> Unit) -> Unit) = ::fetchFromNetwork

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** Loads the cached list and starts a background refresh when it is stale. Idempotent. */
    fun start(context: Context) {
        if (prefs == null) {
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs = p
            val stored = p.getString(PREF_IDS, null)
            if (stored != null && ids.isEmpty()) {
                ids = stored.split(',').filterTo(HashSet()) { it.isNotEmpty() }
                fetchedAtMs = p.getLong(PREF_FETCHED_AT, 0L)
            }
        }
        refreshIfStale()
    }

    /** Starts a background fetch when the list is older than [REFRESH_INTERVAL_MS]. Never blocks. */
    fun refreshIfStale() {
        val now = clock()
        if (now - fetchedAtMs < REFRESH_INTERVAL_MS) return
        if (now - lastAttemptMs < RETRY_INTERVAL_MS) return
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptMs = now
        fetcher { body ->
            try {
                val parsed = body?.let(::parse)
                if (parsed == null) {
                    Log.w(TAG, "Own-campaign list refresh failed; keeping ${ids.size} cached ids")
                } else {
                    ids = parsed
                    fetchedAtMs = clock()
                    prefs?.edit()
                        ?.putString(PREF_IDS, parsed.joinToString(","))
                        ?.putLong(PREF_FETCHED_AT, fetchedAtMs)
                        ?.apply()
                    Log.d(TAG, "Own-campaign list refreshed: ${parsed.size} creative ids")
                }
            } finally {
                inFlight.set(false)
            }
        }
    }

    /** True when this Prebid win is an own campaign that needs [KEY] to compete in GAM. */
    fun isOwnCampaign(bidder: String?, priceBucket: String?, creativeId: String?): Boolean {
        if (!bidder.equals(XANDR_BIDDER, ignoreCase = true)) return false
        if (priceBucket != ZERO_PRICE_BUCKET) return false
        if (creativeId.isNullOrEmpty()) return false
        return creativeId in ids
    }

    /**
     * Sets or clears [KEY] on a request that already carries this auction's Prebid targeting.
     * Always clears first: the key is SDK-owned, so neither a publisher value nor a previous
     * auction's value may survive.
     */
    fun apply(request: AdManagerAdRequest, bidder: String?, priceBucket: String?, creativeId: String?) {
        refreshIfStale()
        val targeting = request.customTargeting
        targeting.remove(KEY)
        if (isOwnCampaign(bidder, priceBucket, creativeId)) {
            targeting.putString(KEY, VALUE)
            Log.d(TAG, "Own campaign won (creative $creativeId): $KEY=$VALUE")
        }
    }

    @VisibleForTesting
    internal fun parse(body: String): Set<String>? = try {
        Json.parseToJsonElement(body).jsonArray.mapTo(HashSet()) { it.jsonPrimitive.content }
    } catch (e: Exception) {
        Log.w(TAG, "Own-campaign list is not a JSON array of ids", e)
        null
    }

    @VisibleForTesting
    internal fun resetForTest(initial: Set<String> = emptySet(), fetchedAt: Long = 0L) {
        ids = initial
        fetchedAtMs = fetchedAt
        lastAttemptMs = 0L
        inFlight.set(false)
        prefs = null
    }

    private fun fetchFromNetwork(onResult: (String?) -> Unit) {
        val request = Request.Builder().url(LIST_URL).get().build()
        client.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = onResult(null)

                override fun onResponse(call: Call, response: Response) {
                    response.use { onResult(if (it.isSuccessful) it.body?.string() else null) }
                }
            },
        )
    }
}
