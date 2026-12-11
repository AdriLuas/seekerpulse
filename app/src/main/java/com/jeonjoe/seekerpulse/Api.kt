package com.jeonjoe.seekerpulse

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs

/** One watchlist token: a Solana mint plus its CoinGecko coin id (when known). */
data class WatchToken(val symbol: String, val name: String, val mint: String, val coinId: String?)

data class TokenPulse(
    val token: WatchToken,
    val priceUsd: Double?,
    val priceIdr: Double?,
    val change24hPct: Double?,
    val volume24hUsd: Double?,
    val liquidityUsd: Double?
)

data class NewPool(
    val name: String,
    val reserveUsd: Double?,
    val volume24hUsd: Double?,
    val createdAt: String,
    val dex: String?
)

/** HTTP failure with the status code, so callers can special-case 429. */
class HttpException(val code: Int, val host: String) :
    RuntimeException("HTTP $code from $host")

/** New-pools result: fresh, or cached data served because a refresh failed. */
data class PoolsResult(
    val pools: List<NewPool>,
    val fromCache: Boolean,
    val cacheAgeSec: Long,
    val refreshError: String?
)

data class TokenCheck(
    val symbol: String,
    val name: String,
    val priceUsd: Double?,
    val liquidityUsd: Double?,
    val volume24hUsd: Double?,
    val fdvUsd: Double?,
    val verdict: String
)

/**
 * Data layer. CoinGecko is the core data source:
 *  - CoinGecko public API (api.coingecko.com) for prices + 24h change of known coins.
 *  - GeckoTerminal API (api.geckoterminal.com) — CoinGecko's onchain dataset — for
 *    Solana token/pool liquidity, volume and brand-new Solana DEX pools.
 * An optional user-supplied CoinGecko API key (stored on-device only) is sent as
 * x-cg-demo-api-key when present. No key is bundled with the app.
 */
object Api {

    val DEFAULT_WATCHLIST = listOf(
        WatchToken("SOL", "Solana", "So11111111111111111111111111111111111111112", "solana"),
        WatchToken("BONK", "Bonk", "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263", "bonk"),
        WatchToken("JUP", "Jupiter", "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN", "jupiter-exchange-solana"),
        WatchToken("PYTH", "Pyth Network", "HZ1JovNiVvGrGNiiYvEozEVgZ58xaU3RKwX8eACQBCt3", "pyth-network"),
        WatchToken("WIF", "dogwifhat", "EKpQGSJtjMFqKZ9KQanSqYXRcF8fBopzLHYxdM65zcjm", "dogwifcoin"),
        WatchToken("USDC", "USD Coin", "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", "usd-coin")
    )

    private fun getJson(
        url: String,
        apiKey: String?,
        keyHeader: String = "x-cg-demo-api-key"
    ): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "SeekerPulse/1.3 (Long Tail hackathon)")
        if (!apiKey.isNullOrBlank() && url.contains("coingecko.com")) {
            conn.setRequestProperty(keyHeader, apiKey)
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw HttpException(code, URL(url).host)
        return JSONObject(body)
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = opt(key)
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull()
            else -> null
        }
    }

    /** Watchlist pulse: CoinGecko price/change merged with GeckoTerminal onchain liquidity. */
    fun fetchWatchlist(tokens: List<WatchToken>, apiKey: String?): List<TokenPulse> {
        // 1) CoinGecko simple/price for known coin ids.
        val cgPrice = HashMap<String, Double>()
        val cgPriceIdr = HashMap<String, Double>()
        val cgChange = HashMap<String, Double>()
        val ids = tokens.mapNotNull { it.coinId }.distinct()
        if (ids.isNotEmpty()) {
            try {
                val json = getJson(
                    "https://api.coingecko.com/api/v3/simple/price?ids=" +
                        ids.joinToString(",") +
                        "&vs_currencies=usd,idr&include_24hr_change=true&include_24hr_vol=true",
                    apiKey
                )
                for (id in ids) {
                    val o = json.optJSONObject(id) ?: continue
                    o.optDoubleOrNull("usd")?.let { cgPrice[id] = it }
                    o.optDoubleOrNull("idr")?.let { cgPriceIdr[id] = it }
                    o.optDoubleOrNull("usd_24h_change")?.let { cgChange[id] = it }
                }
            } catch (_: Exception) {
                // Fall through to GeckoTerminal-only data.
            }
        }

        // 2) GeckoTerminal onchain token data by Solana mint (price, liquidity, volume).
        val gtByMint = HashMap<String, JSONObject>()
        try {
            val mints = tokens.joinToString(",") { it.mint }
            val json = getJson(
                "https://api.geckoterminal.com/api/v2/networks/solana/tokens/multi/$mints",
                null
            )
            val data = json.optJSONArray("data")
            if (data != null) {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val attrs = item.optJSONObject("attributes") ?: continue
                    val address = attrs.optString("address")
                    if (address.isNotEmpty()) gtByMint[address] = attrs
                }
            }
        } catch (_: Exception) {
            // CoinGecko-only fallback.
        }

        return tokens.map { token ->
            val gt = gtByMint[token.mint]
            val gtPrice = gt?.optDoubleOrNull("price_usd")
            val gtVolume = gt?.optJSONObject("volume_usd")?.optDoubleOrNull("h24")
            val gtLiquidity = gt?.optDoubleOrNull("total_reserve_in_usd")
            TokenPulse(
                token = token,
                priceUsd = token.coinId?.let { cgPrice[it] } ?: gtPrice,
                priceIdr = token.coinId?.let { cgPriceIdr[it] },
                change24hPct = token.coinId?.let { cgChange[it] },
                volume24hUsd = gtVolume,
                liquidityUsd = gtLiquidity
            )
        }
    }

    // New-pools cache: GeckoTerminal's free tier allows ~30 req/min, and
    // the tab used to refetch on every switch/refresh, so 429s were easy
    // to hit. Serve cache for 60s, and on any refresh failure (429
    // included) keep showing the last good data instead of an error.
    @Volatile private var poolsCache: List<NewPool>? = null
    @Volatile private var poolsCacheAtMs: Long = 0L
    private const val POOLS_CACHE_MS = 60_000L

    /** Age of the cached new-pools data in seconds, or null if none. */
    fun poolsCacheAgeSec(): Long? {
        if (poolsCache == null) return null
        return (System.currentTimeMillis() - poolsCacheAtMs) / 1000
    }

    /**
     * Brand-new Solana DEX pools, newest first.
     *
     * With a user CoinGecko key, try CoinGecko's onchain endpoint first
     * (demo header, then pro host/header for paid plans like Analyst);
     * any failure there — including a wrong/typo key — falls back to the
     * keyless GeckoTerminal feed, so a bad key can never break the tab.
     * Without [force], data younger than 60s is served from cache with
     * no network call. If a refresh fails and cached data exists, the
     * cache is returned with [PoolsResult.refreshError] set; the
     * exception only propagates when there is nothing cached.
     */
    fun fetchNewPools(apiKey: String? = null, force: Boolean = false): PoolsResult {
        val cached = poolsCache
        val ageMs = System.currentTimeMillis() - poolsCacheAtMs
        if (!force && cached != null && ageMs < POOLS_CACHE_MS) {
            return PoolsResult(cached, fromCache = true, ageMs / 1000, null)
        }
        return try {
            val pools = fetchNewPoolsFromNetwork(apiKey)
            poolsCache = pools
            poolsCacheAtMs = System.currentTimeMillis()
            PoolsResult(pools, fromCache = false, 0, null)
        } catch (e: Exception) {
            if (cached != null) {
                PoolsResult(
                    cached, fromCache = true,
                    (System.currentTimeMillis() - poolsCacheAtMs) / 1000,
                    friendlyError(e)
                )
            } else {
                throw e
            }
        }
    }

    /** Plain-language version of a fetch failure (no raw codes up front). */
    fun friendlyError(e: Exception): String = when {
        e is HttpException && e.code == 429 ->
            "The onchain data service is busy right now (rate limit). " +
                "It usually clears within a minute."
        e is HttpException ->
            "The data service answered with an error (${e.code}). Try again shortly."
        else ->
            "Could not reach the data service. Check your connection and try again."
    }

    private fun fetchNewPoolsFromNetwork(apiKey: String?): List<NewPool> {
        if (!apiKey.isNullOrBlank()) {
            // CoinGecko onchain (same dataset as GeckoTerminal). Demo keys
            // go to api.coingecko.com; paid plans (Analyst and up) use the
            // pro host + header. Try both, ignore failures.
            val attempts = listOf(
                "https://api.coingecko.com/api/v3/onchain/networks/solana/new_pools?page=1" to
                    "x-cg-demo-api-key",
                "https://pro-api.coingecko.com/api/v3/onchain/networks/solana/new_pools?page=1" to
                    "x-cg-pro-api-key"
            )
            for ((url, header) in attempts) {
                try {
                    return parsePools(getJson(url, apiKey, header))
                } catch (_: Exception) {
                    // Wrong key type / no onchain access — try next, then
                    // fall through to the keyless feed below.
                }
            }
        }
        return parsePools(
            getJson(
                "https://api.geckoterminal.com/api/v2/networks/solana/new_pools?page=1",
                null
            )
        )
    }

    private fun parsePools(json: JSONObject, limit: Int = 15): List<NewPool> {
        val data = json.optJSONArray("data") ?: return emptyList()
        val pools = ArrayList<NewPool>()
        for (i in 0 until minOf(data.length(), limit)) {
            val item = data.optJSONObject(i) ?: continue
            val a = item.optJSONObject("attributes") ?: continue
            val dexId = item.optJSONObject("relationships")
                ?.optJSONObject("dex")?.optJSONObject("data")?.optString("id")
            pools.add(
                NewPool(
                    name = a.optString("name", "Unknown pool"),
                    reserveUsd = a.optDoubleOrNull("reserve_in_usd"),
                    volume24hUsd = a.optJSONObject("volume_usd")?.optDoubleOrNull("h24"),
                    createdAt = a.optString("pool_created_at"),
                    dex = dexId
                )
            )
        }
        return pools
    }

    /** Plain-language check of any Solana mint before you touch it. */
    fun checkToken(mint: String): TokenCheck {
        val json = getJson(
            "https://api.geckoterminal.com/api/v2/networks/solana/tokens/$mint",
            null
        )
        val a = json.optJSONObject("data")?.optJSONObject("attributes")
            ?: throw RuntimeException("Token not found on Solana")
        val liquidity = a.optDoubleOrNull("total_reserve_in_usd")
        val volume = a.optJSONObject("volume_usd")?.optDoubleOrNull("h24")
        val verdict = when {
            liquidity == null -> "No DEX liquidity data — treat as unknown risk."
            liquidity >= 1_000_000 -> "Deep liquidity across Solana DEXes."
            liquidity >= 100_000 -> "Decent liquidity. Normal trade sizes should be fine."
            liquidity >= 10_000 -> "Thin liquidity. Small trades only; expect slippage."
            else -> "Very thin liquidity. High risk — price can move violently."
        }
        return TokenCheck(
            symbol = a.optString("symbol", "?"),
            name = a.optString("name", "Unknown"),
            priceUsd = a.optDoubleOrNull("price_usd"),
            liquidityUsd = liquidity,
            volume24hUsd = volume,
            fdvUsd = a.optDoubleOrNull("fdv_usd"),
            verdict = verdict
        )
    }

    /** SOL price + 24h change for the widget and alerts. */
    fun fetchSol(apiKey: String?): Pair<Double?, Double?> {
        val pulse = fetchWatchlist(listOf(DEFAULT_WATCHLIST[0]), apiKey).firstOrNull()
        return Pair(pulse?.priceUsd, pulse?.change24hPct)
    }
}

object Fmt {
    private val usd = NumberFormat.getCurrencyInstance(Locale.US)
    private val idr = NumberFormat.getCurrencyInstance(Locale("in", "ID")).apply {
        maximumFractionDigits = 0
    }

    fun price(v: Double?): String {
        if (v == null) return "—"
        return when {
            v >= 1.0 -> usd.format(v)
            v >= 0.01 -> String.format(Locale.US, "$%.4f", v)
            v >= 0.0001 -> String.format(Locale.US, "$%.6f", v)
            else -> String.format(Locale.US, "$%.8f", v)
        }
    }

    /** Price in the user's chosen display currency ("usd" or "idr"). */
    fun priceIn(pulse: TokenPulse, currency: String): String =
        if (currency == "idr" && pulse.priceIdr != null) priceIdr(pulse.priceIdr)
        else price(pulse.priceUsd)

    fun priceIdr(v: Double?): String {
        if (v == null) return "—"
        return when {
            v >= 100.0 -> idr.format(v)
            v >= 1.0 -> String.format(Locale.US, "Rp%.2f", v)
            v >= 0.01 -> String.format(Locale.US, "Rp%.4f", v)
            else -> String.format(Locale.US, "Rp%.6f", v)
        }
    }

    fun compactUsd(v: Double?): String {
        if (v == null) return "—"
        val a = abs(v)
        return when {
            a >= 1e9 -> String.format(Locale.US, "$%.2fB", v / 1e9)
            a >= 1e6 -> String.format(Locale.US, "$%.2fM", v / 1e6)
            a >= 1e3 -> String.format(Locale.US, "$%.1fK", v / 1e3)
            else -> usd.format(v)
        }
    }

    fun pct(v: Double?): String {
        if (v == null) return "—"
        val sign = if (v > 0) "+" else ""
        return String.format(Locale.US, "%s%.2f%%", sign, v)
    }

    /** Plain-language read of a 24h move, for non-traders. */
    fun plainMove(symbol: String, pct: Double?): String {
        if (pct == null) return "$symbol: no 24h data right now."
        val a = abs(pct)
        val dir = if (pct >= 0) "up" else "down"
        return when {
            a < 1 -> "$symbol is flat today (${pct(pct)} in 24h)."
            a < 5 -> "$symbol is $dir a little today (${pct(pct)} in 24h)."
            a < 15 -> "$symbol is moving: $dir ${pct(pct)} in 24h."
            else -> "$symbol is swinging hard: $dir ${pct(pct)} in 24h. Careful."
        }
    }
}
