package com.alse.nerdminer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Havuzun public REST API'sinden canlı veri.
 *
 * 54.215.229.72 = solobtc.nmminer.com (public-pool fork).
 *   GET /api/pool   -> havuz hashrate, madenci sayısı, bulunan bloklar, ücret
 *   GET /api/network -> blok yüksekliği, ağ zorluğu, ağ hashrate, sonraki blok
 */
data class PoolLive(
    val blockHeight: Long,
    val nextHeight: Long,
    val networkDifficulty: Double,
    val nextDifficulty: Double,
    val networkHashPs: Double,
    val bits: String,
    val pooledTx: Long,
    val poolHashRate: Double,
    val totalMiners: Int,
    val blocksFound: Int,
    val fee: Double,
)

object PoolApi {
    const val BASE = "https://solobtc.nmminer.com"

    private fun get(path: String): JSONObject {
        val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            // Havuz API'si telefondan ~6 sn sürebiliyor; zaman aşımını geniş tut.
            connectTimeout = 10000
            readTimeout = 20000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "NerdMinerBLE/1.0 (Android)")
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text)
        } catch (e: IOException) {
            Log.e("PoolApi", "$path başarısız: ${e.javaClass.simpleName}: ${e.message}", e)
            throw IOException("$path: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    suspend fun fetch(): PoolLive = withContext(Dispatchers.IO) {
        val net = get("/api/network")
        val pool = get("/api/pool")
        val next = net.optJSONObject("next")
        PoolLive(
            blockHeight = net.optLong("blocks"),
            nextHeight = next?.optLong("height") ?: 0L,
            networkDifficulty = net.optDouble("difficulty", 0.0),
            nextDifficulty = next?.optDouble("difficulty", 0.0) ?: 0.0,
            networkHashPs = net.optDouble("networkhashps", 0.0),
            bits = net.optString("bits"),
            pooledTx = net.optLong("pooledtx"),
            poolHashRate = pool.optDouble("totalHashRate", 0.0),
            totalMiners = pool.optInt("totalMiners"),
            blocksFound = pool.optJSONArray("blocksFound")?.length() ?: 0,
            fee = pool.optDouble("fee", 0.0),
        )
    }
}
