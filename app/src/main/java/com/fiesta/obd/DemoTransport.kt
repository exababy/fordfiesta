package com.fiesta.obd

import kotlin.math.PI
import kotlin.math.sin

/**
 * Sahte ELM327 + sahte Fiesta. Değerler uydurmadır; amaç uygulamayı araçsız denemek.
 * [delayMs] gerçek cihazın cevap süresini taklit eder.
 */
class DemoTransport(private val delayMs: Long = 25, var moving: Boolean = true) : Transport {
    override val name = "Demo"
    override val baudRates = listOf(38400)

    private val started = System.nanoTime()
    private var header = 0x7DF
    private var pending = ""

    override fun open() = Unit
    override fun setBaud(baud: Int) = Unit
    override fun close() = Unit

    override fun write(data: ByteArray) {
        pending += answer(String(data, Charsets.US_ASCII).trim().uppercase()) + "\r\r>"
    }

    override fun read(timeoutMs: Int): ByteArray {
        if (delayMs > 0) Thread.sleep(delayMs)
        return pending.toByteArray(Charsets.US_ASCII).also { pending = "" }
    }

    private fun answer(c: String): String = when {
        c.isEmpty() -> ""
        c == "ATI" -> "ELM327 v1.5"
        c == "ATRV" -> "%.1fV".format(java.util.Locale.US, 14.1 + 0.2 * wave(9.0))
        c.startsWith("ATSH") -> { header = c.drop(4).toInt(16); "OK" }
        c.startsWith("AT") -> "OK"
        header == 0x7E0 -> engine(c)
        header == 0x726 -> body(c)
        header == 0x720 || header == 0x760 -> "7F${c.take(2)}31"
        else -> "NO DATA"
    }

    private fun engine(c: String): String {
        val rpm = (if (moving) 1900 + 1000 * wave(12.0) else 820.0).toInt() * 4
        val speed = if (moving) (60 + 40 * wave(12.0)).toInt() else 0
        return when (c) {
            "0100" -> "4100" + "%08X".format(bitmap(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10))
            "010C" -> "410C%04X".format(rpm)
            "010D" -> "410D%02X".format(speed)
            "0105" -> "4105%02X".format(40 + 88)
            "010B" -> "410B%02X".format((130 + 30 * wave(12.0)).toInt())
            "0104" -> "4104%02X".format((110 + 60 * wave(7.0)).toInt())
            "010F" -> "410F%02X".format(40 + 27)
            "0110" -> "4110%04X".format((3200 + 1500 * wave(12.0)).toInt())
            "03" -> "430204010380"
            "07" -> "4700"
            else -> "7F${c.take(2)}31"
        }
    }

    private fun body(c: String): String = when (c) {
        "22F111" -> long("62F111" + "DEMO-14B321-XX".toByteArray().joinToString("") { "%02X".format(it) })
        "22F188" -> long("62F188" + "DEMO-14C184-XX".toByteArray().joinToString("") { "%02X".format(it) })
        "22DE00" -> "62DE0012345678"
        "22DE01" -> "7F2233"
        "1902FF" -> "5902FF"
        else -> "7F${c.take(2)}31"
    }

    /** ELM327'nin çok parçalı cevap biçimi. */
    private fun long(hex: String): String {
        val parts = listOf(hex.take(12)) + hex.drop(12).chunked(14).map { it.padEnd(14, '0') }
        return "%03X\r".format(hex.length / 2) + parts.withIndex().joinToString("\r") { (i, p) -> "%X:%s".format(i % 16, p) }
    }

    private fun wave(periodSeconds: Double) = sin((System.nanoTime() - started) / 1e9 * 2 * PI / periodSeconds)
    private fun bitmap(vararg pids: Int) = pids.fold(0) { acc, p -> acc or (1 shl (32 - p)) }
}
