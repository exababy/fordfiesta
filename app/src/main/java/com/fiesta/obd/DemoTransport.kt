package com.fiesta.obd

import kotlin.math.PI
import kotlin.math.sin

/**
 * Sahte ELM327 + sahte Fiesta. Değerler uydurmadır; amaç uygulamayı araçsız denemek.
 * [delayMs] gerçek cihazın cevap süresini taklit eder.
 */
class DemoTransport(private val delayMs: Long = 25, var moving: Boolean = true) : Transport {
    var engineOn = true
    override val name = "Demo"
    override val baudRates = listOf(38400)

    private val started = System.nanoTime()
    private var header = 0x7DF
    private var pending = ""
    private var speed = 500
    private var special = 125

    /** Cihazın üzerindeki anahtar. */
    var switchOnMs = false
    private val network get() = when {
        speed == 500 && !switchOnMs -> Network.HS
        speed == 125 && switchOnMs -> Network.MS
        else -> null
    }

    override fun open() = Unit
    override fun setBaud(baud: Int) = Unit
    override fun close() = Unit

    override fun write(data: ByteArray) {
        val c = String(data, Charsets.US_ASCII).trim().uppercase()
        // Dinleme, bir sonraki karaktere kadar '>' göstermeden sürer.
        pending += if (c == "ATMA") traffic() else answer(c) + "\r\r>"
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
        c == "ATZ" -> { special = 125; "ELM327 v1.5" }
        c.startsWith("ATPB") -> { special = 500 / c.takeLast(2).toInt(16); "OK" }
        c == "ATSP6" -> { speed = 500; "OK" }
        c == "ATSPB" -> { speed = special; "OK" }
        c == "ATTPB" -> { speed = special; "OK" }
        c == "ATDP" -> "USER1 (CAN 11/$speed)"
        c.startsWith("AT") -> "OK"
        c.length % 2 == 1 -> answer(c.dropLast(1)) // sondaki "tek cevap bekle" basamağı
        // Gerçek araçta görüldüğü gibi: BCM yalnızca MS hattında.
        network == Network.HS && header == 0x7E0 -> engine(c)
        network == Network.MS && header == 0x726 -> body(c)
        network == Network.HS && header in setOf(0x720, 0x730, 0x760) -> "7F${c.take(2)}31"
        else -> "NO DATA"
    }

    private fun traffic() = when (network) {
        Network.HS -> "201 0C 80 00\r420 58 00\r"
        Network.MS -> "2F0 01 02 03\r433 00 10\r"
        null -> ""
    }

    private fun engine(c: String): String {
        val rpm = (if (!engineOn) 0.0 else if (moving) 1900 + 1000 * wave(12.0) else 820.0).toInt() * 4
        val speed = if (moving) (60 + 40 * wave(12.0)).toInt() else 0
        return when (c) {
            "0100" -> "4100983B0017" // gerçek araçtan alınan destek listesi
            "0120" -> "412020028001"
            "0140" -> "414004800000"
            "0123" -> "4123%04X".format((3200 + 900 * wave(12.0)).toInt())
            "0146" -> "4146%02X".format(40 + 10)
            "0149" -> "4149%02X".format((90 + 60 * wave(7.0)).toInt())
            "012F" -> "412F80"
            "0131" -> "41310123"
            "011F" -> "411F0258"
            "010C" -> "410C%04X".format(rpm)
            "010D" -> "410D%02X".format(speed)
            "0105" -> "4105%02X".format(40 + 88)
            "010B" -> "410B%02X".format((130 + 30 * wave(12.0)).toInt())
            "0104" -> "4104%02X".format((110 + 60 * wave(7.0)).toInt())
            "010F" -> "410F%02X".format(40 + 27)
            "0110" -> "4110%04X".format((3200 + 1500 * wave(12.0)).toInt())
            "03" -> "430204010380"
            "07" -> "4700"
            "1902FF" -> "5902FF0380002D"
            "04" -> "44"
            else -> "7F${c.take(2)}31"
        }
    }

    private fun body(c: String): String {
        if (c.startsWith("2F") && c.length >= 8) {
            if (c.substring(2, 6).toInt(16) !in OUTPUTS) return "7F2F31"
            return "6F" + c.drop(2).take(6) + "00"
        }
        return identity(c)
    }

    private fun identity(c: String): String = when (c) {
        "1003" -> "500300320" + "1F4"
        "1001" -> "500100320" + "1F4"
        "3E00" -> "7E00"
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

    private companion object {
        val OUTPUTS = setOf(0x4010, 0x4011, 0x4020, 0x4021, 0x4030, 0x4050)
    }
}
