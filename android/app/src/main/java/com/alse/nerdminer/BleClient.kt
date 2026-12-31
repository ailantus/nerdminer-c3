package com.alse.nerdminer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class BleDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice,
    val firstSeen: Long = System.currentTimeMillis(),
    val lastSeen: Long = System.currentTimeMillis(),
    val mining: Boolean? = null,
    val poolConnected: Boolean = false,
    val wifiConnected: Boolean = false,
    val configured: Boolean? = null,
    val ip: String = "",
    val firmware: String = "",
    val model: String = "",
)

sealed interface BleState {
    data object Disconnected : BleState
    data object Connecting : BleState
    data object Discovering : BleState
    data object Ready : BleState
    data class Error(val message: String) : BleState
}

/**
 * NerdMiner cihazına BLE (Nordic UART Service uyumlu) bağlantı yöneticisi.
 * TX karakteristiğinden gelen JSON satırlarını [MinerStats] olarak yayınlar.
 */
@SuppressLint("MissingPermission")
class BleClient(context: Context) {

    private val appContext = context.applicationContext
    private val adapter =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val _devices = MutableStateFlow<List<BleDevice>>(emptyList())
    val devices: StateFlow<List<BleDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _state = MutableStateFlow<BleState>(BleState.Disconnected)
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val _stats = MutableStateFlow<MinerStats?>(null)
    val stats: StateFlow<MinerStats?> = _stats.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private val lineBuffer = StringBuilder()
    private var scanStartedAt: Long = 0L
    private val writeMutex = Mutex()
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var writeDone: CompletableDeferred<Unit>? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: return
            if (!name.startsWith("NerdMiner")) return
            val now = System.currentTimeMillis()

            val mfg = result.scanRecord?.getManufacturerSpecificData(0xFFFF)
            var mining: Boolean? = null
            var poolConnected = false
            var wifiConnected = false
            var configured: Boolean? = null
            var ip = ""
            var firmware = ""
            var model = ""
            if (mfg != null && mfg.size >= 4 && mfg[0] == 'N'.code.toByte() &&
                mfg[1] == 'M'.code.toByte()
            ) {
                // Firmware reklam verisi: 'N','M', protokol, bayraklar
                // bayrak bit0 madencilik+havuz, bit1 havuz, bit2 wifi, bit3 cüzdan ayarlı
                // protokol >= 2: ardından IP(4 bayt), fw major, minor, patch
                val proto = mfg[2].toInt() and 0xff
                val flags = mfg[3].toInt() and 0xff
                mining = (flags and 0x01) != 0
                poolConnected = (flags and 0x02) != 0
                wifiConnected = (flags and 0x04) != 0
                configured = (flags and 0x08) != 0
                if (proto >= 2 && mfg.size >= 11) {
                    val a = mfg[4].toInt() and 0xff
                    val b = mfg[5].toInt() and 0xff
                    val c = mfg[6].toInt() and 0xff
                    val d = mfg[7].toInt() and 0xff
                    if ((a or b or c or d) != 0) ip = "$a.$b.$c.$d"
                    firmware = "${mfg[8].toInt() and 0xff}.${mfg[9].toInt() and 0xff}.${mfg[10].toInt() and 0xff}"
                }
                if (proto >= 3 && mfg.size >= 12) {
                    // model kodu: 1=ESP32, 2=ESP32-C3, 3=ESP8266
                    model = when (mfg[11].toInt() and 0xff) {
                        1 -> "ESP32"
                        2 -> "ESP32-C3"
                        3 -> "ESP8266"
                        else -> ""
                    }
                }
            }

            val old = _devices.value.firstOrNull { it.address == result.device.address }
            val item = BleDevice(
                name = name,
                address = result.device.address,
                rssi = result.rssi,
                device = result.device,
                firstSeen = old?.firstSeen ?: now,
                lastSeen = now,
                mining = mining,
                poolConnected = poolConnected,
                wifiConnected = wifiConnected,
                configured = configured,
                ip = ip,
                firmware = firmware,
                model = model,
            )
            // Sıralama sabit kalsın: MAC adresine göre artan sıra.
            // (RSSI/son görülme gibi değişen değerlere göre sıralamak listeyi sürekli zıplatıyordu.)
            _devices.value = (_devices.value.filterNot { it.address == item.address } + item)
                .sortedBy { it.address.uppercase() }
        }

        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            _state.value = BleState.Error("Tarama başarısız (kod $errorCode)")
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            _state.value = BleState.Error("Bluetooth LE kullanılamıyor")
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanStartedAt = System.currentTimeMillis()
        scanner.startScan(emptyList(), settings, scanCallback)
        _scanning.value = true
    }

    fun stopScan() {
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        _scanning.value = false
    }

    fun connect(device: BleDevice) {
        stopScan()
        gatt?.close()
        _stats.value = null
        lineBuffer.setLength(0)
        _state.value = BleState.Connecting
        gatt = device.device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        rxCharacteristic = null
        _state.value = BleState.Disconnected
        _stats.value = null
    }

    fun requestStats() {
        sendCommand("stats")
    }

    /**
     * Cihaza düz metin komut gönderir. Komutlar sırayla, bir önceki GATT yazması
     * tamamlanmadan yenisi başlatılmayacak şekilde kuyruğa alınır.
     */
    fun sendCommand(command: String) {
        writeScope.launch {
            writeMutex.withLock {
                val done = CompletableDeferred<Unit>()
                writeDone = done
                if (!writeCommand(command)) {
                    writeDone = null
                    _message.value = "Komut gönderilemedi: $command"
                    return@withLock
                }
                val completed = withTimeoutOrNull(3000) { done.await() }
                if (completed == null)
                    _message.value = "Komut yanıtı gelmedi: $command"
            }
        }
    }

    fun close() {
        writeScope.cancel()
        stopScan()
        disconnect()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _state.value = BleState.Discovering
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                _state.value = BleState.Disconnected
                _stats.value = null
                rxCharacteristic = null
                g.close()
                if (gatt === g) gatt = null
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(SERVICE_UUID) ?: run {
                _state.value = BleState.Error("NerdMiner servisi bulunamadı")
                return
            }
            val tx = service.getCharacteristic(TX_UUID) ?: run {
                _state.value = BleState.Error("Veri karakteristiği bulunamadı")
                return
            }
            rxCharacteristic = service.getCharacteristic(RX_UUID)
            g.setCharacteristicNotification(tx, true)

            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
            _state.value = BleState.Ready
            requestStats()
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int,
        ) {
            writeDone?.complete(Unit)
            writeDone = null
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleValue(c.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleValue(value)
        }
    }

    private fun handleValue(bytes: ByteArray) {
        lineBuffer.append(String(bytes, Charsets.UTF_8))
        var newline = lineBuffer.indexOf("\n")
        while (newline >= 0) {
            val line = lineBuffer.substring(0, newline).trim()
            lineBuffer.delete(0, newline + 1)
            if (line.isNotEmpty()) {
                val parsed = MinerStats.fromJson(line)
                if (parsed != null) _stats.value = parsed
                else _message.value = line
            }
            newline = lineBuffer.indexOf("\n")
        }
        if (lineBuffer.length > 2048) lineBuffer.setLength(0)
    }

    private fun writeCommand(command: String): Boolean {
        val g = gatt ?: return false
        val rx = rxCharacteristic ?: return false
        val payload = (command + "\n").toByteArray(Charsets.UTF_8)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(rx, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
        } else {
            @Suppress("DEPRECATION")
            rx.value = payload
            @Suppress("DEPRECATION")
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(rx)
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
