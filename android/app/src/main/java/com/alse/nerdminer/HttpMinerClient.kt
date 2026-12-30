package com.alse.nerdminer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder

/**
 * ESP8266 (BLE'siz) kartlar için HTTP takip istemcisi.
 * Cihazın /stats ucu BLE ile aynı JSON'u döner, /cmd?c=... komutları çalıştırır.
 */
object HttpMinerClient {

    /** Ağda bulunan bir kart ve son okunan canlı verisi. */
    data class FoundCard(
        val ip: String,
        val stats: MinerStats,
        val online: Boolean = true,
        val lastUpdate: Long = System.currentTimeMillis()
    )

    private fun normalize(ip: String): String {
        var s = ip.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (s.contains("/")) s = s.substringBefore("/")
        return s
    }

    private fun getText(url: String, timeoutMs: Int = 4000): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
        conn.disconnect()
        if (code in 200..299) text else null
    }.getOrNull()

    suspend fun fetchStats(ip: String, timeoutMs: Int = 4000): MinerStats? = withContext(Dispatchers.IO) {
        val host = normalize(ip)
        if (host.isEmpty()) return@withContext null
        val text = getText("http://$host/stats", timeoutMs) ?: return@withContext null
        MinerStats.fromJson(text)
    }

    suspend fun sendCommand(ip: String, command: String): String? = withContext(Dispatchers.IO) {
        val host = normalize(ip)
        if (host.isEmpty()) return@withContext null
        val enc = URLEncoder.encode(command, "UTF-8")
        getText("http://$host/cmd?c=$enc")
    }

    /** Telefonun kendi IPv4 adresi (örn. 192.168.1.118). */
    fun localIpv4(): String? {
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in ifs) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val h = addr.hostAddress ?: continue
                    if (h.startsWith("192.168.") || h.startsWith("10.") ||
                        h.startsWith("172.16.") || h.startsWith("172.17.") ||
                        h.startsWith("172.18.") || h.startsWith("172.19.") ||
                        h.startsWith("172.2") || h.startsWith("172.30.") ||
                        h.startsWith("172.31.")
                    ) {
                        return h
                    }
                }
            }
        }
        return null
    }

    /**
     * Yerel /24 ağını tarar; /stats yanıtı veren tüm NerdMiner kartlarını
     * (IP + o anki istatistik) liste olarak döner. ESP8266 çipliler önce gelir.
     */
    suspend fun scanLocalSubnet(): List<FoundCard> = withContext(Dispatchers.IO) {
        val local = localIpv4() ?: return@withContext emptyList()
        val prefix = local.substringBeforeLast(".") + "."
        val semaphore = Semaphore(32)

        val candidates = (1..254).map { host ->
            async {
                semaphore.withPermit {
                    val ip = prefix + host
                    val stats = fetchStats(ip, timeoutMs = 1500)
                    if (stats != null && (stats.chip.isNotEmpty() || stats.mac.isNotEmpty())) {
                        FoundCard(ip = ip, stats = stats, online = true)
                    } else {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()

        candidates.sortedWith(
            compareByDescending<FoundCard> {
                it.stats.chip.contains("ESP8266", ignoreCase = true)
            }.thenBy { it.ip }
        )
    }

    /**
     * Bulunan kartların canlı verisini yeniler: her kartın /stats'ı tekrar okunur.
     * Ulaşılamayan kartların son verisi korunur, online=false yapılır.
     */
    suspend fun refreshFound(found: List<FoundCard>): List<FoundCard> = coroutineScope {
        found.map { card ->
            async {
                val st = fetchStats(card.ip, timeoutMs = 1500)
                if (st != null) {
                    card.copy(stats = st, online = true, lastUpdate = System.currentTimeMillis())
                } else {
                    card.copy(online = false)
                }
            }
        }.awaitAll()
    }
}
