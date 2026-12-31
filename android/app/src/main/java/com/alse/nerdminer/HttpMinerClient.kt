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

    // GitHub'daki derlenmiş firmware dosyaları (depo: ailantus/nerdminer-c3)
    const val GITHUB_RAW_FIRMWARE_BASE =
        "https://raw.githubusercontent.com/ailantus/nerdminer-c3/main/firmware/bin/"

    /** Çip adına (ESP32-C3 / ESP32 / ESP8266) göre gömülü asset adı. */
    fun assetForChip(chip: String): String = when {
        chip.contains("ESP8266", ignoreCase = true) -> "firmware_esp8266.bin"
        chip.contains("C3", ignoreCase = true) -> "firmware_c3.bin"
        chip.contains("ESP32", ignoreCase = true) -> "firmware.bin"
        else -> "firmware_c3.bin"
    }

    /** Çip adına göre GitHub'daki firmware dosyası / tam adresi. */
    fun githubFileForChip(chip: String): String = when {
        chip.contains("ESP8266", ignoreCase = true) -> "nerdminer-esp8266-firmware-v1.3.0.bin"
        chip.contains("C3", ignoreCase = true) -> "nerdminer-c3-firmware-v1.3.0.bin"
        else -> "nerdminer-esp32-firmware-v1.3.0.bin"
    }

    fun githubUrlForChip(chip: String): String = GITHUB_RAW_FIRMWARE_BASE + githubFileForChip(chip)

    /** Verilen URL'den ikili veri indirir (GitHub ham firmware). */
    suspend fun downloadBytes(url: String, timeoutMs: Int = 15000): ByteArray? =
        withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty("User-Agent", "NerdMinerBLE/1.0 (Android)")
                }
                try {
                    val code = conn.responseCode
                    if (code in 200..299) conn.inputStream.use { it.readBytes() } else null
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }

    suspend fun fetchStats(ip: String, timeoutMs: Int = 5000): MinerStats? = withContext(Dispatchers.IO) {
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

    /**
     * OTA firmware yükleme:
     *  1) Önce hızlı ham (binary) kanal: TCP 3233 → "OTABIN <boyut>\n" + firmware baytları
     *     (ESP32 WebServer'ın bayt-bayt multipart yüklemesinden çok daha güvenilir).
     *  2) Olmazsa HTTP multipart: POST http://<ip>/update (form alanı: "update").
     * Cihaz yüklemeyi bitirince kendini yeniden başlatır.
     * Dönüş: başarılı mı, açıklama mesajı.
     */
    suspend fun uploadFirmware(
        ip: String,
        bytes: ByteArray,
        filename: String,
        onProgress: (Int) -> Unit = {}
    ): Pair<Boolean, String> {
        val raw = uploadFirmwareRaw(ip, bytes, onProgress)
        if (raw.first) return raw
        // Ham kanal çalışmadıysa (eski firmware olabilir) HTTP /update denenir.
        val http = uploadFirmwareHttp(ip, bytes, filename, onProgress)
        return if (http.first) http
        else Pair(false, "ham: ${raw.second} · http: ${http.second}")
    }

    /**
     * Ham (binary) OTA: TCP 3233.
     * İstemci "OTABIN <bayt>\n" gönderir, ardından firmware gelir; cihaz
     * "OK OTA tamamlandi" (veya "HATA ...") ile yanıtlar.
     */
    suspend fun uploadFirmwareRaw(
        ip: String,
        bytes: ByteArray,
        onProgress: (Int) -> Unit = {}
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val host = normalize(ip)
        if (host.isEmpty()) return@withContext Pair(false, "IP adresi boş")
        if (bytes.isEmpty()) return@withContext Pair(false, "Firmware dosyası boş")
        var sock: java.net.Socket? = null
        try {
            sock = java.net.Socket()
            sock.tcpNoDelay = true
            sock.connect(java.net.InetSocketAddress(host, 3233), 5000)
            sock.soTimeout = 90000
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            out.write("OTABIN ${bytes.size}\n".toByteArray(Charsets.US_ASCII))
            var sent = 0
            val chunk = 2048
            var lastPct = -1
            while (sent < bytes.size) {
                val n = minOf(chunk, bytes.size - sent)
                out.write(bytes, sent, n)
                sent += n
                val pct = sent * 100 / bytes.size
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(pct)
                }
            }
            out.flush()
            val sb = StringBuilder()
            val buf = ByteArray(512)
            val deadline = System.currentTimeMillis() + 90000
            while (System.currentTimeMillis() < deadline) {
                val n = try {
                    inp.read(buf)
                } catch (e: java.net.SocketTimeoutException) {
                    -1
                }
                if (n < 0) break
                if (n > 0) {
                    sb.append(String(buf, 0, n, Charsets.UTF_8))
                    if (sb.contains("\n")) break
                }
            }
            val resp = sb.toString().trim()
            if (resp.startsWith("OK")) Pair(true, resp)
            else Pair(false, resp.ifEmpty { "yanıt yok" })
        } catch (e: Exception) {
            Pair(false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * HTTP multipart/form-data OTA: POST http://<ip>/update (form alanı: "update").
     */
    suspend fun uploadFirmwareHttp(
        ip: String,
        bytes: ByteArray,
        filename: String,
        onProgress: (Int) -> Unit = {}
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val host = normalize(ip)
        if (host.isEmpty()) return@withContext Pair(false, "IP adresi boş")
        if (bytes.isEmpty()) return@withContext Pair(false, "Firmware dosyası boş")

        val boundary = "----NerdMiner" + System.currentTimeMillis()
        val prefix = (
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"update\"; filename=\"${filename.replace("\"", "_")}\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val total = prefix.size + bytes.size + suffix.size

        val conn = try {
            (URL("http://$host/update").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 60000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Connection", "close")
                setFixedLengthStreamingMode(total)
            }
        } catch (e: Exception) {
            return@withContext Pair(false, "${e.javaClass.simpleName}: ${e.message}")
        }

        try {
            conn.outputStream.use { out ->
                out.write(prefix)
                var sent = 0
                val chunk = 4096
                var lastPct = -1
                while (sent < bytes.size) {
                    val n = minOf(chunk, bytes.size - sent)
                    out.write(bytes, sent, n)
                    sent += n
                    val pct = (sent * 100 / bytes.size)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
                out.write(suffix)
                out.flush()
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            if (code in 200..299) {
                Pair(true, "HTTP $code: ${text.take(300)}")
            } else {
                Pair(false, "HTTP $code: ${text.take(300)}")
            }
        } catch (e: Exception) {
            Pair(false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Telefonun yerel IPv4 adresi. WiFi (wlan*) arayüzü öncelikli; mobil veri
     * (rmnet/ccmni), VPN (tun/ppp) ve dummy arayüzler atlanır. 192.168.x.x
     * adresleri tercih edilir.
     */
    fun localIpv4(): String? {
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
        var best: String? = null
        var bestScore = -1
        for (iface in ifs) {
            if (!iface.isUp || iface.isLoopback) continue
            val name = (iface.name ?: "").lowercase()
            if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                name.startsWith("tun") || name.startsWith("ppp") ||
                name.startsWith("dummy") || name.startsWith("p2p") ||
                name.startsWith("v4-") || name.startsWith("clat")
            ) continue
            for (addr in iface.inetAddresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val h = addr.hostAddress ?: continue
                var score = 0
                if (name.startsWith("wlan")) score += 100
                if (h.startsWith("192.168.")) score += 50
                else if (h.startsWith("10.")) score += 10
                else if (h.startsWith("172.")) score += 5
                else continue
                if (score > bestScore) {
                    bestScore = score
                    best = h
                }
            }
        }
        return best
    }

    /** Bulunan kartlar için sabit sıralama: MAC adresi (yoksa IP) artan. */
    val CARD_ORDER: Comparator<FoundCard> =
        compareBy<FoundCard> { it.stats.mac.uppercase().ifEmpty { it.ip } }.thenBy { it.ip }

    /**
     * Tek geçiş tarama: yerel /24 ağındaki adreslere HTTP /stats dener.
     * Bulunan her kart [onFound] ile hemen bildirilir (listeye anında eklenebilir).
     */
    suspend fun scanOnce(
        timeoutMs: Int = 1500,
        concurrency: Int = 96,
        hosts: List<Int> = (1..254).toList(),
        onFound: suspend (FoundCard) -> Unit = {},
    ): List<FoundCard> = withContext(Dispatchers.IO) {
        val local = localIpv4() ?: return@withContext emptyList()
        val prefix = local.substringBeforeLast(".") + "."
        val semaphore = Semaphore(concurrency)
        val found = java.util.Collections.synchronizedList(ArrayList<FoundCard>())

        hosts.map { host ->
            async {
                semaphore.withPermit {
                    val ip = prefix + host
                    val stats = fetchStats(ip, timeoutMs = timeoutMs) ?: return@withPermit
                    if (stats.chip.isEmpty() && stats.mac.isEmpty()) return@withPermit
                    val card = FoundCard(ip = ip, stats = stats, online = true)
                    found.add(card)
                    try {
                        onFound(card)
                    } catch (_: Exception) {
                    }
                }
            }
        }.awaitAll()

        found.sortedWith(CARD_ORDER)
    }

    /**
     * Tek seferlik tam tarama (iki geçişli): ilk geçişte yanıt vermeyen adresler
     * daha uzun zaman aşımıyla tekrar denenir. Firmware sekmesindeki "Ağda Ara" kullanır.
     */
    suspend fun scanLocalSubnet(): List<FoundCard> = withContext(Dispatchers.IO) {
        val first = scanOnce(timeoutMs = 4000, concurrency = 64)
        val foundHosts = first.mapNotNull { it.ip.substringAfterLast(".").toIntOrNull() }.toSet()
        val missed = (1..254).filter { it !in foundHosts }
        if (missed.isEmpty()) return@withContext first
        val second = scanOnce(timeoutMs = 6000, concurrency = 64, hosts = missed)
        (first + second).distinctBy { it.ip }.sortedWith(CARD_ORDER)
    }

    /**
     * Bulunan kartların canlı verisini yeniler: her kartın /stats'ı tekrar okunur.
     * Ulaşılamayan kartların son verisi korunur, online=false yapılır.
     */
    suspend fun refreshFound(found: List<FoundCard>): List<FoundCard> = coroutineScope {
        found.map { card ->
            async {
                val st = fetchStats(card.ip, timeoutMs = 5000)
                if (st != null) {
                    card.copy(stats = st, online = true, lastUpdate = System.currentTimeMillis())
                } else {
                    card.copy(online = false)
                }
            }
        }.awaitAll()
    }
}
