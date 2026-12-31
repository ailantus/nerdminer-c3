package com.alse.nerdminer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alse.nerdminer.HttpMinerClient
import com.alse.nerdminer.MinerStats
import com.alse.nerdminer.usb.UsbPermissionHelper
import com.alse.nerdminer.usb.UsbPortItem
import com.alse.nerdminer.usb.UsbSerial
import com.alse.nerdminer.usb.UsbSerialTransport
import io.github.xerootg.esploader.CancelToken
import io.github.xerootg.esploader.EspDevice
import io.github.xerootg.esploader.EspLoader
import io.github.xerootg.esploader.EspLog
import io.github.xerootg.esploader.FlashPart
import io.github.xerootg.esploader.ProgressListener
import io.github.xerootg.esploader.ResetAfter
import io.github.xerootg.esploader.ResetMode
import io.github.xerootg.esploader.WriteFlashOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

private fun queryDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
    }
    return uri.lastPathSegment ?: "firmware.bin"
}

@Composable
fun FirmwareScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permission = remember { UsbPermissionHelper(context) }

    var ports by remember { mutableStateOf<List<UsbPortItem>>(emptyList()) }
    var transport by remember { mutableStateOf<UsbSerialTransport?>(null) }
    var connectedTitle by remember { mutableStateOf("") }
    var monitorJob by remember { mutableStateOf<Job?>(null) }
    var monitorActive by remember { mutableStateOf(false) }
    var flashing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var command by remember { mutableStateOf("") }
    var offsetHex by remember { mutableStateOf("10000") }
    var fileUri by remember { mutableStateOf<Uri?>(null) }
    var fileName by remember { mutableStateOf("Gömülü firmware (firmware.bin)") }
    var embeddedAsset by remember { mutableStateOf("firmware.bin") }
    var firmwareAsset by remember { mutableStateOf<ByteArray?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }

    // --- OTA (WiFi üzerinden firmware yükleme) ---
    val prefs = remember { context.getSharedPreferences("nerdminer", Context.MODE_PRIVATE) }
    var otaIp by remember { mutableStateOf(prefs.getString("http_ip", "") ?: "") }
    var otaStats by remember { mutableStateOf<MinerStats?>(null) }
    var otaScanning by remember { mutableStateOf(false) }
    var otaFound by remember { mutableStateOf<List<HttpMinerClient.FoundCard>>(emptyList()) }
    var otaBusy by remember { mutableStateOf(false) }
    var otaProgress by remember { mutableStateOf(0f) }
    var otaMessage by remember { mutableStateOf("") }
    var otaUri by remember { mutableStateOf<Uri?>(null) }
    var otaName by remember { mutableStateOf("") }
    // OTA firmware kaynağı: auto | esp32 | esp32c3 | esp8266 | github | file
    var otaSource by remember { mutableStateOf("auto") }

    val logFlow = remember { MutableStateFlow("") }
    val logText by logFlow.collectAsState()

    fun appendLog(s: String) {
        logFlow.update { (it + s).takeLast(20_000) }
    }

    fun refreshPorts() {
        ports = UsbSerial.list(context)
    }

    LaunchedEffect(Unit) {
        refreshPorts()
    }

    LaunchedEffect(embeddedAsset) {
        withContext(Dispatchers.IO) {
            try {
                val bytes = context.assets.open(embeddedAsset).readBytes()
                firmwareAsset = bytes
                appendLog("Gömülü firmware hazır: $embeddedAsset (${bytes.size} byte)\n")
            } catch (e: Exception) {
                firmwareAsset = null
                appendLog("Gömülü firmware bulunamadı ($embeddedAsset): ${e.message}\n")
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: Exception) {
            }
            fileUri = uri
            fileName = queryDisplayName(context, uri)
        }
    }

    fun openPort(item: UsbPortItem) {
        permission.request(item.device) { granted ->
            if (!granted) {
                appendLog("USB izni verilmedi\n")
                return@request
            }
            scope.launch(Dispatchers.IO) {
                try {
                    val t = UsbSerial.open(context, item, 115200)
                    withContext(Dispatchers.Main) {
                        transport?.close()
                        transport = t
                        connectedTitle = item.title
                        appendLog("Bağlandı: ${item.title}\n")
                    }
                } catch (e: Exception) {
                    appendLog("Port açılamadı: ${e.message}\n")
                }
            }
        }
    }

    fun disconnect() {
        monitorJob?.cancel()
        monitorJob = null
        monitorActive = false
        transport?.close()
        transport = null
        connectedTitle = ""
        appendLog("Bağlantı kapatıldı\n")
    }

    fun toggleMonitor() {
        if (monitorActive) {
            monitorJob?.cancel()
            monitorJob = null
            monitorActive = false
            return
        }
        val t = transport ?: return
        monitorActive = true
        monitorJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(1024)
            while (isActive) {
                try {
                    val n = t.read(buf, 100)
                    if (n > 0) appendLog(String(buf, 0, n, Charsets.UTF_8))
                } catch (e: Exception) {
                    appendLog("\n[monitör] ${e.message}\n")
                    break
                }
            }
            withContext(Dispatchers.Main) { monitorActive = false }
        }
    }

    fun sendCommand(cmd: String) {
        val t = transport ?: return
        scope.launch(Dispatchers.IO) {
            try {
                t.write((cmd + "\n").toByteArray())
                appendLog("> $cmd\n")
            } catch (e: Exception) {
                appendLog("Gönderme hatası: ${e.message}\n")
            }
        }
    }

    fun resetDevice() {
        if (transport == null) {
            appendLog("Önce bir porta bağlayın\n")
            return
        }
        sendCommand("reset")
        appendLog("Fabrika ayarlarına dönülüyor, cihaz yeniden başlatılacak...\n")
        if (!monitorActive) toggleMonitor()
    }

    fun flashFirmware() {
        val t = transport ?: return
        if (flashing) return
        scope.launch {
            monitorJob?.cancel()
            monitorJob = null
            monitorActive = false
            flashing = true
            progress = 0f
            withContext(Dispatchers.IO) {
                try {
                    val data = if (fileUri != null) {
                        context.contentResolver.openInputStream(fileUri!!)?.use { it.readBytes() }
                            ?: throw IOException("Dosya okunamadı")
                    } else {
                        firmwareAsset ?: throw IOException("Gömülü firmware yok")
                    }
                    val offset = offsetHex.trim().removePrefix("0x").toLong(16)
                    val name = if (fileUri != null) fileName else embeddedAsset
                    appendLog("Firmware: $name (${data.size} byte), offset 0x${offset.toString(16)}\n")

                    val logger = object : EspLog {
                        override fun info(message: String) {
                            appendLog("$message\n")
                        }

                        override fun warn(message: String) {
                            appendLog("UYARI: $message\n")
                        }

                        override fun error(message: String) {
                            appendLog("HATA: $message\n")
                        }
                    }

                    val loader = EspLoader(t, logger, CancelToken { false })
                    val device = EspDevice(loader)
                    appendLog("ROM bootloader'a bağlanılıyor...\n")
                    device.connect(ResetMode.DEFAULT, useStub = true, baud = 460800)
                    appendLog("Çip: ${device.chip.chipName}\n")

                    device.writeFlash(
                        listOf(FlashPart(offset, data, name)),
                        WriteFlashOptions(),
                        ProgressListener { done, total, desc ->
                            progress = if (total > 0) done.toFloat() / total.toFloat() else 0f
                            if (desc.isNotEmpty()) appendLog("$desc\n")
                        },
                    )
                    appendLog("Firmware yazıldı. Cihaz yeniden başlatılıyor...\n")
                    device.reset(ResetAfter.HARD_RESET)
                } catch (e: Exception) {
                    appendLog("Firmware hatası: ${e.message}\n")
                } finally {
                    withContext(Dispatchers.Main) { flashing = false }
                }
            }
        }
    }

    val otaFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            otaUri = uri
            otaName = queryDisplayName(context, uri)
            otaSource = "file"
        }
    }

    fun checkOtaCard() {
        val ip = otaIp.trim()
        if (ip.isEmpty()) {
            otaMessage = "Kart IP adresi girilmedi"
            return
        }
        scope.launch {
            otaMessage = "Kart bilgisi alınıyor: $ip"
            val st = HttpMinerClient.fetchStats(ip)
            if (st != null) {
                otaStats = st
                otaMessage = "Kart bulundu: ${st.chip} · firmware v${st.firmware}"
                prefs.edit().putString("http_ip", ip).apply()
            } else {
                otaStats = null
                otaMessage = "Cihaza ulaşılamadı: $ip (aynı WiFi'de misiniz?)"
            }
        }
    }

    fun findOtaCards() {
        if (otaScanning) return
        otaScanning = true
        otaFound = emptyList()
        otaMessage = "Ağdaki kartlar aranıyor…"
        scope.launch {
            val found = HttpMinerClient.scanLocalSubnet()
            otaScanning = false
            otaFound = found
            otaMessage = if (found.isEmpty()) {
                "Ağda kart bulunamadı. Kart açık ve aynı WiFi'de mi?"
            } else {
                "${found.size} kart bulundu – seçmek için karta dokunun"
            }
        }
    }

    fun uploadOta() {
        val ip = otaIp.trim()
        if (ip.isEmpty()) {
            otaMessage = "Kart IP adresi girilmedi"
            return
        }
        if (otaBusy) return
        otaBusy = true
        otaProgress = 0f
        otaMessage = "OTA hazırlanıyor…"
        scope.launch {
            try {
                val (data, name) = withContext(Dispatchers.IO) {
                    if (otaSource == "file" && otaUri == null) {
                        throw IOException("Dosya seçilmedi – 'Dosya' kaynağından bir .bin dosyası seçin")
                    }
                    if (otaSource == "file" && otaUri != null) {
                        val b = context.contentResolver.openInputStream(otaUri!!)?.use { it.readBytes() }
                            ?: throw IOException("Dosya okunamadı")
                        Pair(b, otaName.ifBlank { "firmware.bin" })
                    } else {
                        // Kartın çipini öğren (ESP32-C3 / ESP32 / ESP8266)
                        val st = otaStats ?: HttpMinerClient.fetchStats(ip)
                        if (st != null) otaStats = st
                        val chip = st?.chip ?: ""
                        if (otaSource == "auto" && st == null) {
                            throw IOException("Kart bilgisi alınamadı: $ip – önce Kontrol'e basın ya da kaynağı seçin")
                        }
                        when (otaSource) {
                            "github" -> {
                                val url = HttpMinerClient.githubUrlForChip(chip)
                                val b = HttpMinerClient.downloadBytes(url)
                                    ?: throw IOException("GitHub'dan indirilemedi: $url")
                                Pair(b, HttpMinerClient.githubFileForChip(chip))
                            }
                            "esp32" -> Pair(context.assets.open("firmware.bin").readBytes(), "firmware.bin")
                            "esp32c3" -> Pair(context.assets.open("firmware_c3.bin").readBytes(), "firmware_c3.bin")
                            "esp8266" -> Pair(context.assets.open("firmware_esp8266.bin").readBytes(), "firmware_esp8266.bin")
                            else -> {
                                // auto: kartın çipine göre gömülü imaj
                                val asset = HttpMinerClient.assetForChip(chip)
                                Pair(context.assets.open(asset).readBytes(), asset)
                            }
                        }
                    }
                }
                appendLog("[OTA] Yükleniyor: $name (${data.size} bayt) → $ip\n")
                val (ok, msg) = HttpMinerClient.uploadFirmware(ip, data, name) { pct ->
                    otaProgress = pct / 100f
                }
                if (ok) {
                    otaProgress = 1f
                    otaMessage = "OTA tamamlandı! Cihaz yeniden başlatılıyor…"
                    appendLog("[OTA] Başarılı: $msg\n")
                    // Cihaz yeniden başladıktan sonra yeni sürümü sorgula
                    delay(9000)
                    val st2 = HttpMinerClient.fetchStats(ip)
                    if (st2 != null) {
                        otaStats = st2
                        otaMessage = "Güncellendi: firmware v${st2.firmware} (${st2.chip})"
                        appendLog("[OTA] Cihazdaki yeni sürüm: v${st2.firmware}\n")
                    } else {
                        otaMessage = "OTA gönderildi; cihaz yeniden başlıyor, birkaç saniye sonra Kontrol'e basın."
                    }
                } else {
                    otaMessage = "OTA hatası: $msg"
                    appendLog("[OTA] Hata: $msg\n")
                }
            } catch (e: Exception) {
                otaMessage = "OTA hatası: ${e.javaClass.simpleName}: ${e.message}"
                appendLog("[OTA] Hata: ${e.javaClass.simpleName}: ${e.message}\n")
            } finally {
                otaBusy = false
            }
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("USB / Firmware", style = MaterialTheme.typography.titleLarge)
        Text(
            "OTA ile WiFi üzerinden firmware yükleyebilir veya ESP32-C3'ü USB-OTG kablosuyla " +
                "telefona bağlayıp seri konsol komutları gönderebilirsiniz.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ---- OTA (WiFi) firmware yükleme ----
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("OTA ile Firmware Yükle (WiFi)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(
                    "Kartın IP adresini girin veya ağda arayın. Firmware, kartın /update ucuna HTTP ile " +
                        "gönderilir; cihaz kendini yeniden başlatır. Ayarlar (WiFi/cüzdan/havuz) korunur.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = otaIp,
                        onValueChange = { otaIp = it },
                        label = { Text("Kart IP") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { checkOtaCard() }, enabled = !otaBusy) { Text("Kontrol") }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { findOtaCards() },
                        enabled = !otaScanning && !otaBusy,
                    ) { Text(if (otaScanning) "Taranıyor…" else "Ağda Ara") }
                    OutlinedButton(
                        onClick = { otaFilePicker.launch(arrayOf("*/*")) },
                        enabled = !otaBusy,
                    ) { Text("Dosya Seç") }
                }

                val ost = otaStats
                if (ost != null) {
                    Text(
                        "Kart: ${ost.chip.ifBlank { "?" }} · Yazılım: v${ost.firmware.ifBlank { "?" }} · " +
                            "MAC: ${ost.mac.ifBlank { "?" }}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Durum: ${ost.stateLabel} · Havuz: ${ost.pool.ifEmpty { "-" }} " +
                            (if (ost.poolConnected) "(bağlı)" else "(bağlı değil)"),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (otaFound.isNotEmpty()) {
                    Text(
                        "Bulunan kartlar (${otaFound.size}) – seçmek için dokunun:",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    for (card in otaFound) {
                        Card(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    otaIp = card.ip
                                    otaStats = card.stats
                                    otaFound = emptyList()
                                    otaMessage = "Kart seçildi: ${card.ip}"
                                    prefs.edit().putString("http_ip", card.ip).apply()
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            ),
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text(
                                    "${card.ip} · ${card.stats.chip.ifBlank { "?" }} · " +
                                        "v${card.stats.firmware.ifBlank { "?" }}",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    "${card.stats.mac} · ${card.stats.stateLabel} · " +
                                        String.format(Locale.US, "%.1f", card.stats.hashrateKh) +
                                        " kH/s · pay ${card.stats.valids}/${card.stats.shares}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                Text(
                    "Firmware kaynağı:",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val otaSources = listOf(
                        "auto" to "Otomatik",
                        "esp32" to "ESP32",
                        "esp32c3" to "ESP32-C3",
                        "esp8266" to "ESP8266",
                        "github" to "GitHub",
                        "file" to "Dosya"
                    )
                    for ((srcKey, srcLabel) in otaSources) {
                        FilterChip(
                            selected = otaSource == srcKey,
                            onClick = {
                                if (srcKey == "file") {
                                    otaFilePicker.launch(arrayOf("*/*"))
                                } else {
                                    otaUri = null
                                    otaName = ""
                                    otaSource = srcKey
                                }
                            },
                            label = { Text(srcLabel, fontSize = 11.sp) },
                        )
                    }
                }
                Text(
                    when (otaSource) {
                        "github" ->
                            "GitHub: ${HttpMinerClient.GITHUB_RAW_FIRMWARE_BASE} – kartın çipine göre " +
                                "ESP32-C3 / ESP32 / ESP8266 dosyası indirilir"
                        "esp32" -> "Gömülü: firmware.bin (ESP32)"
                        "esp32c3" -> "Gömülü: firmware_c3.bin (ESP32-C3)"
                        "esp8266" -> "Gömülü: firmware_esp8266.bin (ESP8266)"
                        "file" -> "Seçilen dosya: ${otaName.ifEmpty { "henüz seçilmedi" }}"
                        else ->
                            "Gömülü, kartın çipine göre otomatik (ESP32-C3 / ESP32 / ESP8266)" +
                                (otaStats?.let { " – algılanan: ${it.chip}" } ?: "")
                    },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                LinearProgressIndicator(
                    progress = { otaProgress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { uploadOta() },
                    enabled = !otaBusy && otaIp.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (otaBusy) "OTA Yükleniyor… %${(otaProgress * 100).toInt()}"
                        else "OTA ile Yükle"
                    )
                }
                if (otaMessage.isNotEmpty()) {
                    val isError = otaMessage.contains("hata", ignoreCase = true) ||
                        otaMessage.contains("ulaşılamadı", ignoreCase = true) ||
                        otaMessage.contains("bulunamadı", ignoreCase = true)
                    Text(
                        otaMessage,
                        fontSize = 12.sp,
                        color = if (isError) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { refreshPorts() }) { Text("Portları Yenile") }
            if (transport != null) {
                OutlinedButton(onClick = { disconnect() }) { Text("Bağlantıyı Kes") }
            }
        }

        if (ports.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    "USB seri cihaz bulunamadı. OTG kablosunu ve cihazın açık olduğunu kontrol edin.",
                    Modifier.padding(14.dp),
                    fontSize = 13.sp,
                )
            }
        }

        ports.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("Port ${item.port.portNumber}", fontSize = 11.sp)
                    }
                    Button(onClick = { openPort(item) }) { Text("Bağlan") }
                }
            }
        }

        if (transport != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bağlı: $connectedTitle", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { toggleMonitor() }) {
                            Text(if (monitorActive) "Monitörü Durdur" else "Monitörü Başlat")
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = command,
                            onValueChange = { command = it },
                            label = { Text("Seri komut") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                sendCommand(command)
                                command = ""
                            },
                            enabled = command.isNotBlank(),
                        ) { Text("Gönder") }
                    }
                    Text(
                        "Örnek: wifi EvWiFi|şifre, addr bc1..., pool host|port, apply",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("USB ile Firmware Yükle", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Gömülü firmware seç (hepsi yeni OTA destekli):",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val embeddedOptions = listOf(
                            "firmware.bin" to "ESP32",
                            "firmware_c3.bin" to "ESP32-C3",
                            "firmware_esp8266.bin" to "ESP8266"
                        )
                        for ((asset, chipLabel) in embeddedOptions) {
                            FilterChip(
                                selected = fileUri == null && embeddedAsset == asset,
                                onClick = {
                                    fileUri = null
                                    embeddedAsset = asset
                                    offsetHex = if (asset == "firmware_esp8266.bin") "0" else "10000"
                                },
                                label = { Text(chipLabel, fontSize = 11.sp) },
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = offsetHex,
                            onValueChange = { offsetHex = it },
                            label = { Text("Offset (hex)") },
                            singleLine = true,
                            modifier = Modifier.width(160.dp),
                        )
                        OutlinedButton(
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                        ) { Text("Dosya Seç") }
                    }
                    Text(
                        if (fileUri != null) fileName else "Gömülü firmware: $embeddedAsset",
                        fontSize = 12.sp,
                    )
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { flashFirmware() },
                        enabled = !flashing,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (flashing) "Yükleniyor..." else "Firmware Yükle") }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Cihazı Sıfırla", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Fabrika ayarlarına döndürür: WiFi, cüzdan, havuz ve madencilik " +
                            "ayarları varsayılanlara döner, cihaz yeniden başlatılır.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = { showResetConfirm = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Fabrika Ayarlarına Dön") }
                }
            }
        }

        if (showResetConfirm) {
            AlertDialog(
                onDismissRequest = { showResetConfirm = false },
                title = { Text("Cihazı sıfırla?") },
                text = {
                    Text(
                        "WiFi, cüzdan, havuz ve madencilik ayarları fabrika varsayılanlarına " +
                            "dönecek. Bu işlem geri alınamaz. Devam edilsin mi?",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showResetConfirm = false
                            resetDevice()
                        },
                    ) { Text("Sıfırla", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { showResetConfirm = false }) { Text("Vazgeç") }
                },
            )
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Günlük", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .background(Color(0xFF101010))
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        logText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFF00FF66),
                    )
                }
            }
        }
    }
}
