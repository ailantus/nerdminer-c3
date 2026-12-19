package com.alse.nerdminer

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Havuzun REST API'sinden canlı veri: BTC adresine göre havuzda çalışan cihazlar.
 *
 *   GET /api/client/{btcAddress}
 *     -> {"bestDifficulty":..,"workersCount":5,
 *         "workers":[{"sessionId","name","bestDifficulty","hashRate","startTime","lastSeen"}, ..]}
 *
 * Birincil erişim doğrudan havuz IPs'i üzerinden:
 *   https://54.215.229.72/api/client/{addr}   (Host: solobtc.nmminer.com başlığı ile)
 *
 * IP üzerinden Traefik kendi varsayılan (self-signed) sertifikasını sunduğu için
 * bu yolda sertifika doğrulaması gevşetilir; IP çalışmazsa otomatik olarak
 * `https://solobtc.nmminer.com` (aynı sunucu) denenir.
 */
data class PoolWorker(
    val sessionId: String,
    val name: String,
    val bestDifficulty: Double,
    val hashRate: Double,
    val startTime: String,
    val lastSeen: String,
)

data class PoolClient(
    val address: String,
    val bestDifficulty: Double,
    val workersCount: Int,
    val workers: List<PoolWorker>,
)

object PoolApi {
    const val IP = "54.215.229.72"
    const val HOST = "solobtc.nmminer.com"
    const val BASE = "https://$IP"

    init {
        // "Host" başlığı Java'da kısıtlıdır; IP ile erişim için açmak gerekir.
        // HttpURLConnection sınıfı ilk kez yüklenmeden önce ayarlanmalı.
        try {
            System.setProperty("http.allowRestrictedHeaders", "true")
        } catch (_: Exception) {
        }
    }

    private val trustAllManagers = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })

    private fun getFrom(urlStr: String, host: String?, insecure: Boolean): JSONObject {
        val raw = URL(urlStr).openConnection()
        val conn = raw as HttpURLConnection
        if (raw is HttpsURLConnection && insecure) {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, trustAllManagers, SecureRandom())
            raw.sslSocketFactory = ctx.socketFactory
            raw.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = host == null
        conn.setRequestProperty("User-Agent", "NerdMinerBLE/1.0 (Android)")
        if (host != null) conn.setRequestProperty("Host", host)
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun get(path: String): JSONObject =
        try {
            getFrom("https://$IP$path", host = HOST, insecure = true)
        } catch (e: IOException) {
            Log.w("PoolApi", "IP ($IP) ile alınamadı, $HOST'a düşülüyor: ${e.message}")
            try {
                getFrom("https://$HOST$path", host = null, insecure = false)
            } catch (e2: IOException) {
                Log.e("PoolApi", "$path başarısız: ${e2.javaClass.simpleName}: ${e2.message}", e2)
                throw IOException("$path: ${e2.message ?: e2.javaClass.simpleName}")
            }
        }

    /** Hem sayı hem "0.52" gibi metin gelen alanlar için güvenli okuma. */
    private fun JSONObject.num(name: String): Double = when (val v = opt(name)) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    /** Havuzda verilen BTC adresine bağlı (çalışan) cihazlar. */
    suspend fun fetchWorkers(address: String): PoolClient = withContext(Dispatchers.IO) {
        val root = get("/api/client/$address")
        val list = root.optJSONArray("workers")
        val workers = buildList {
            if (list != null) {
                for (i in 0 until list.length()) {
                    val w = list.optJSONObject(i) ?: continue
                    add(
                        PoolWorker(
                            sessionId = w.optString("sessionId"),
                            name = w.optString("name"),
                            bestDifficulty = w.num("bestDifficulty"),
                            hashRate = w.num("hashRate"),
                            startTime = w.optString("startTime"),
                            lastSeen = w.optString("lastSeen"),
                        ),
                    )
                }
            }
        }
        PoolClient(
            address = address,
            bestDifficulty = root.num("bestDifficulty"),
            workersCount = root.optInt("workersCount", workers.size),
            workers = workers,
        )
    }
}
