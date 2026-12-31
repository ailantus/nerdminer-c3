package com.alse.nerdminer.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.alse.nerdminer.BleClient
import com.alse.nerdminer.HttpMinerClient
import com.alse.nerdminer.R
import com.alse.nerdminer.BleDevice
import com.alse.nerdminer.BleState
import com.alse.nerdminer.MinerStats
import com.alse.nerdminer.PoolApi
import com.alse.nerdminer.PoolClient
import com.alse.nerdminer.PoolWorker
import com.alse.nerdminer.formatDiff
import com.alse.nerdminer.formatUptime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private fun requiredBlePermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NerdMinerApp(ble: BleClient) {
    val context = LocalContext.current
    val adapter = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }
    val permissions = remember { requiredBlePermissions() }
    var hasPermissions by remember {
        mutableStateOf(
            permissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        )
    }
    var bluetoothEnabled by remember { mutableStateOf(adapter?.isEnabled == true) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasPermissions = permissions.all {
            result[it] == true ||
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { bluetoothEnabled = adapter?.isEnabled == true }

    LaunchedEffect(Unit) {
        if (!hasPermissions) permissionLauncher.launch(permissions)
    }

    val devices by ble.devices.collectAsState()
    val scanning by ble.scanning.collectAsState()
    val state by ble.state.collectAsState()
    val stats by ble.stats.collectAsState()
    val message by ble.message.collectAsState()

    // --- HTTP (WiFi/IP) takip: ESP8266 gibi BLE'siz kartlar için ---
    val prefs = remember { context.getSharedPreferences("nerdminer", Context.MODE_PRIVATE) }
    var httpIp by remember { mutableStateOf(prefs.getString("http_ip", "192.168.1.212") ?: "192.168.1.212") }
    var httpConnected by remember { mutableStateOf(false) }
    var httpStats by remember { mutableStateOf<MinerStats?>(null) }
    var httpError by remember { mutableStateOf<String?>(null) }
    var httpScanning by remember { mutableStateOf(false) }
    var httpFound by remember { mutableStateOf<List<HttpMinerClient.FoundCard>>(emptyList()) }
    val httpScope = rememberCoroutineScope()
    val httpFoundLatest = rememberUpdatedState(httpFound)

    LaunchedEffect(httpConnected) {
        if (!httpConnected) return@LaunchedEffect
        while (true) {
            val s = HttpMinerClient.fetchStats(httpIp)
            if (s != null) {
                httpStats = s
                httpError = null
            } else {
                httpError = "Cihaza ulaşılamadı: $httpIp (aynı WiFi'de misiniz?)"
            }
            delay(3000)
        }
    }

    // Bulunan kartlar listesi canlı kalsın: 3 saniyede bir /stats yenilenir.
    LaunchedEffect(httpConnected, httpScanning) {
        if (httpConnected || httpScanning) return@LaunchedEffect
        while (true) {
            delay(3000)
            val cur = httpFoundLatest.value
            if (!httpConnected && !httpScanning && cur.isNotEmpty()) {
                httpFound = HttpMinerClient.refreshFound(cur)
            }
        }
    }

    var tab by remember { mutableStateOf(0) }

    Scaffold(
        topBar = { TopAppBar(title = { Text("NerdMiner BLE") }) }
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            TabRow(selectedTabIndex = tab) {
                Tab(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(painterResource(R.drawable.ic_tab_ble), contentDescription = "BLE") }
                )
                Tab(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(painterResource(R.drawable.ic_tab_wifi), contentDescription = "WiFi") }
                )
                Tab(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(painterResource(R.drawable.ic_tab_pool), contentDescription = "Havuz") }
                )
                Tab(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.Build, contentDescription = "Firmware / USB") }
                )
            }
            when (tab) {
                0 -> Column(Modifier.fillMaxSize().padding(16.dp)) {
                    when {
                        !hasPermissions -> InfoCard(
                            message = "Bluetooth taraması için izin gerekli.",
                            actionLabel = "İzin ver",
                        ) { permissionLauncher.launch(permissions) }

                        adapter == null -> InfoCard("Bu cihazda Bluetooth LE bulunamadı.")

                        !bluetoothEnabled -> InfoCard(
                            message = "Bluetooth kapalı.",
                            actionLabel = "Aç",
                        ) {
                            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                        }

                        state is BleState.Ready -> StatsScreen(
                            stats = stats,
                            message = message,
                            onRefresh = { ble.requestStats() },
                            onDisconnect = { ble.disconnect() },
                            onSend = { ble.sendCommand(it) },
                        )

                        state is BleState.Connecting || state is BleState.Discovering ->
                            InfoCard(statusText(state))

                        else -> BleScanScreen(
                            devices = devices,
                            scanning = scanning,
                            state = state,
                            onScan = { ble.startScan() },
                            onConnect = { ble.connect(it) },
                        )
                    }
                }

                1 -> Column(Modifier.fillMaxSize().padding(16.dp)) {
                    if (httpConnected) {
                        StatsScreen(
                            stats = httpStats,
                            message = httpError,
                            onRefresh = {
                                httpScope.launch {
                                    httpStats = HttpMinerClient.fetchStats(httpIp) ?: httpStats
                                }
                            },
                            onDisconnect = {
                                httpConnected = false
                                httpStats = null
                                httpError = null
                            },
                            onSend = { cmd ->
                                httpScope.launch {
                                    if (cmd == "stats") {
                                        httpStats = HttpMinerClient.fetchStats(httpIp) ?: httpStats
                                    } else {
                                        HttpMinerClient.sendCommand(httpIp, cmd)
                                        delay(800)
                                        httpStats = HttpMinerClient.fetchStats(httpIp) ?: httpStats
                                    }
                                }
                            },
                        )
                    } else {
                        WifiScreen(
                            httpError = httpError,
                            httpScanning = httpScanning,
                            httpFound = httpFound,
                            onHttpSelect = { ip ->
                                httpIp = ip
                                prefs.edit().putString("http_ip", ip).apply()
                                httpFound = emptyList()
                                httpError = null
                                httpConnected = true
                            },
                            onHttpAutoFind = {
                                if (!httpScanning) {
                                    httpScanning = true
                                    httpError = null
                                    httpFound = emptyList()
                                    httpScope.launch {
                                        val found = HttpMinerClient.scanLocalSubnet()
                                        httpScanning = false
                                        httpFound = found
                                        if (found.isEmpty()) {
                                            httpError = "Ağda kart bulunamadı. Kart açık ve aynı WiFi'de mi?"
                                        }
                                    }
                                }
                            },
                        )
                    }
                }

                2 -> Column(Modifier.fillMaxSize().padding(16.dp)) {
                    val activeStats: MinerStats? = when {
                        state is BleState.Ready -> stats
                        httpConnected -> httpStats
                        else -> null
                    }
                    val source: String? = when {
                        state is BleState.Ready -> "BLE"
                        httpConnected -> "WiFi / HTTP"
                        else -> null
                    }
                    HavuzScreen(stats = activeStats, source = source)
                }

                else -> FirmwareScreen()
            }
        }
    }
}

private fun statusText(state: BleState): String = when (state) {
    BleState.Connecting -> "Cihaza bağlanılıyor…"
    BleState.Discovering -> "BLE servisleri aranıyor…"
    BleState.Ready -> "Bağlı"
    BleState.Disconnected -> "Bağlantı kesildi"
    is BleState.Error -> state.message
}

@Composable
private fun BleScanScreen(
    devices: List<BleDevice>,
    scanning: Boolean,
    state: BleState,
    onScan: () -> Unit,
    onConnect: (BleDevice) -> Unit,
) {
    // Tüm ekran tek bir LazyColumn içindedir: uzun listeler rahatça aşağı kaydırılır.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "ble-scan") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onScan, enabled = !scanning) {
                    Text(if (scanning) "Taranıyor…" else "Tara")
                }
                if (state is BleState.Error) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        state.message,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 13.sp,
                    )
                }
            }
        }

        if (devices.isEmpty()) {
            item(key = "ble-empty") {
                if (scanning) {
                    InfoCard("Taranıyor… kartlar listelenecek.")
                } else {
                    InfoCard("Henüz cihaz bulunamadı. Kart açıkken “Tara”ya basın.")
                }
            }
        } else {
            item(key = "ble-header") {
                Text(
                    "BLE ile bulunan kartlar (${devices.size}) – bağlanmak için dokunun:",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(devices, key = { "ble-${it.address}" }) { device ->
                BleDeviceCard(device = device, onConnect = onConnect)
            }
        }
    }
}

@Composable
private fun WifiScreen(
    httpError: String?,
    httpScanning: Boolean,
    httpFound: List<HttpMinerClient.FoundCard>,
    onHttpSelect: (String) -> Unit,
    onHttpAutoFind: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "wifi-scan") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onHttpAutoFind, enabled = !httpScanning) {
                    Text(if (httpScanning) "Taranıyor…" else "Tara")
                }
                if (httpScanning) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "Ağdaki kartlar aranıyor…",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (httpError != null) {
            item(key = "wifi-error") {
                Text(httpError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }

        if (httpFound.isNotEmpty()) {
            item(key = "wifi-header") {
                Text(
                    "WiFi ile bulunan kartlar (${httpFound.size}) – canlı veri · bağlanmak için dokunun:",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(httpFound, key = { "http-${it.ip}" }) { card ->
                HttpFoundCard(card = card, onSelect = onHttpSelect)
            }
        } else if (!httpScanning) {
            item(key = "wifi-empty") {
                InfoCard("WiFi'de kart bulmak için “Tara”ya basın.")
            }
        }
    }
}

@Composable
private fun HttpFoundCard(card: HttpMinerClient.FoundCard, onSelect: (String) -> Unit) {
    val st = card.stats
    Card(
        Modifier
            .fillMaxWidth()
            .clickable { onSelect(card.ip) },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (card.online) Color(0xFF2ECC71) else MaterialTheme.colorScheme.error)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Ad: ${st.name}",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "Bağlan →",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                "IP: ${card.ip}",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                "MAC: ${st.mac.ifBlank { "?" }} · Çip: ${st.chip.ifBlank { "?" }} · v${st.firmware.ifBlank { "?" }}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Pay (kabul/gönderilen): ${st.valids}/${st.shares} · Red: ${st.rejects}",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "${st.stateLabel} · ${String.format(Locale.US, "%.1f", st.hashrateKh)} kH/s · en iyi ${formatDiff(st.bestDiff)}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                buildString {
                    append("Havuz: ${st.pool.ifEmpty { "?" }}")
                    append(" · ${st.rssi} dBm")
                    if (st.temperature > 0.0) {
                        append(" · ")
                        append(String.format(Locale.US, "%.0f", st.temperature))
                        append("°C")
                    }
                    append(" · ")
                    if (card.online) {
                        append("canlı ")
                        append(java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date(card.lastUpdate)))
                    } else {
                        append("çevrimdışı – son veri")
                    }
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BleDeviceCard(device: BleDevice, onConnect: (BleDevice) -> Unit) {
    Card(
        Modifier
            .fillMaxWidth()
            .clickable { onConnect(device) },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = when (device.mining) {
                        true -> Icons.Default.CheckCircle
                        false -> Icons.Default.Close
                        null -> Icons.Default.Info
                    },
                    contentDescription = when (device.mining) {
                        true -> "Madencilik açık"
                        false -> "Madencilik kapalı"
                        null -> "Durum bilinmiyor"
                    },
                    tint = when (device.mining) {
                        true -> Color(0xFF2ECC71)
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    when (device.mining) {
                        true -> "ON"
                        false -> "OFF"
                        null -> "?"
                    },
                    fontSize = 10.sp,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Ad: ${device.name}",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                Text(
                    "MAC: ${device.address} · RSSI: ${device.rssi} dBm",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    buildString {
                        append(
                            when (device.mining) {
                                true -> "Madencilik yapıyor"
                                false -> "Madencilik kapalı"
                                null -> "Durum bilinmiyor"
                            }
                        )
                        if (device.poolConnected) append(" · Havuz bağlı")
                        else append(" · Havuz yok")
                        if (device.wifiConnected) append(" · WiFi bağlı")
                        when (device.configured) {
                            true -> append(" · Cüzdan ayarlı")
                            false -> append(" · Cüzdan yok")
                            null -> {}
                        }
                        append(
                            " · son ${((System.currentTimeMillis() - device.lastSeen) / 1000).coerceAtLeast(0)} sn"
                        )
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("Bağlan →", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun StatsScreen(
    stats: MinerStats?,
    message: String?,
    onRefresh: () -> Unit,
    onDisconnect: () -> Unit,
    onSend: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (stats != null && stats.firmware.isNotBlank()) "Bağlı · v${stats.firmware}" else "Bağlı",
            color = MaterialTheme.colorScheme.secondary,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = "Yenile")
        }
        TextButton(onClick = onDisconnect) { Text("Kes") }
    }

    if (stats == null) {
        InfoCard("Bağlantı kuruldu, veri bekleniyor…")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard(
                    label = "Hashrate",
                    value = String.format(Locale.US, "%.1f", stats.hashrateKh),
                    unit = "kH/s",
                    modifier = Modifier.weight(1f),
                )
                StatCard(
                    label = "Sıcaklık",
                    value = String.format(Locale.US, "%.0f", stats.temperature),
                    unit = "°C",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard("Shares", stats.shares.toString(), "", Modifier.weight(1f))
                StatCard("Valid", stats.valids.toString(), "", Modifier.weight(1f))
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard("En iyi zorluk", formatDiff(stats.bestDiff), "", Modifier.weight(1f))
                StatCard("Çalışma", formatUptime(stats.upTimeSec), "", Modifier.weight(1f))
            }
        }
        item { StatCard("Durum", stats.stateLabel, "", Modifier.fillMaxWidth()) }
        item { StatCard("Pool", stats.pool, "", Modifier.fillMaxWidth()) }
        item { StatCard("Cüzdan", stats.address, "", Modifier.fillMaxWidth()) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard("RSSI", stats.rssi.toString(), "dBm", Modifier.weight(1f))
                StatCard("IP", stats.ip, "", Modifier.weight(1f))
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard("Template", stats.templates.toString(), "", Modifier.weight(1f))
                StatCard("Toplam", "${stats.totalMHashes} MH", "", Modifier.weight(1f))
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onSend("start") }, modifier = Modifier.weight(1f)) {
                    Text("Başlat")
                }
                Button(onClick = { onSend("stop") }, modifier = Modifier.weight(1f)) {
                    Text("Durdur")
                }
            }
        }
        item {
            Button(onClick = { onSend("apply") }, modifier = Modifier.fillMaxWidth()) {
                Text("Yeniden Başlat / Uygula")
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text("Havuz Takibi", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Havuz: ${stats.pool}", fontSize = 13.sp)
                    Text(
                        "Bağlantı: ${if (stats.poolConnected) "Bağlı" else "Bağlı değil"} · ${stats.stateLabel}",
                        fontSize = 13.sp,
                    )
                    Text("Zorluk: ${formatDiff(stats.poolDifficulty)}", fontSize = 13.sp)
                    Text(
                        "Pay: ${stats.shares} · Geçerli: ${stats.valids} · Red: ${stats.rejects}",
                        fontSize = 13.sp,
                    )
                    Text("Blok: ${stats.blocks} · En iyi: ${formatDiff(stats.bestDiff)}", fontSize = 13.sp)
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text("Firmware / Cihaz", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Firmware: ${stats.firmware.ifBlank { "?" }}", fontSize = 13.sp)
                    Text("Çip: ${stats.chip.ifBlank { "?" }}", fontSize = 13.sp)
                    Text("MAC: ${stats.mac.ifBlank { "?" }}", fontSize = 13.sp)
                    Text("Boşta bellek: ${stats.freeHeap / 1024} KB", fontSize = 13.sp)
                    Text(
                        "Madencilik: ${if (stats.miningEnabled) "Açık" else "Durdu"}",
                        fontSize = 13.sp,
                    )
                }
            }
        }
        item {
            SettingsCard(stats = stats, message = message, onSend = onSend)
        }
    }
}

private fun fmtHashRate(hs: Double): String = when {
    hs >= 1e18 -> String.format(Locale.US, "%.2f EH/s", hs / 1e18)
    hs >= 1e15 -> String.format(Locale.US, "%.2f PH/s", hs / 1e15)
    hs >= 1e12 -> String.format(Locale.US, "%.2f TH/s", hs / 1e12)
    hs >= 1e9 -> String.format(Locale.US, "%.2f GH/s", hs / 1e9)
    hs >= 1e6 -> String.format(Locale.US, "%.2f MH/s", hs / 1e6)
    hs > 0 -> String.format(Locale.US, "%.0f H/s", hs)
    else -> "—"
}

/** "2026-12-19T08:49:03.745Z" -> "12 sn önce" gibi göreli süre. */
private fun relTime(iso: String): String {
    if (iso.isBlank()) return "—"
    return try {
        val t = java.time.Instant.parse(iso)
        val s = java.time.Duration.between(t, java.time.Instant.now()).seconds
        when {
            s < 0 -> "şimdi"
            s < 60 -> "${s} sn önce"
            s < 3600 -> "${s / 60} dk önce"
            s < 86400 -> "${s / 3600} sa önce"
            else -> "${s / 86400} gün önce"
        }
    } catch (_: Exception) {
        iso
    }
}

private fun isBtcAddress(addr: String): Boolean =
    addr.startsWith("bc1") || addr.startsWith("1") || addr.startsWith("3")

/**
 * "Havuz" sekmesi: bağlı cihazın havuz bilgileri + havuzun kendi API'sinden
 * havuza bağlı cihaz listesi.
 */
@Composable
private fun HavuzScreen(stats: MinerStats?, source: String?) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "havuz-device") {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Havuz Bilgileri", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Spacer(Modifier.weight(1f))
                        if (source != null) {
                            Text(
                                source,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                    if (stats == null) {
                        Text(
                            "Canlı havuz bilgisi için BLE veya WiFi sekmesinden bir kart bağlayın. " +
                                "Aşağıdaki havuz listesi yine de gösterilir.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "Cihaz: ${stats.chip.ifBlank { "?" }} · ${stats.mac.ifBlank { "?" }}",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text("Firmware sürümü: v${stats.firmware.ifBlank { "?" }}", fontSize = 13.sp)
                        Text("Havuz: ${stats.pool.ifEmpty { "?" }}", fontSize = 13.sp)
                        Text(
                            "Bağlantı: ${if (stats.poolConnected) "Bağlı" else "Bağlı değil"} · ${stats.stateLabel}",
                            fontSize = 13.sp,
                        )
                        Text("Havuz zorluğu: ${formatDiff(stats.poolDifficulty)}", fontSize = 13.sp)
                        Text(
                            "Pay: ${stats.shares} · Geçerli: ${stats.valids} · Red: ${stats.rejects} · Blok: ${stats.blocks}",
                            fontSize = 13.sp,
                        )
                        Text(
                            "En iyi zorluk: ${formatDiff(stats.bestDiff)} · " +
                                "Hashrate: ${String.format(Locale.US, "%.1f", stats.hashrateKh)} kH/s",
                            fontSize = 13.sp,
                        )
                        Text(
                            "IP: ${stats.ip.ifEmpty { "?" }} · WiFi: ${stats.ssid.ifEmpty { "?" }} (${stats.rssi} dBm)",
                            fontSize = 13.sp,
                        )
                        Text(
                            "Çalışma: ${formatUptime(stats.upTimeSec)} · Boşta bellek: ${stats.freeHeap / 1024} KB",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        item(key = "havuz-live") {
            PoolLiveCard(address = stats?.address ?: "")
        }
    }
}

/** Havuzun kendi API'sinden çekilen canlı veri: BTC adresine bağlı çalışan cihazlar. */
@Composable
private fun PoolLiveCard(address: String) {
    val defaultWallet = "bc1qqzv96u7mlps8ys6ungluvxwljgxl589yy420wk"
    val tracked = if (isBtcAddress(address)) address else defaultWallet
    val scope = rememberCoroutineScope()
    var client by remember { mutableStateOf<PoolClient?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var updated by remember { mutableStateOf("") }

    suspend fun load() {
        try {
            client = PoolApi.fetchWorkers(tracked)
            err = null
            updated = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        } catch (e: Exception) {
            err = "${e.javaClass.simpleName}: ${e.message ?: "?"}"
            android.util.Log.e("PoolApi", "çekim hatası: $err", e)
        }
        loading = false
    }

    LaunchedEffect(tracked) {
        loading = true
        while (true) {
            load()
            delay(15_000)
        }
    }

    val c = client
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Havuzda Çalışan Cihazlar", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        loading = true
                        scope.launch { load() }
                    },
                ) { Text("Yenile") }
            }
            Text(
                "Havuz API: ${PoolApi.IP} · Adres: $tracked",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                c != null -> Text(
                    "Havuzda çalışan cihaz: ${c.workersCount}",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                loading -> Text("Havuz bilgisi çekiliyor…", fontSize = 13.sp)
                else -> Text(
                    "Havuz bilgisi alınamadı: ${err ?: "bilinmeyen"}",
                    fontSize = 13.sp,
                )
            }
            if (c != null) {
                if (c.workers.isEmpty()) {
                    Text(
                        "Bu adreste şu an havuzda çalışan cihaz yok.",
                        fontSize = 13.sp,
                    )
                } else {
                    val totalRate = c.workers.sumOf { it.hashRate }
                    Text(
                        "Adresin en iyi zorluğu: ${formatDiff(c.bestDifficulty)} · " +
                            "Toplam hız: ${fmtHashRate(totalRate)}",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    // Sıralama sabit: worker adı, sonra sessionId.
                    val sorted = c.workers.sortedWith(
                        compareBy<PoolWorker> { it.name.lowercase() }.thenBy { it.sessionId }
                    )
                    sorted.forEach { w ->
                        Card(
                            Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            ),
                        ) {
                            Column(
                                Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        w.name.ifBlank { "worker" },
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        w.sessionId,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    "Hashrate: ${fmtHashRate(w.hashRate)} · " +
                                        "En iyi: ${formatDiff(w.bestDifficulty)}",
                                    fontSize = 12.sp,
                                )
                                Text(
                                    "Son görülme: ${relTime(w.lastSeen)} · " +
                                        "Başlangıç: ${relTime(w.startTime)}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Text(
                    "Güncelleme: $updated (15 sn'de bir otomatik)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (err != null && c == null) {
                TextButton(
                    onClick = {
                        loading = true
                        err = null
                        scope.launch { load() }
                    },
                ) { Text("Tekrar Dene") }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    stats: MinerStats,
    message: String?,
    onSend: (String) -> Unit,
) {
    val defaultWallet = "bc1qqzv96u7mlps8ys6ungluvxwljgxl589yy420wk"
    val poolOptions = listOf(
        "solo.homeminingitalia.org" to "3340",
        "solobtc.nmminer.com" to "3333",
    )
    val poolParts = stats.pool.split(":")
    var ssid by remember { mutableStateOf(stats.ssid) }
    var wifiPass by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(stats.address.ifBlank { defaultWallet }) }
    var poolHost by remember { mutableStateOf(poolParts.getOrNull(0) ?: "") }
    var poolPort by remember { mutableStateOf(poolParts.getOrNull(1) ?: "3340") }

    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Ayarlar (BLE)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                "Değişiklikler cihaz yeniden başlatılınca etkinleşir.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = ssid,
                onValueChange = { ssid = it },
                label = { Text("WiFi SSID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = wifiPass,
                onValueChange = { wifiPass = it },
                label = { Text("WiFi şifresi") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Şifre boş bırakılırsa cihazdaki kayıtlı şifre korunur.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = {
                    onSend(if (wifiPass.isBlank()) "wifi $ssid" else "wifi $ssid|$wifiPass")
                },
                enabled = ssid.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("WiFi'yi kaydet") }

            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text("Bitcoin cüzdan adresi") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            FilterChip(
                selected = address == defaultWallet,
                onClick = { address = defaultWallet },
                label = { Text("bc1qqzv…420wk", fontSize = 11.sp) },
            )
            Button(
                onClick = { onSend("addr $address") },
                enabled = address.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Cüzdanı kaydet") }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                poolOptions.forEach { (host, port) ->
                    FilterChip(
                        selected = poolHost == host && poolPort == port,
                        onClick = {
                            poolHost = host
                            poolPort = port
                        },
                        label = { Text("$host:$port", fontSize = 11.sp) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = poolHost,
                    onValueChange = { poolHost = it },
                    label = { Text("Havuz") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = poolPort,
                    onValueChange = { poolPort = it },
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.width(96.dp),
                )
            }
            Button(
                onClick = { onSend("pool $poolHost|$poolPort") },
                enabled = poolHost.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Havuzu kaydet") }

            Button(
                onClick = {
                    if (ssid.isNotBlank())
                        onSend(if (wifiPass.isBlank()) "wifi $ssid" else "wifi $ssid|$wifiPass")
                    if (address.isNotBlank())
                        onSend("addr $address")
                    if (poolHost.isNotBlank())
                        onSend("pool $poolHost|$poolPort")
                    onSend("apply")
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Kaydet ve Uygula / Yeniden Başlat") }

            if (!message.isNullOrBlank()) {
                Text(
                    message,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }
}

@Composable
private fun StatCard(
    label: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier,
) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(
                label,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        unit,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoCard(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(message, fontSize = 14.sp)
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}
