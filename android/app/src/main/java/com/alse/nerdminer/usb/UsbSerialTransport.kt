package com.alse.nerdminer.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import io.github.xerootg.esploader.transport.SerialTransport
import java.io.IOException

/** usb-serial-for-android portunu esploader'ın SerialTransport arayüzüne bağlar. */
class UsbSerialTransport(
    private val port: UsbSerialPort,
    private val vendorId: Int,
    private val productId: Int,
    initialBaud: Int = 115200,
) : SerialTransport {
    private var baud = initialBaud
    private var open = true

    init {
        port.setParameters(initialBaud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
    }

    override val usbVendorId: Int? get() = vendorId
    override val usbProductId: Int? get() = productId

    override var baudRate: Int
        get() = baud
        set(value) {
            baud = value
            port.setParameters(value, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        }

    override fun read(dest: ByteArray, timeoutMs: Int): Int {
        if (!open) return 0
        return try {
            port.read(dest, timeoutMs)
        } catch (e: IOException) {
            if (open) throw e else 0
        }
    }

    override fun write(data: ByteArray) {
        if (open) port.write(data, 2000)
    }

    override fun setDtr(asserted: Boolean) {
        if (open) port.setDTR(asserted)
    }

    override fun setRts(asserted: Boolean) {
        if (open) port.setRTS(asserted)
    }

    override fun purgeInput() {
        if (open) {
            try {
                port.purgeHwBuffers(false, true)
            } catch (_: Exception) {
            }
        }
    }

    override fun available(): Int = 0

    override val isOpen: Boolean get() = open

    override fun close() {
        if (open) {
            open = false
            try {
                port.close()
            } catch (_: Exception) {
            }
        }
    }
}

data class UsbPortItem(val driver: UsbSerialDriver, val port: UsbSerialPort) {
    val device: UsbDevice get() = driver.device
    val title: String
        get() {
            val name = device.productName ?: "USB Seri"
            return "$name (${device.vendorId.toString(16)}:${device.productId.toString(16)})"
        }
}

object UsbSerial {
    fun list(context: Context): List<UsbPortItem> {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return UsbSerialProber.getDefaultProber().findAllDrivers(manager)
            .flatMap { d -> d.ports.map { p -> UsbPortItem(d, p) } }
    }

    fun open(context: Context, item: UsbPortItem, baud: Int = 115200): UsbSerialTransport {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val connection = manager.openDevice(item.device)
            ?: throw IOException("USB izni yok")
        item.port.open(connection)
        return UsbSerialTransport(item.port, item.device.vendorId, item.device.productId, baud)
    }
}

/**
 * USB izni isteyip sonucu iletir. Android USB izni bir PendingIntent broadcast'i
 * ile döner; receiver uygulama yaşam döngüsü boyunca kayıtlı kalır.
 */
class UsbPermissionHelper(private val context: Context) {
    private var pending: ((Boolean) -> Unit)? = null
    private var receiver: BroadcastReceiver? = null

    fun request(device: UsbDevice, onResult: (Boolean) -> Unit) {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (manager.hasPermission(device)) {
            onResult(true)
            return
        }
        pending = onResult
        ensureReceiver()
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
        manager.requestPermission(device, pi)
    }

    private fun ensureReceiver() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val cb = pending
                pending = null
                cb?.invoke(granted)
            }
        }
        receiver = r
        ContextCompat.registerReceiver(
            context, r, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun dispose() {
        receiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        receiver = null
        pending = null
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.alse.nerdminer.USB_PERMISSION"
    }
}
