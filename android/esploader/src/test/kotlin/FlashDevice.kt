import com.fazecast.jSerialComm.SerialPort
import io.github.xerootg.esploader.CancelToken
import io.github.xerootg.esploader.EspDevice
import io.github.xerootg.esploader.EspLoader
import io.github.xerootg.esploader.EspLog
import io.github.xerootg.esploader.FlashPart
import io.github.xerootg.esploader.ProgressListener
import io.github.xerootg.esploader.ResetAfter
import io.github.xerootg.esploader.ResetMode
import io.github.xerootg.esploader.WriteFlashOptions
import io.github.xerootg.esploader.transport.SerialTransport
import java.io.File

/**
 * Host tarafı doğrulama: esploader'ı gerçek ESP32-C3'e USB seri port üzerinden
 * bağlar ve verilen firmware'i 0x10000 adresine yazar.
 *
 * Çalıştırma: ./gradlew :esploader:flashDevice -Pport=/dev/ttyACM0 -Pbin=...
 */
class JSerialTransport(path: String) : SerialTransport {
    private val port = SerialPort.getCommPort(path)
    private var baud = 115200

    init {
        port.setComPortParameters(baud, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY)
        port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 100, 0)
        check(port.openPort()) { "Seri port açılamadı: $path" }
    }

    override val usbVendorId: Int? get() = port.vendorID.takeIf { it != 0 }
    override val usbProductId: Int? get() = port.productID.takeIf { it != 0 }

    override var baudRate: Int
        get() = baud
        set(value) {
            baud = value
            port.setBaudRate(value)
        }

    override fun read(dest: ByteArray, timeoutMs: Int): Int {
        port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, timeoutMs, 0)
        return port.readBytes(dest, dest.size)
    }

    override fun write(data: ByteArray) {
        val n = port.writeBytes(data, data.size)
        check(n >= 0) { "Yazma hatası: $n" }
    }

    override fun setDtr(asserted: Boolean) {
        if (asserted) port.setDTR() else port.clearDTR()
    }

    override fun setRts(asserted: Boolean) {
        if (asserted) port.setRTS() else port.clearRTS()
    }

    override fun purgeInput() {
        port.flushIOBuffers()
    }

    override fun available(): Int = port.bytesAvailable()

    override val isOpen: Boolean get() = port.isOpen

    override fun close() {
        port.closePort()
    }
}

fun main(args: Array<String>) {
    val port = args.getOrNull(0) ?: "/dev/ttyACM0"
    val bin = args.getOrNull(1) ?: System.getenv("FIRMWARE_BIN") ?: "firmware.bin"
    val data = File(bin).readBytes()
    println("Firmware: $bin (${data.size} byte), port: $port")

    val transport = JSerialTransport(port)
    try {
        val log = object : EspLog {
            override fun info(message: String) = println("  $message")
            override fun warn(message: String) = println("  UYARI: $message")
            override fun error(message: String) = println("  HATA: $message")
        }
        val loader = EspLoader(transport, log, CancelToken { false })
        val device = EspDevice(loader)
        println("Bağlanılıyor...")
        device.connect(ResetMode.DEFAULT, useStub = true, baud = 460800)
        println("Çip: ${device.chip.chipName}")
        device.writeFlash(
            listOf(FlashPart(0x10000, data, "firmware.bin")),
            WriteFlashOptions(),
            ProgressListener { done, total, desc ->
                if (total > 0 && done % (256 * 1024) < 4096) {
                    println("  %5.1f%%  %s".format(done * 100.0 / total, desc))
                }
            },
        )
        println("Yazma tamam, cihaz yeniden başlatılıyor...")
        device.reset(ResetAfter.HARD_RESET)
    } finally {
        transport.close()
    }
}
