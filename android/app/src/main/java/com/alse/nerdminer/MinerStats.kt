package com.alse.nerdminer

import org.json.JSONObject

/**
 * Cihazdan BLE üzerinden gelen tek satırlık JSON istatistiği.
 *
 * Örnek:
 * {"hr":12.34,"sh":5,"vd":0,"bd":16.2,"tm":42,"kh":123456,"mh":3,"up":3600,
 *  "state":2,"pool":"pool.nerdminer.io:3333","addr":"bc1q...","rssi":-60,
 *  "ip":"192.168.1.20","t":31.5}
 */
data class MinerStats(
    val hashrateKh: Double = 0.0,
    val shares: Long = 0,
    val valids: Long = 0,
    val bestDiff: Double = 0.0,
    val templates: Long = 0,
    val totalKHashes: Long = 0,
    val totalMHashes: Long = 0,
    val upTimeSec: Long = 0,
    val state: Int = 0,
    val pool: String = "",
    val address: String = "",
    val ssid: String = "",
    val rssi: Int = 0,
    val ip: String = "",
    val temperature: Double = 0.0,
    val name: String = "NerdMiner-C3",
    val firmware: String = "",
    val chip: String = "",
    val mac: String = "",
    val miningEnabled: Boolean = true,
    val telegramEnabled: Boolean = false,
    val poolConnected: Boolean = false,
    val poolDifficulty: Double = 0.0,
    val rejects: Long = 0,
    val blocks: Long = 0,
    val freeHeap: Long = 0,
) {
    val stateLabel: String
        get() = when (state) {
            0 -> "Yapılandırma bekliyor"
            1 -> "Bağlanıyor"
            2 -> "Madencilik yapıyor"
            else -> "Bilinmiyor"
        }

    companion object {
        fun fromJson(line: String): MinerStats? = runCatching {
            val o = JSONObject(line)
            MinerStats(
                hashrateKh = o.optDouble("hr", 0.0),
                shares = o.optLong("sh"),
                valids = o.optLong("vd"),
                bestDiff = o.optDouble("bd", 0.0),
                templates = o.optLong("tm"),
                totalKHashes = o.optLong("kh"),
                totalMHashes = o.optLong("mh"),
                upTimeSec = o.optLong("up"),
                state = o.optInt("state"),
                pool = o.optString("pool"),
                address = o.optString("addr"),
                ssid = o.optString("ssid"),
                rssi = o.optInt("rssi"),
                ip = o.optString("ip"),
                temperature = o.optDouble("t", 0.0),
                name = o.optString("name", "NerdMiner-C3").ifBlank { "NerdMiner-C3" },
                firmware = o.optString("fw"),
                chip = o.optString("chip"),
                mac = o.optString("mac"),
                miningEnabled = o.optInt("mn", 1) != 0,
                telegramEnabled = o.optInt("tg", 0) != 0,
                poolConnected = o.optInt("pc", 0) != 0,
                poolDifficulty = o.optDouble("pd", 0.0),
                rejects = o.optLong("rj"),
                blocks = o.optLong("bl"),
                freeHeap = o.optLong("hp"),
            )
        }.getOrNull()
    }
}

fun formatUptime(sec: Long): String {
    val d = sec / 86400
    val h = (sec % 86400) / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return when {
        d > 0 -> "${d}g ${h}s ${m}dk"
        h > 0 -> "${h}s ${m}dk ${s}sn"
        else -> "${m}dk ${s}sn"
    }
}

fun formatDiff(diff: Double): String = when {
    diff >= 1_000_000 -> String.format(java.util.Locale.US, "%.2f M", diff / 1_000_000)
    diff >= 1_000 -> String.format(java.util.Locale.US, "%.2f K", diff / 1_000)
    diff >= 1.0 -> String.format(java.util.Locale.US, "%.2f", diff)
    diff >= 0.0001 -> String.format(java.util.Locale.US, "%.4f", diff)
    diff > 0.0 -> String.format(java.util.Locale.US, "%.2e", diff)
    else -> "0"
}
