package com.fiesta.obd

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException

class UsbTransport(private val manager: UsbManager, private val driver: UsbSerialDriver) : Transport {
    private var port: UsbSerialPort? = null
    private val buffer = ByteArray(4096)

    override val name = describe(driver.device)
    override val baudRates = listOf(38400, 115200, 500000, 9600, 19200, 57600, 230400, 460800, 921600, 1000000, 2000000)

    /** CH34x bazen ilk açılışta "Expected 2 bytes, but get 0" verir; kısa bekleyip yeniden denenir. */
    override fun open() {
        repeat(OPEN_ATTEMPTS - 1) {
            if (runCatching { openOnce() }.isSuccess) return
            Thread.sleep(700)
        }
        openOnce()
    }

    private fun openOnce() {
        val connection = manager.openDevice(driver.device) ?: throw IOException("USB cihazı açılamadı")
        val p = driver.ports.first()
        try {
            p.open(connection)
            setBaud(baudRates.first(), p)
            // Bazı çipler bu hatları desteklemez; ELM327 için şart değil.
            runCatching { setLines(Lines.NORMAL, p) }
        } catch (e: Exception) {
            runCatching { p.close() }
            runCatching { connection.close() }
            throw IOException("USB portu açılamadı: ${e.message}", e)
        }
        port = p
    }

    override fun setBaud(baud: Int) = setBaud(baud, requirePort())

    private fun setBaud(baud: Int, p: UsbSerialPort) {
        try {
            p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (e: RuntimeException) { // desteklenmeyen hız
            throw IOException("$baud hızı desteklenmiyor", e)
        }
    }

    override fun setLines(lines: Lines) = setLines(lines, requirePort())

    private fun setLines(lines: Lines, p: UsbSerialPort) {
        p.dtr = lines.dtr
        p.rts = lines.rts
    }

    override fun write(data: ByteArray) = requirePort().write(data, 1000)

    override fun read(timeoutMs: Int): ByteArray =
        // Çok kısa zaman aşımı bazı USB çiplerinde veri kaybettirir.
        buffer.copyOf(requirePort().read(buffer, timeoutMs.coerceAtLeast(200)))

    override fun close() {
        runCatching { port?.close() }
        port = null
    }

    private fun requirePort() = port ?: throw IOException("USB kapalı")

    companion object {
        private const val OPEN_ATTEMPTS = 4
        private const val VID_FTDI = 0x0403

        fun findDrivers(manager: UsbManager): List<UsbSerialDriver> =
            manager.deviceList.values.mapNotNull { device ->
                UsbSerialProber.getDefaultProber().probeDevice(device)
                    // Bazı OBD cihazları FTDI çipini özel ürün numarasıyla kullanır.
                    ?: if (device.vendorId == VID_FTDI) FtdiSerialDriver(device) else null
            }.filter { it.ports.isNotEmpty() }

        fun describe(d: UsbDevice): String {
            val chip = when (d.vendorId) {
                VID_FTDI -> "FTDI"
                0x1A86 -> "CH340"
                0x10C4 -> "CP210x"
                0x067B -> "PL2303"
                else -> d.productName ?: "USB"
            }
            return "%s (%04X:%04X)".format(chip, d.vendorId, d.productId)
        }
    }
}
