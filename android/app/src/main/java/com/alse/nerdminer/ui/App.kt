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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.alse.nerdminer.BleClient
import com.alse.nerdminer.BleDevice
import com.alse.nerdminer.BleState
import com.alse.nerdminer.MinerStats
import com.alse.nerdminer.PoolApi
import com.alse.nerdminer.PoolClient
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
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Madenci") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("USB / Firmware") })
            }
            if (tab == 1) {
                FirmwareScreen()
            } else {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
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

                        else -> ScanScreen(
                            devices = devices,
                            scanning = scanning,
                            state = state,
                            onScan = { ble.startScan() },
                            onConnect = { ble.connect(it) },
                        )
                    }
                }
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
private fun ScanScreen(
    devices: List<BleDevice>,
    scanning: Boolean,
    state: BleState,
    onScan: () -> Unit,
    onConnect: (BleDevice) -> Unit,
) {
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
    Spacer(Modifier.height(16.dp))
    if (devices.isEmpty()) {
        InfoCard("Henüz cihaz bulunamadı. Kart açıkken “Tara”ya basın.")
    } else {
        LazyColumn(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(devices, key = { it.address }) { device ->
                Card(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onConnect(device) }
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
                            Text(device.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(
                                buildString {
                                    append(device.address)
                                    append(" · ${device.rssi} dBm")
                                    if (device.poolConnected) append(" · havuz")
                                    if (device.wifiConnected) append(" · wifi")
                                    append(" · son ${((System.currentTimeMillis() - device.lastSeen) / 1000).coerceAtLeast(0)} sn")
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("Bağlan", fontSize = 12.sp)
                    }
                }
            }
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
            "Bağlı",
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
            PoolLiveCard(address = stats.address)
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

/** Havuzun kendi API'sinden çekilen canlı veri: BTC adresine bağlı çalışan cihazlar. */
@Composable
private fun PoolLiveCard(address: String) {
    val scope = rememberCoroutineScope()
    val defaultWallet = "bc1qqzv96u7mlps8ys6ungluvxwljgxl589yy420wk"
    val tracked = address.ifBlank { defaultWallet }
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
        while (true) {
            load()
            delay(30_000)
        }
    }

    val c = client
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Havuz Cihazlarım", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.weight(1f))
                Text(
                    "54.215.229.72",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "Adres: $tracked",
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
                    Text(
                        "Adresin en iyi zorluğu: ${formatDiff(c.bestDifficulty)}",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    c.workers.forEach { w ->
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
                    "Güncelleme: $updated (30 sn'de bir)",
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
    val defaultWallet = "bitcoincash:qp7ldgzv5j0arax4whfvsx6v54n3v4cunq0y490tqj"
    val poolOptions = listOf(
        "bch.solo.mineshop.eu" to "3333",
        "solo.homeminingitalia.org" to "3340",
        "solobtc.nmminer.com" to "3333",
    )
    val poolParts = stats.pool.split(":")
    var ssid by remember { mutableStateOf(stats.ssid.ifBlank { "ONAT" }) }
    var wifiPass by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(stats.address.ifBlank { defaultWallet }) }
    var poolHost by remember { mutableStateOf(poolParts.getOrNull(0) ?: "") }
    var poolPort by remember { mutableStateOf(poolParts.getOrNull(1) ?: "3333") }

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
                label = { Text("qp7ldg…90tqj", fontSize = 11.sp) },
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
